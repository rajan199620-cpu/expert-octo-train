"""Cloud engines and the Claude director against simulated APIs: request shapes, parsing, retries,
self-healing. (Live calls need keys; these make sure the plumbing is right before you spend a cent.)"""
from __future__ import annotations

import base64
import json
import subprocess

import numpy as np
import pytest
import requests

from narrator.engines.base import SAMPLE_RATE, EngineError, Line, with_retries


class Resp:
    def __init__(self, status=200, body=None, content=b"", headers=None):
        self.status_code, self._body, self.content = status, body, content
        self.headers = headers or {}
        self.text = json.dumps(body) if body is not None else content[:100].decode("latin1")

    def json(self):
        return self._body

    def raise_for_status(self):
        if self.status_code >= 400:
            raise requests.HTTPError(response=self)


def pcm(seconds=0.5):
    t = np.arange(int(SAMPLE_RATE * seconds)) / SAMPLE_RATE
    return (np.sin(2 * np.pi * 220 * t) * 12000).astype("<i2").tobytes()


def test_gemini_request_and_parse(monkeypatch):
    from narrator.engines.gemini import GeminiEngine
    seen = {}

    def post(url, json=None, headers=None, timeout=None):
        seen.update(url=url, body=json, headers=headers)
        data = base64.b64encode(pcm()).decode()
        return Resp(body={"candidates": [{"content": {"parts": [{"inlineData": {
            "mimeType": "audio/L16;codec=pcm;rate=24000", "data": data}}]}}]})

    monkeypatch.setattr(requests, "post", post)
    e = GeminiEngine(); e.key = "k"; e.model = "gemini-x-tts"
    audio = e.synthesize(Line(text="“Hello,” she said.", voice="Kore", direction="warm", persona="a storyteller"))
    assert abs(len(audio) / SAMPLE_RATE - 0.5) < 0.01 and audio.dtype == np.float32
    assert seen["url"].endswith("/models/gemini-x-tts:generateContent")
    assert seen["headers"]["x-goog-api-key"] == "k"
    cfg = seen["body"]["generationConfig"]
    assert cfg["responseModalities"] == ["AUDIO"]
    assert cfg["speechConfig"]["voiceConfig"]["prebuiltVoiceConfig"]["voiceName"] == "Kore"
    assert seen["body"]["contents"][0]["parts"][0]["text"].endswith("TRANSCRIPT:\n“Hello,” she said.")


def test_gemini_resamples_other_rates(monkeypatch):
    from narrator.engines.gemini import GeminiEngine
    data = base64.b64encode(pcm(1.0)).decode()       # 1 s at 24k, declared as 48k -> 0.5 s
    monkeypatch.setattr(requests, "post", lambda *a, **k: Resp(body={"candidates": [{"content": {"parts": [
        {"inlineData": {"mimeType": "audio/L16;rate=48000", "data": data}}]}}]}))
    e = GeminiEngine(); e.key = "k"; e.model = "m"
    a = e.synthesize(Line(text="x", voice="Kore"))
    assert abs(len(a) / SAMPLE_RATE - 0.5) < 0.02


def test_gemini_no_audio_is_an_error(monkeypatch):
    from narrator.engines.gemini import GeminiEngine
    monkeypatch.setattr(requests, "post", lambda *a, **k: Resp(body={"candidates": [{"finishReason": "SAFETY"}]}))
    e = GeminiEngine(); e.key = "k"; e.model = "m"
    with pytest.raises(EngineError, match="no audio"):
        e.synthesize(Line(text="x", voice="Kore"))


def test_gemini_model_fallback(monkeypatch):
    from narrator.engines.gemini import MODELS, GeminiEngine
    asked = []

    def get(url, headers=None, timeout=None):
        asked.append(url.rsplit("/", 1)[1])
        return Resp(200 if url.endswith(MODELS[1]) else 404, body={})

    monkeypatch.setattr(requests, "get", get)
    e = GeminiEngine(); e.key = "k"; e.model = None
    e.check()
    assert e.model == MODELS[1] and asked[:2] == MODELS[:2]


