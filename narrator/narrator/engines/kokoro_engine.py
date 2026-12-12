"""Kokoro (offline, free). Natural timbre but limited acting range: it cannot whisper or cry on
cue, so direction is mapped to pace only. Good for proofing a script; not the human-grade tier."""
from __future__ import annotations

import os
import re
import threading
from pathlib import Path

import numpy as np

from .base import SAMPLE_RATE, Engine, EngineError, Line

BASE = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/"
FILES = {"model": "kokoro-v1.0.int8.onnx", "voices": "voices-v1.0.bin"}

# (id, gender, age, accent, tags)
VOICES = [
    ("af_heart", "female", "young adult", "american", ["warm", "expressive"]),
    ("af_bella", "female", "young adult", "american", ["bright", "expressive"]),
    ("af_nicole", "female", "adult", "american", ["soft", "breathy"]),
    ("af_sarah", "female", "adult", "american", ["clear"]),
    ("af_sky", "female", "young adult", "american", ["light"]),
    ("af_aoede", "female", "adult", "american", ["smooth"]),
    ("af_kore", "female", "adult", "american", ["firm"]),
    ("af_nova", "female", "adult", "american", ["bright"]),
    ("af_river", "female", "adult", "american", ["calm"]),
    ("af_jessica", "female", "young adult", "american", ["casual"]),
    ("af_alloy", "female", "adult", "american", ["even"]),
    ("am_michael", "male", "adult", "american", ["warm", "smooth"]),
    ("am_fenrir", "male", "adult", "american", ["deep"]),
    ("am_puck", "male", "young adult", "american", ["upbeat"]),
    ("am_echo", "male", "adult", "american", ["even"]),
    ("am_eric", "male", "adult", "american", ["clear"]),
    ("am_liam", "male", "young adult", "american", ["casual"]),
    ("am_onyx", "male", "middle-aged", "american", ["deep", "gravelly"]),
    ("am_adam", "male", "adult", "american", ["firm"]),
    ("bf_emma", "female", "adult", "british", ["warm", "smooth"]),
    ("bf_isabella", "female", "young adult", "british", ["bright"]),
    ("bf_alice", "female", "adult", "british", ["clear"]),
    ("bf_lily", "female", "young adult", "british", ["soft"]),
    ("bm_george", "male", "middle-aged", "british", ["warm", "mature", "storyteller"]),
    ("bm_fable", "male", "adult", "british", ["expressive"]),
    ("bm_lewis", "male", "adult", "british", ["deep"]),
    ("bm_daniel", "male", "adult", "british", ["even"]),
]
SLOW = re.compile(r"\b(slow|whisper|hush|quiet|soft|tender|grief|tired|exhaust|weary|sad|heavy|land|linger|savou?r|careful|hesitant|trail|murmur|gentle|dread)", re.I)
FAST = re.compile(r"\b(fast|quick|urgent|rapid|excit|panic|frantic|breathless|shout|yell|angry|furious|rush|tumbl|eager|snap)", re.I)


class KokoroEngine(Engine):
    name = "kokoro"
    max_chars = 500            # Kokoro degrades past ~510 phonemes
    concurrency = 1
    quality = "offline"
    default_mode = "full"      # Kokoro cannot act out characters inside one take, so give each its own voice

    def __init__(self):
        self.dir = Path(os.environ.get("NARRATOR_KOKORO_DIR", Path.home() / ".cache" / "narrator" / "kokoro"))
        self._k = None
        self._lock = threading.Lock()

    def settings_key(self):
        return "kokoro:v1.0-int8"

    def check(self):
        try:
            import kokoro_onnx  # noqa: F401
        except ImportError:
            raise EngineError("Offline engine needs: pip install kokoro-onnx")
        self.dir.mkdir(parents=True, exist_ok=True)
        for f in FILES.values():
            p = self.dir / f
            if not p.exists() or p.stat().st_size < 1_000_000:
                self._download(f, p)

    def _download(self, fname: str, dest: Path):
        import requests
        print(f"Downloading offline voice model {fname} (one time)...")
        tmp = dest.with_suffix(".part")
        with requests.get(BASE + fname, stream=True, timeout=120) as r:
            if r.status_code != 200:
                raise EngineError(f"Could not download {fname}: HTTP {r.status_code}")
            with open(tmp, "wb") as f:
                for chunk in r.iter_content(1 << 20):
                    f.write(chunk)
        tmp.rename(dest)

    def _kokoro(self):
        if self._k is None:
            from kokoro_onnx import Kokoro
            self._k = Kokoro(str(self.dir / FILES["model"]), str(self.dir / FILES["voices"]))
        return self._k

    def voices(self):
        return [{"id": v, "name": v, "gender": g, "age": a, "accent": acc, "tags": t} for v, g, a, acc, t in VOICES]

    @staticmethod
    def speed_for(line: Line) -> float:
        d = f"{line.direction} {line.cue}"
        speed = 1.0
        if SLOW.search(d):
            speed -= 0.08
        if FAST.search(d):
            speed += 0.08
        return speed

    def synthesize(self, line: Line) -> np.ndarray:
        lang = "en-gb" if line.voice.startswith("b") else "en-us"
        with self._lock:
            audio, sr = self._kokoro().create(line.text, voice=line.voice, speed=self.speed_for(line), lang=lang)
        if sr != SAMPLE_RATE:
            raise EngineError(f"Kokoro returned {sr} Hz")
        return np.asarray(audio, dtype=np.float32)
