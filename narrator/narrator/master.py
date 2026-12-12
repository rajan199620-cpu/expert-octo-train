"""Mastering: turn a pile of synthesized lines into something that sounds recorded by a person.

What separates a human recording from stitched TTS, and what this module does about it:
- Rhythm. Humans don't pause the same length every time. Pauses here depend on context
  (speaker change, paragraph, scene break, a director's beat) and vary a little, like breath.
- Level. Different voices and engines come out at different volumes. Each line is levelled to
  a speech target, but whispers stay softer and shouts stay louder: dynamics are kept, jumps are not.
- Air. Real recordings are never digitally silent. A faint room tone runs under everything,
  so gaps sound like a quiet booth instead of a dropout.
- Edges. Each clip is trimmed of the engine's own padding and faded by a few milliseconds,
  so there are no clicks or doubled gaps.
- Loudness. Two-pass EBU R128 normalisation to audiobook spec (about -19 LUFS, peaks under -3 dBTP,
  noise floor under -60 dB: the ACX submission standard).
"""
from __future__ import annotations

import json
import re
import subprocess
from pathlib import Path

import numpy as np
import soundfile as sf

from .engines.base import SAMPLE_RATE

SR = SAMPLE_RATE
SOFT = re.compile(r"\b(whisper|hush|murmur|breath|barely|under (the|his|her|their) breath|quiet|soft|low voice)", re.I)
LOUD = re.compile(r"\b(shout|yell|scream|roar|bellow|furious|at full volume|cry out|crying out)", re.I)


def db(x: float) -> float:
    return 20 * np.log10(max(x, 1e-9))


def frame_rms(a: np.ndarray, frame: int = 480) -> np.ndarray:
    n = len(a) // frame
    if n == 0:
        return np.array([np.sqrt(np.mean(a ** 2))]) if len(a) else np.array([0.0])
    return np.sqrt(np.mean(a[: n * frame].reshape(n, frame) ** 2, axis=1) + 1e-12)


