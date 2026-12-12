"""OpenAI gpt-4o-mini-tts: cheap, takes free-text acting instructions."""
from __future__ import annotations

import os

import numpy as np

from .base import Engine, EngineError, Line, pcm16_to_float, performance_notes, with_retries

VOICES = [
    ("alloy", "neutral", "balanced"), ("ash", "male", "clear"), ("ballad", "male", "warm"),
    ("coral", "female", "warm"), ("echo", "male", "even"), ("fable", "male", "expressive"),
    ("nova", "female", "bright"), ("onyx", "male", "deep"), ("sage", "female", "calm"),
    ("shimmer", "female", "soft"), ("verse", "male", "expressive"), ("marin", "female", "natural"),
    ("cedar", "male", "natural"),
]


class OpenAIEngine(Engine):
    name = "openai"
    max_chars = 1800
    concurrency = int(os.environ.get("NARRATOR_OPENAI_CONCURRENCY", "4"))

    def __init__(self):
        self.key = os.environ.get("OPENAI_API_KEY")
        self.model = os.environ.get("NARRATOR_OPENAI_MODEL", "gpt-4o-mini-tts")

    def check(self):
        if not self.key:
            raise EngineError("Set OPENAI_API_KEY.")

    def settings_key(self):
        return f"openai:{self.model}"

    def voices(self):
        return [{"id": v, "name": v, "gender": g, "age": "adult", "accent": "", "tags": [t]} for v, g, t in VOICES]

    def synthesize(self, line: Line) -> np.ndarray:
        import requests
        instr = ["Narrate like a skilled human audiobook performer: natural breath, uneven human rhythm, no announcer tone."]
        if line.persona:
            instr.append(f"Voice: {line.persona}")
        if line.tone:
            instr.append(f"Book: {line.tone}")
        guide, notes = performance_notes(line)
        if guide:
            instr.append(guide)
        if notes:
            instr.append("Line by line:\n" + "\n".join(notes))
        elif line.direction or line.cue:
            instr.append(f"Delivery: {', '.join(x for x in (line.cue, line.direction) if x)}")
        body = {"model": self.model, "voice": line.voice, "input": line.text,
                "instructions": "\n".join(instr), "response_format": "pcm"}

        def go():
            r = requests.post("https://api.openai.com/v1/audio/speech", json=body, timeout=180,
                              headers={"Authorization": f"Bearer {self.key}"})
            r.raise_for_status()
            return r.content

        return pcm16_to_float(with_retries(go, "OpenAI TTS"))
