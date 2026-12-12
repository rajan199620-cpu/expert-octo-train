"""ElevenLabs (Eleven v3): the most expressive engine for narration; takes inline audio tags."""
from __future__ import annotations

import os

import numpy as np

from .base import Engine, EngineError, Line, decode_with_ffmpeg, with_retries

API = "https://api.elevenlabs.io/v1"

# Eleven v3 has no free-text instruction field: emotion comes from inline audio tags. When the
# director gave no explicit cue, translate the direction into one well-known v3 tag.
TAG_WORDS = [
    ("whisper", "whispers"), ("hush", "whispers"), ("barely voiced", "whispers"),
    ("shout", "shouting"), ("yell", "shouting"), ("scream", "shouting"),
    ("sob", "crying"), ("tears", "crying"), ("crying", "crying"), ("breaking", "emotional"),
    ("laugh", "laughs"), ("chuckl", "chuckles"), ("sigh", "sighs"), ("exhale", "exhales"),
    ("sarcas", "sarcastic"), ("mock", "sarcastic"), ("dry", "deadpan"), ("deadpan", "deadpan"),
    ("tease", "playfully"), ("teasing", "playfully"), ("playful", "playfully"), ("mischiev", "mischievously"),
    ("nervous", "nervous"), ("anxious", "nervous"), ("hesitant", "hesitant"), ("faltering", "hesitant"),
    ("angry", "angry"), ("furious", "angry"), ("snapping", "annoyed"), ("irritat", "annoyed"),
    ("cold", "coldly"), ("menac", "menacing"), ("threat", "menacing"), ("gruff", "gruffly"),
    ("worried", "worried"), ("concern", "concerned"), ("fear", "scared"), ("panic", "panicked"),
    ("excit", "excited"), ("joy", "happy"), ("delight", "happy"), ("cheer", "cheerfully"),
    ("sad", "sad"), ("grief", "sorrowful"), ("bitter", "bitterly"), ("resign", "resigned"),
    ("tender", "tenderly"), ("gentle", "gently"), ("warm", "warmly"), ("soft", "softly"),
    ("curious", "curious"), ("wonder", "awed"), ("surpris", "surprised"), ("shock", "shocked"),
    ("firm", "firmly"), ("defiant", "defiant"), ("resolv", "determined"), ("plead", "pleading"),
    ("desperat", "desperate"), ("exhaust", "tired"), ("tired", "tired"), ("weary", "tired"),
    ("thought", "thoughtful"), ("dream", "dreamily"), ("relie", "relieved"),
]


def derive_tag(direction: str) -> str:
    d = (direction or "").lower()
    hits = [(d.find(w), tag) for w, tag in TAG_WORDS if w in d]
    return min(hits)[1] if hits else ""      # the earliest emotion word is usually the main one


class ElevenLabsEngine(Engine):
    name = "elevenlabs"
    max_chars = 1500
    concurrency = int(os.environ.get("NARRATOR_ELEVENLABS_CONCURRENCY", "3"))

    def __init__(self):
        self.key = os.environ.get("ELEVENLABS_API_KEY") or os.environ.get("XI_API_KEY")
        self.model = os.environ.get("NARRATOR_ELEVENLABS_MODEL", "eleven_v3")
        # v3 stability: 0.0 creative, 0.5 natural, 1.0 robust. Natural is the narration sweet spot.
        self.stability = float(os.environ.get("NARRATOR_ELEVENLABS_STABILITY", "0.5"))
        self._voices = None

    def check(self):
        if not self.key:
            raise EngineError("Set ELEVENLABS_API_KEY (elevenlabs.io > Profile > API keys).")

    def settings_key(self):
        return f"elevenlabs:{self.model}:{self.stability}"

    def voices(self):
        if self._voices is not None:
            return self._voices
        import requests

        def go():
            r = requests.get(f"{API}/voices", headers={"xi-api-key": self.key}, timeout=60)
            r.raise_for_status()
            return r.json()

        data = with_retries(go, "ElevenLabs voices")
        out = []
        for v in data.get("voices", []):
            lab = v.get("labels") or {}
            tags = [t for t in (lab.get("description"), lab.get("descriptive"), lab.get("use_case"), lab.get("use case"),
                                v.get("description")) if t]
            out.append({"id": v["voice_id"], "name": v.get("name", v["voice_id"]),
                        "gender": (lab.get("gender") or "").lower(), "age": (lab.get("age") or "").replace("_", " "),
                        "accent": lab.get("accent", ""), "tags": " ".join(tags).lower().split()})
        self._voices = out
        return out

    def text_with_tags(self, line: Line) -> str:
        if not self.model.startswith("eleven_v3"):
            return line.text
        pieces = line.extra.get("pieces") or [{"spoken": line.text, "cue": line.cue, "direction": line.direction}]
        # v3 takes audio tags inline, so each line of a take gets its own emotion. Repeating the same
        # tag on consecutive lines is dropped: the mood carries over, and fewer tags sound more natural.
        out, prev = [], ""
        for p in pieces:
            tag = p.get("cue") or derive_tag(p.get("direction", ""))
            if tag and tag != prev:
                out.append(f"[{tag}] {p['spoken']}")
            else:
                out.append(p["spoken"])
            prev = tag or prev
        return " ".join(out)

    def synthesize(self, line: Line) -> np.ndarray:
        import requests
        body = {
            "text": self.text_with_tags(line),
            "model_id": self.model,
            "voice_settings": {"stability": self.stability, "similarity_boost": 0.8, "use_speaker_boost": True},
        }
        if not self.model.startswith("eleven_v3"):
            body["voice_settings"]["style"] = 0.35
            if line.extra.get("previous_text"):
                body["previous_text"] = line.extra["previous_text"][-500:]
            if line.extra.get("next_text"):
                body["next_text"] = line.extra["next_text"][:300]

        def go():
            r = requests.post(f"{API}/text-to-speech/{line.voice}?output_format=mp3_44100_128", json=body,
                              headers={"xi-api-key": self.key, "accept": "audio/mpeg"}, timeout=180)
            r.raise_for_status()
            return r.content

        return decode_with_ffmpeg(with_retries(go, "ElevenLabs TTS"))