def trim(a: np.ndarray, lead_ms: int = 30, tail_ms: int = 90) -> np.ndarray:
    """Remove the engine's leading/trailing silence, keep a natural decay, fade the edges."""
    if len(a) == 0:
        return a
    frame = 240  # 10 ms
    r = frame_rms(a, frame)
    thresh = max(r.max() * 0.03, 10 ** (-55 / 20))
    voiced = np.where(r > thresh)[0]
    if len(voiced) == 0:
        return np.zeros(0, dtype=np.float32)
    start = max(0, voiced[0] * frame - lead_ms * SR // 1000)
    end = min(len(a), (voiced[-1] + 1) * frame + tail_ms * SR // 1000)
    out = a[start:end].astype(np.float32).copy()
    fi, fo = min(len(out), SR * 6 // 1000), min(len(out), SR * 30 // 1000)
    out[:fi] *= np.linspace(0, 1, fi, dtype=np.float32)
    out[len(out) - fo:] *= np.linspace(1, 0, fo, dtype=np.float32)
    return out


def level(a: np.ndarray, direction: str = "", cue: str = "") -> np.ndarray:
    """Bring speech to a consistent level while preserving intended dynamics."""
    if len(a) == 0:
        return a
    r = frame_rms(a)
    active = r[r > r.max() * 0.1]
    speech_rms = float(np.sqrt(np.mean(active ** 2))) if len(active) else float(r.mean())
    note = f"{direction} {cue}"
    target = -20.0
    if SOFT.search(note):
        target = -25.0
    elif LOUD.search(note):
        target = -17.5
    gain_db = float(np.clip(target - db(speech_rms), -30, 15))   # cutting is free; boosting is capped (noise)
    out = a * (10 ** (gain_db / 20))
    peak = np.abs(out).max()
    if peak > 0.89:               # soft-knee safety: tanh above -1 dBFS
        out = np.tanh(out / 0.89) * 0.89
    return out.astype(np.float32)


def room_tone(n: int, level_db: float = -66.0, seed: int = 7) -> np.ndarray:
    """Faint pink noise, like the air in a quiet booth. Built as a 20 s loop and tiled."""
    if n <= 0 or level_db <= -120:
        return np.zeros(max(n, 0), dtype=np.float32)
    rng = np.random.default_rng(seed)
    L = SR * 20
    spec = np.fft.rfft(rng.standard_normal(L))
    f = np.fft.rfftfreq(L, 1 / SR)
    f[0] = 1
    shape = 1 / np.sqrt(f)
    shape[f > 8000] *= np.exp(-(f[f > 8000] - 8000) / 3000)   # dull the top end, like a real room
    shape[f < 60] *= (f[f < 60] / 60)                          # no rumble
    loop = np.fft.irfft(spec * shape, n=L).astype(np.float32)
    loop /= np.sqrt(np.mean(loop ** 2)) + 1e-12
    loop *= 10 ** (level_db / 20)
    reps = int(np.ceil(n / L))
    return np.tile(loop, reps)[:n]


def breath(seed: int, level_db: float = -42.0) -> np.ndarray:
    """A soft inhale: shaped noise with the resonances of an open mouth, swelling then stopping.
    Narrators breathe before a new thought; total silence between paragraphs is a synthetic tell."""
    rng = np.random.default_rng(seed)
    dur = rng.uniform(0.28, 0.44)
    n = int(SR * dur)
    spec = np.fft.rfft(rng.standard_normal(n))
    f = np.fft.rfftfreq(n, 1 / SR)
    g = lambda c, w: np.exp(-0.5 * ((f - c) / w) ** 2)
    shape = (np.clip((f - 250) / 400, 0, 1) * np.exp(-np.maximum(f - 4500, 0) / 1500)
             * (0.35 + 1.4 * g(rng.uniform(950, 1250), 320) + 0.9 * g(rng.uniform(2200, 2700), 550)))
    y = np.fft.irfft(spec * shape, n=n)
    t = np.linspace(0, 1, n)
    env = np.sin(np.pi * np.clip(t ** 0.75, 0, 1)) ** 1.6      # swells, then closes a little faster
    y = y * env
    y /= np.sqrt(np.mean(y ** 2)) + 1e-12
    return (y * 10 ** (level_db / 20)).astype(np.float32)


def assemble(clips: list[tuple], lead_in: float = 0.8, tail: float = 2.5,
             tone_db: float = -66.0) -> tuple[np.ndarray, list[tuple[float, float]]]:
    """clips: [(audio, pause_after_seconds[, sound_before])] -> (chapter audio, [(start, end)] per clip).
    sound_before (e.g. a breath) is placed in the silence just before its clip, if it fits."""
    total = int(SR * (lead_in + tail)) + sum(len(c[0]) + int(SR * c[1]) for c in clips)
    out = np.zeros(total, dtype=np.float32)
    pos = int(SR * lead_in)
    spans = []
    prev_end = 0
    for clip in clips:
        audio, pause = clip[0], clip[1]
        pre = clip[2] if len(clip) > 2 else None
        if pre is not None and len(pre):
            gap_start = pos - len(pre) - int(SR * 0.1)        # breath ends ~0.1 s before the words
            if gap_start - prev_end >= int(SR * 0.18):
                out[gap_start: gap_start + len(pre)] += pre
        out[pos: pos + len(audio)] += audio
        prev_end = pos + len(audio)
        spans.append((pos / SR, (pos + len(audio)) / SR))
        pos += len(audio) + int(SR * pause)
    out = out[: pos + int(SR * tail)]
    out += room_tone(len(out), tone_db)
    return out, spans


# ---------- loudness + encoding (ffmpeg) ----------

def _run(cmd: list[str]) -> subprocess.CompletedProcess:
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        raise SystemExit(f"ffmpeg failed: {' '.join(cmd[:6])}...\n{p.stderr[-800:]}")
    return p


def loudnorm(src: Path, dst: Path, target_i: float = -19.0, tp: float = -3.5, lra: float = 11.0) -> dict:
    p = _run(["ffmpeg", "-hide_banner", "-nostats", "-i", str(src), "-af",
              f"loudnorm=I={target_i}:TP={tp}:LRA={lra}:print_format=json", "-f", "null", "-"])
    m = re.search(r"\{[^{}]*\"input_i\"[^{}]*\}", p.stderr, re.S)
    if not m:
        raise SystemExit("Could not measure loudness.")
    meas = json.loads(m.group(0))
    af = (f"loudnorm=I={target_i}:TP={tp}:LRA={lra}:measured_I={meas['input_i']}:measured_TP={meas['input_tp']}:"
          f"measured_LRA={meas['input_lra']}:measured_thresh={meas['input_thresh']}:offset={meas['target_offset']}:"
          f"linear=true:print_format=json")
    p = _run(["ffmpeg", "-hide_banner", "-nostats", "-y", "-i", str(src), "-af", af, "-ar", str(SR),
              "-c:a", "pcm_s16le", str(dst)])
    m = re.search(r"\{[^{}]*\"output_i\"[^{}]*\}", p.stderr, re.S)
    return json.loads(m.group(0)) if m else meas


def to_mp3(src: Path, dst: Path, bitrate: str = "64k") -> None:
    _run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(src), "-c:a", "libmp3lame",
          "-b:a", bitrate, str(dst)])


def write_wav(path: Path, audio: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    sf.write(str(path), np.clip(audio, -1, 1), SR, subtype="FLOAT")


def measure(path: Path) -> dict:
    """Integrated loudness, true peak and noise floor, for the ACX check."""
    a, _ = sf.read(str(path), dtype="float32")
    p = _run(["ffmpeg", "-hide_banner", "-nostats", "-i", str(path), "-af", "ebur128=peak=true", "-f", "null", "-"])
    i = re.findall(r"I:\s+(-?[\d.]+) LUFS", p.stderr)
    tp = re.findall(r"Peak:\s+(-?[\d.]+) dBFS", p.stderr)
    r = frame_rms(a, 480)
    floor = db(float(np.percentile(r, 3))) if len(r) else -120
    return {"lufs": float(i[-1]) if i else None, "true_peak_db": float(tp[-1]) if tp else None,
            "noise_floor_db": round(floor, 1), "rms_db": round(db(float(np.sqrt(np.mean(a ** 2)))), 1),
            "seconds": round(len(a) / SR, 1)}


def build_m4b(chapter_wavs: list[tuple[str, Path]], out: Path, title: str, author: str,
              cover: Path | None = None, narrator: str = "") -> None:
    """One audiobook file with chapter marks, metadata and cover art."""
    work = out.parent / ".m4b_work"
    work.mkdir(exist_ok=True)
    lst = work / "list.txt"
    lst.write_text("".join(f"file '{p.resolve().as_posix()}'\n" for _, p in chapter_wavs))
    meta = [";FFMETADATA1", f"title={_esc(title)}", f"artist={_esc(author)}", f"album={_esc(title)}",
            f"album_artist={_esc(author)}", "genre=Audiobook", f"comment={_esc('Narrated by ' + narrator) if narrator else ''}"]
    t = 0
    for name, p in chapter_wavs:
        dur_ms = int(sf.info(str(p)).duration * 1000)
        meta += ["[CHAPTER]", "TIMEBASE=1/1000", f"START={t}", f"END={t + dur_ms}", f"title={_esc(name)}"]
        t += dur_ms
    (work / "meta.txt").write_text("\n".join(meta) + "\n", encoding="utf-8")
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0", "-i", str(lst),
           "-i", str(work / "meta.txt")]
    if cover and cover.exists():
        cmd += ["-i", str(cover), "-map", "0:a", "-map", "2:v", "-c:v", "mjpeg", "-disposition:v", "attached_pic"]
    else:
        cmd += ["-map", "0:a"]
    cmd += ["-map_metadata", "1", "-map_chapters", "1", "-c:a", "aac", "-b:a", "64k", "-ac", "1",
            "-movflags", "+faststart", "-f", "mp4", str(out)]
    _run(cmd)


def _esc(s: str) -> str:
    return re.sub(r"([=;#\\\n])", r"\\\1", s or "")
