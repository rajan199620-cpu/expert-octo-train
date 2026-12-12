from __future__ import annotations

import io
import random
import subprocess
import time
from dataclasses import dataclass, field

import numpy as np

SAMPLE_RATE = 24000   # every engine returns mono float32 at this rate


@dataclass
class Line:
    """One unit of speech to synthesize, with everything the engine may use."""
    text: str                    # spoken form (lexicon applied)
    voice: str                   # engine voice id
    direction: str = ""          # actable note from the director
    cue: str = ""                # audio tag ("whispers")
    persona: str = ""            # how this speaker sounds, from the bible
    tone: str = ""               # tone of the book
    speaker: str = "narrator"
    extra: dict = field(default_factory=dict)


class EngineError(RuntimeError):
    pass


class Engine:
    name = "base"
    max_chars = 1200          # longest text sent in one call; longer lines are split at sentences
    concurrency = 2
    quality = "cloud"         # "cloud" = human-grade expressive; "offline" = preview grade
    default_mode = "solo"     # "solo": one narrator performs every voice; "full": a voice per character

    def voices(self) -> list[dict]:
        """[{id, name, gender, age, accent, tags}]"""
        raise NotImplementedError

    def synthesize(self, line: Line) -> np.ndarray:
        raise NotImplementedError

    def settings_key(self) -> str:
        """Anything besides the line that changes the audio (model, settings). Part of the cache key."""
        return self.name

    def check(self) -> None:
        """Raise EngineError with a helpful message if the engine cannot run."""


def performance_notes(line: Line) -> tuple[str, list[str]]:
    """For a take with several lines: (character voicing guide, numbered line-by-line notes).
    Each note quotes the first words of its line so the engine can match note to text."""
    pieces = line.extra.get("pieces") or []
    if len(pieces) <= 1:
        return "", []
    chars, notes = {}, []
    for i, p in enumerate(pieces, 1):
        words = p["spoken"].split()
        opening = " ".join(words[:7]) + (" ..." if len(words) > 7 else "")
        who = "" if p["speaker"] == line.speaker else f" ({p['speaker']})"
        how = ", ".join(x for x in (p["cue"], p["direction"]) if x) or "natural"
        notes.append(f"{i}. {opening}{who}: {how}")
        if p["speaker"] != line.speaker and p["speaker"] not in chars:
            chars[p["speaker"]] = p.get("persona") or ""
    guide = ""
    if chars:
        guide = ("Voice each character with a subtle, consistent shift, as one skilled human narrator would "
                 "(never a caricature), then return to the narrating voice: "
                 + "; ".join(f"{n}: {d}" if d else n for n, d in chars.items()))
    return guide, notes


def with_retries(fn, what: str, attempts: int = 6):
    """Retry transient failures (429, 5xx, network) with exponential backoff and jitter."""
    import requests
    delay = 2.0
    for i in range(attempts):
        try:
            return fn()
        except requests.HTTPError as e:
            code = e.response.status_code if e.response is not None else 0
            if code in (429, 500, 502, 503, 504) and i < attempts - 1:
                ra = e.response.headers.get("retry-after") if e.response is not None else None
                wait = float(ra) if ra and ra.replace(".", "", 1).isdigit() else delay
                time.sleep(min(wait, 60) + random.random())
                delay = min(delay * 2, 60)
                continue
            body = (e.response.text[:400] if e.response is not None else "")
            raise EngineError(f"{what}: HTTP {code}: {body}") from None
        except (requests.ConnectionError, requests.Timeout) as e:
            if i < attempts - 1:
                time.sleep(delay + random.random())
                delay = min(delay * 2, 60)
                continue
            raise EngineError(f"{what}: network error: {e}") from None


def pcm16_to_float(data: bytes) -> np.ndarray:
    return np.frombuffer(data, dtype="<i2").astype(np.float32) / 32768.0


def decode_with_ffmpeg(data: bytes) -> np.ndarray:
    """Any compressed audio -> mono float32 at SAMPLE_RATE."""
    p = subprocess.run(
        ["ffmpeg", "-hide_banner", "-loglevel", "error", "-i", "pipe:0", "-ac", "1", "-ar", str(SAMPLE_RATE),
         "-f", "f32le", "pipe:1"], input=data, capture_output=True)
    if p.returncode != 0:
        raise EngineError(f"ffmpeg could not decode engine audio: {p.stderr.decode()[:300]}")
    return np.frombuffer(p.stdout, dtype="<f4").copy()


def wav_bytes_to_float(data: bytes) -> np.ndarray:
    import soundfile as sf
    audio, sr = sf.read(io.BytesIO(data), dtype="float32", always_2d=True)
    audio = audio.mean(axis=1)
    if sr != SAMPLE_RATE:
        return decode_with_ffmpeg(data)
    return audio