def test_elevenlabs_v3_tags_and_mp3(monkeypatch):
    from narrator.engines.elevenlabs import ElevenLabsEngine
    mp3 = subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "sine=f=300:d=0.6", "-ar", "44100",
                          "-f", "mp3", "pipe:1"], capture_output=True).stdout
    seen = {}

    def post(url, json=None, headers=None, timeout=None):
        seen.update(url=url, body=json, headers=headers)
        return Resp(content=mp3)

    monkeypatch.setattr(requests, "post", post)
    e = ElevenLabsEngine(); e.key = "xi"
    pieces = [{"spoken": "“No,”", "cue": "", "direction": "barely voiced, a whisper", "speaker": "Mara"},
              {"spoken": "she whispered.", "cue": "", "direction": "soft", "speaker": "narrator"}]
    a = e.synthesize(Line(text="“No,” she whispered.", voice="VOICE1", extra={"pieces": pieces}))
    assert 0.5 < len(a) / SAMPLE_RATE < 0.75
    assert seen["url"].split("?")[0].endswith("/text-to-speech/VOICE1")
    assert seen["headers"]["xi-api-key"] == "xi"
    assert seen["body"]["model_id"] == "eleven_v3"
    assert seen["body"]["text"] == "[whispers] “No,” [softly] she whispered."
    assert "previous_text" not in seen["body"], "v3 does not take request stitching"


def test_openai_instructions(monkeypatch):
    from narrator.engines.openai_tts import OpenAIEngine
    seen = {}

    def post(url, json=None, headers=None, timeout=None):
        seen.update(body=json)
        return Resp(content=pcm(0.3))

    monkeypatch.setattr(requests, "post", post)
    e = OpenAIEngine(); e.key = "sk"
    e.synthesize(Line(text="Hi.", voice="coral", direction="nervous, quick", persona="young woman"))
    b = seen["body"]
    assert b["model"] == "gpt-4o-mini-tts" and b["response_format"] == "pcm" and b["voice"] == "coral"
    assert "nervous, quick" in b["instructions"] and "young woman" in b["instructions"]


def test_retries_on_429_then_succeeds(monkeypatch):
    import time
    monkeypatch.setattr(time, "sleep", lambda s: None)
    calls = {"n": 0}

    def fn():
        calls["n"] += 1
        if calls["n"] < 3:
            Resp(429, body={"error": "slow down"}, headers={"retry-after": "1"}).raise_for_status()
        return "ok"

    assert with_retries(fn, "t") == "ok" and calls["n"] == 3


def test_no_retry_on_bad_key(monkeypatch):
    def fn():
        Resp(401, body={"error": "bad key"}).raise_for_status()
    with pytest.raises(EngineError, match="401"):
        with_retries(fn, "t")


def test_claude_director_self_heals(monkeypatch, tmp_path):
    """Claude returns a script with one paraphrased paragraph: it is retried, then verified exact."""
    from pathlib import Path
    from narrator import director
    from narrator.ingest import ingest
    from narrator.script import HeuristicDirector, fidelity_check

    book = ingest(Path(__file__).parent.parent / "samples" / "the-lighthouse-keepers-daughter.txt", tmp_path / "b")
    good = {n: HeuristicDirector(book.bible()).direct_chapter(book.chapter(n)) for n in book.chapter_numbers()}
    calls = []

    class FakeClaude(director.ClaudeDirector):
        def __init__(self, *a, **k):
            self.model = "fake"; self.effort = "high"

        def _call(self, system, user, schema):
            calls.append(user[:40])
            if "casting" in system.lower() or "OPENING TEXT" in user:
                return {"tone": "quiet drama", "narrator": {"gender": "female", "age": "adult", "accent": "", "persona": "warm"},
                        "first_person": "", "characters": [{"name": "Mara", "gender": "female", "age": "adult", "accent": "",
                                                            "aliases": [], "persona": "guarded"}],
                        "pronunciations": [{"word": "Carrow", "say": "CARE-oh"}]}
            n = 1 if "CHAPTER 1" in user else 2
            import re
            paras = [int(x) for x in re.findall(r"\[P(\d+)\]", user)]
            segs = [dict(s, direction="directed") for s in good[n] if s["para"] in paras]
            if len(calls) == 2:                     # first chapter pass: corrupt paragraph 1
                for s in segs:
                    if s["para"] == 1:
                        s["text"] = "She sat there."
            return {"new_characters": [], "pronunciations": [], "segments": segs}

    monkeypatch.setattr(director, "ClaudeDirector", FakeClaude)
    director.direct_book(book, [1], "claude")
    sc = book.script(1)
    assert fidelity_check(book.chapter(1), sc["segments"])["ok"]
    p1 = [s for s in sc["segments"] if s["para"] == 1]
    assert p1 and all(s["direction"] == "directed" for s in p1), "the retry from Claude was used, not the rule fallback"
    assert book.bible()["pronunciations"]["Carrow"] == "CARE-oh" and book.bible()["tone"] == "quiet drama"
    assert len(calls) == 3                          # bible + chapter + one retry
