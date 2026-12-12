"""Google Gemini TTS: steerable with plain-language direction, strong long-form consistency."""
from __future__ import annotations

import base64
import os
import subprocess

import numpy as np

from .base import SAMPLE_RATE, Engine, EngineError, Line, pcm16_to_float, performance_notes, with_retries

API = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
# Tried in order until one exists for your key. Override with NARRATOR_GEMINI_MODEL.
MODELS = ["gemini-3.1-flash-tts-preview", "gemini-2.5-pro-preview-tts", "gemini-2.5-flash-preview-tts"]

# Google's prebuilt voices with their published one-word character, plus perceived gender.
VOICES = [
    ("Zephyr", "female", "bright"), ("Puck", "male", "upbeat"), ("Charon", "male", "informative"),
    ("Kore", "female", "firm"), ("Fenrir", "male", "excitable"), ("Leda", "female", "youthful"),
    ("Orus", "male", "firm"), ("Aoede", "female", "breezy"), ("Callirrhoe", "female", "easy-going"),
    ("Autonoe", "female", "bright"), ("Enceladus", "male", "breathy"), ("Iapetus", "male", "clear"),
    ("Umbriel", "male", "easy-going"), ("Algieba", "male", "smooth"), ("Despina", "female", "smooth"),
    ("Erinome", "female", "clear"), ("Algenib", "male", "gravelly"), ("Rasalgethi", "male", "informative"),
    ("Laomedeia", "female", "upbeat"), ("Achernar", "female", "soft"), ("Alnilam", "male", "firm"),
    ("Schedar", "male", "even"), ("Gacrux", "female", "mature"), ("Pulcherrima", "female", "forward"),
    ("Achird", "male", "friendly"), ("Zubenelgenubi", "male", "casual"), ("Vindemiatrix", "female", "gentle"),
    ("Sadachbia", "male", "lively"), ("Sadaltager", "male", "knowledgeable"), ("Sulafat", "female", "warm"),
]
AGE_HINT = {"Leda": "young adult", "Puck": "young adult", "Fenrir": "young adult", "Laomedeia": "young adult",
            "Gacrux": "middle-aged", "Algenib": "middle-aged", "Charon": "middle-aged", "Sadaltager": "middle-aged"}


class GeminiEngine(Engine):
    name = "gemini"
    max_chars = 1500
    concurrency = int(os.environ.get("NARRATOR_GEMINI_CONCURRENCY", "2"))

    def __init__(self):
        self.key = os.environ.get("GEMINI_API_KEY") or os.environ.get("GOOGLE_API_KEY")
        self.model = os.environ.get("NARRATOR_GEMINI_MODEL")

    def check(self):
        if not self.key:
            raise EngineError("Set GEMINI_API_KEY (free key at aistudio.google.com/apikey).")
        if not self.model:
            self.model = self._pick_model()

    def _pick_model(self) -> str:
        import requests
        for m in MODELS:
            r = requests.get(f"https://generativelanguage.googleapis.com/v1beta/models/{m}",
                             headers={"x-goog-api-key": self.key}, timeout=30)
            if r.status_code == 200:
                return m
            if r.status_code in (401, 403) and "API key" in r.text:
                raise EngineError(f"Gemini rejected the API key: {r.text[:200]}")
        raise EngineError(f"None of these Gemini TTS models are available to your key: {MODELS}. "
                          "Set NARRATOR_GEMINI_MODEL to one that is.")

    def settings_key(self):
        return f"gemini:{self.model}"

    def voices(self):
        return [{"id": v, "name": v, "gender": g, "age": AGE_HINT.get(v, "adult"), "accent": "", "tags": [t]}
                for v, g, t in VOICES]

    @staticmethod
    def prompt(line: Line) -> str:
        # Gemini TTS reads a structured prompt and performs only the transcript.
        guide, notes = performance_notes(line)
        parts = ["Perform the transcript below as a professional human audiobook narrator: natural breath, "
                 "uneven human rhythm, real feeling, never an announcer. Speak only the transcript."]
        if line.persona:
            parts.append(f"VOICE: {line.persona}")
        if line.tone:
            parts.append(f"BOOK: {line.tone}")
        if guide:
            parts.append(f"CHARACTERS: {guide}")
        if notes:
            parts.append("DIRECTOR'S NOTES, line by line:\n" + "\n".join(notes))
        else:
            note = ", ".join(x for x in (line.cue, line.direction) if x)
            if note:
                parts.append(f"DIRECTOR'S NOTE: {note}")
        parts.append(f"TRANSCRIPT:\n{line.text}")
        return "\n\n".join(parts)

    def synthesize(self, line: Line) -> np.ndarray:
        import requests
        body = {
            "contents": [{"parts": [{"text": self.prompt(line)}]}],
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "speechConfig": {"voiceConfig": {"prebuiltVoiceConfig": {"voiceName": line.voice}}},
            },
        }

        def go():
            r = requests.post(API.format(model=self.model), json=body, timeout=180,
                              headers={"x-goog-api-key": self.key})
            r.raise_for_status()
            return r.json()

        data = with_retries(go, "Gemini TTS")
        try:
            part = data["candidates"][0]["content"]["parts"][0]["inlineData"]
        except (KeyError, IndexError):
            reason = data.get("candidates", [{}])[0].get("finishReason") or data.get("promptFeedback")
            raise EngineError(f"Gemini returned no audio ({reason}).")
        raw = base64.b64decode(part["data"])
        mime = part.get("mimeType", "")          # e.g. "audio/L16;codec=pcm;rate=24000"
        rate = int(mime.split("rate=")[1].split(";")[0]) if "rate=" in mime else SAMPLE_RATE
        if rate == SAMPLE_RATE:
            return pcm16_to_float(raw)
        p = subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "s16le", "-ar", str(rate), "-ac", "1",
                            "-i", "pipe:0", "-ar", str(SAMPLE_RATE), "-f", "f32le", "pipe:1"],
                           input=raw, capture_output=True)
        if p.returncode != 0:
            raise EngineError("Could not resample Gemini audio.")
        return np.frombuffer(p.stdout, dtype="<f4").copy()
