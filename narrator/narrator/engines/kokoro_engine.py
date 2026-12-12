"""Kokoro (offline, free). Natural timbre but a limited actor: it cannot whisper or cry on cue.
What we can control, we control the way a narrator would:

- Pace. Audiobooks are read at ~150-160 words a minute; Kokoro's default is ~200. We slow it,
  and the director's notes move it faster or slower from there.
- Breath between sentences. Each sentence is synthesized on its own and followed by a pause whose
  length depends on how it ended (a question, an ellipsis, a full stop) with a little human variation.
  Running sentences together at a fixed gap is one of the biggest "machine reading" tells.
- Voice quality. Kokoro's voices differ a lot in quality (graded A to F by its author). Casting
  prefers the good ones.
- The narrator does the voices. Instead of switching to a weaker voice for each character, the
  narrator's voice is blended a little toward a character voice ("bm_george:0.7+am_puck:0.3"),
  the way a human narrator colours a line without becoming someone else.
- Pronunciation fixes never get spelled out letter by letter: respellings like "DOR-ee-un" are
  turned into phonemes here instead of being passed to the phonemizer as capitals.
"""
from __future__ import annotations

import hashlib
import os
import re
import threading
from pathlib import Path

import numpy as np

from .base import SAMPLE_RATE, Engine, EngineError, Line

BASE = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/"
MODELS = {"fp32": "kokoro-v1.0.onnx", "fp16": "kokoro-v1.0.fp16.onnx", "int8": "kokoro-v1.0.int8.onnx"}
VOICES_FILE = "voices-v1.0.bin"
# fp32 is the reference quality, and on CPU it is also ~4x faster than int8 (measured: 3.7x vs 0.8x realtime).
DEFAULT_MODEL = "fp32"

# (id, gender, age, accent, grade, tags). Grades from Kokoro's VOICES.md: an estimate of each voice's
# training data quality/quantity. Low grades sound noticeably more synthetic.
VOICES = [
    ("af_heart", "female", "young adult", "american", "A", ["warm", "expressive", "storyteller"]),
    ("af_bella", "female", "young adult", "american", "A-", ["bright", "expressive"]),
    ("af_nicole", "female", "adult", "american", "B-", ["soft", "breathy", "intimate"]),
    ("af_aoede", "female", "adult", "american", "C+", ["smooth"]),
    ("af_kore", "female", "adult", "american", "C+", ["firm"]),
    ("af_sarah", "female", "adult", "american", "C+", ["clear"]),
    ("af_alloy", "female", "adult", "american", "C", ["even"]),
    ("af_nova", "female", "adult", "american", "C", ["bright"]),
    ("af_sky", "female", "young adult", "american", "C-", ["light"]),
    ("af_jessica", "female", "young adult", "american", "D", ["casual"]),
    ("af_river", "female", "adult", "american", "D", ["calm"]),
    ("am_fenrir", "male", "adult", "american", "C+", ["deep"]),
    ("am_michael", "male", "adult", "american", "C+", ["warm", "smooth"]),
    ("am_puck", "male", "young adult", "american", "C+", ["upbeat", "bright"]),
    ("am_echo", "male", "adult", "american", "D", ["even"]),
    ("am_eric", "male", "adult", "american", "D", ["clear"]),
    ("am_liam", "male", "young adult", "american", "D", ["casual"]),
    ("am_onyx", "male", "middle-aged", "american", "D", ["deep", "gravelly"]),
    ("am_adam", "male", "adult", "american", "F+", ["firm"]),
    ("bf_emma", "female", "adult", "british", "B-", ["warm", "smooth", "storyteller"]),
    ("bf_isabella", "female", "young adult", "british", "C", ["bright"]),
    ("bf_alice", "female", "adult", "british", "D", ["clear"]),
    ("bf_lily", "female", "young adult", "british", "D", ["soft"]),
    ("bm_george", "male", "middle-aged", "british", "C", ["warm", "mature", "storyteller"]),
    ("bm_fable", "male", "adult", "british", "C", ["expressive", "bright"]),
    ("bm_lewis", "male", "adult", "british", "D+", ["deep"]),
    ("bm_daniel", "male", "adult", "british", "D", ["even"]),
]
GRADE_POINTS = {"A": 4.0, "A-": 3.6, "B+": 3.2, "B": 3.0, "B-": 2.6, "C+": 2.0, "C": 1.6, "C-": 1.2,
                "D+": 0.6, "D": 0.0, "D-": -0.4, "F+": -1.0, "F": -1.5}

BASE_SPEED = 0.88   # Kokoro at 1.0 reads ~205 wpm; 0.88 plus sentence pauses lands near 150 wpm overall
SLOW = re.compile(r"\b(slow|whisper|hush|quiet|soft|tender|grief|tired|exhaust|weary|sad|heavy|land|linger|savou?r|"
                  r"careful|hesitant|trail|murmur|gentle|dread|grave|reveren|haunt|broken|falter|dazed|melanchol|"
                  r"wistful|sombre|solemn|deliberate|dream)", re.I)
FAST = re.compile(r"\b(fast|quick|urgent|rapid|excit|panic|frantic|breathless|shout|yell|angry|furious|rush|tumbl|"
                  r"eager|snap|brisk|impatient|hurr|gush|chatter|rattl)", re.I)
# Sentence ends, keeping closing quotes with the sentence; split before the next capital/quote.
SENT_SPLIT = re.compile(r"(?:(?<=[.!?…])|(?<=[.!?…][\"”’)]))\s+(?=[\"“‘(]?[A-Z0-9])")
RESPELLING = re.compile(r"\b(?=[A-Za-z-]*[A-Z]{2})[A-Za-z]+(?:-[A-Za-z]+)+\b")
CONSONANT_IPA = {"sh": "ʃ", "ch": "tʃ", "th": "θ", "dh": "ð", "zh": "ʒ", "ng": "ŋ", "j": "dʒ", "y": "j"}


def grade_of(vid: str) -> str:
    return next((v[4] for v in VOICES if v[0] == vid), "C")


def parse_voice(spec: str) -> list[tuple[str, float]]:
    """'bm_george' or 'bm_george:0.7+am_puck:0.3' -> [(id, weight)] normalized to sum 1."""
    parts = []
    for p in spec.split("+"):
        vid, _, w = p.strip().partition(":")
        parts.append((vid.strip(), float(w) if w else 1.0))
    total = sum(w for _, w in parts) or 1.0
    return [(v, w / total) for v, w in parts]


def split_sentences(text: str) -> list[str]:
    """Sentences, but never split after an initial ("J. M. Barrie") or a lone abbreviation."""
    out: list[str] = []
    for s in SENT_SPLIT.split(text.strip()):
        if not s.strip():
            continue
        if out and re.search(r"(?:^|[\s(“\"])(?:[A-Z]|St|No|Vol|Ch|pp?|vs|etc|viz|cf)\.$", out[-1]):
            out[-1] += " " + s
        else:
            out.append(s)
    return out


def sentence_pause(sentence: str, rng: np.random.Generator) -> float:
    s = sentence.rstrip("\"”’) ")
    if s.endswith("…"):
        base = 0.62
    elif s.endswith("?"):
        base = 0.50
    elif s.endswith("!"):
        base = 0.48
    elif s.endswith((":", ";")):
        base = 0.32
    elif s.endswith(("—", "-", ",")):
        base = 0.18
    else:
        base = 0.42
    return float(base * 0.88 * rng.uniform(0.85, 1.18))


class KokoroEngine(Engine):
    name = "kokoro"
    max_chars = 700            # a take; each sentence inside it is synthesized separately
    concurrency = 1
    quality = "offline"
    default_mode = "full"      # takes are split by speaker so the narrator can "do" each voice
    voice_style = "narrator"   # casting: blend the narrator toward a character voice instead of swapping voices

    def __init__(self):
        self.dir = Path(os.environ.get("NARRATOR_KOKORO_DIR", Path.home() / ".cache" / "narrator" / "kokoro"))
        self.model = os.environ.get("NARRATOR_KOKORO_MODEL", DEFAULT_MODEL)
        if self.model not in MODELS:
            raise EngineError(f"NARRATOR_KOKORO_MODEL must be one of {', '.join(MODELS)}")
        self._k = None
        self._styles: dict[str, np.ndarray] = {}
        self._lock = threading.Lock()

    def settings_key(self):
        return f"kokoro:v1.0-{self.model}:paced-v2:{BASE_SPEED}"

    def check(self):
        try:
            import kokoro_onnx  # noqa: F401
        except ImportError:
            raise EngineError("Offline engine needs: pip install kokoro-onnx")
        self.dir.mkdir(parents=True, exist_ok=True)
        for f in (MODELS[self.model], VOICES_FILE):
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
            self._k = Kokoro(str(self.dir / MODELS[self.model]), str(self.dir / VOICES_FILE))
        return self._k

    def voices(self):
        return [{"id": v, "name": v, "gender": g, "age": a, "accent": acc, "grade": gr,
                 "quality": GRADE_POINTS.get(gr, 1.0), "tags": t} for v, g, a, acc, gr, t in VOICES]

    def valid_voice(self, spec: str) -> bool:
        known = {v[0] for v in VOICES}
        try:
            return all(v in known for v, _ in parse_voice(spec))
        except ValueError:
            return False

    def blend(self, base: str, other: str, amount: float) -> str:
        """The narrator 'doing' a character: mostly the narrator, coloured toward another voice."""
        if other == base or amount <= 0:
            return base
        return f"{base}:{1 - amount:.2f}+{other}:{amount:.2f}"

    def _style(self, spec: str) -> np.ndarray:
        if spec not in self._styles:
            k = self._kokoro()
            parts = parse_voice(spec)
            self._styles[spec] = sum(k.get_voice_style(v) * w for v, w in parts).astype(np.float32)
        return self._styles[spec]

    @staticmethod
    def speed_for(line: Line) -> float:
        d = f"{line.direction} {line.cue}"
        speed = BASE_SPEED
        if SLOW.search(d):
            speed -= 0.06
        if FAST.search(d):
            speed += 0.07
        return speed

    def phonemes(self, text: str, lang: str) -> str:
        """Phonemize, turning respellings (DOR-ee-un) into phonemes so they are never spelled out."""
        tok = self._kokoro().tokenizer
        out, pos = [], 0
        for m in RESPELLING.finditer(text):
            out.append(tok.phonemize(text[pos:m.start()], lang))
            out.append(self.respelling_ipa(m.group(0), lang))
            pos = m.end()
        out.append(tok.phonemize(text[pos:], lang))
        return " ".join(x.strip() for x in out if x.strip())

    def respelling_ipa(self, word: str, lang: str) -> str:
        tok = self._kokoro().tokenizer
        ipa = []
        for syl in word.split("-"):
            low = syl.lower()
            if not re.search(r"[aeiouy]", low) or low in CONSONANT_IPA:
                p = CONSONANT_IPA.get(low) or tok.phonemize(low + "a", lang).rstrip("ɐaə ")
            else:
                p = tok.phonemize(low, lang)
            p = re.sub(r"[ˈˌ\s.,]", "", p)
            ipa.append(("ˈ" if syl.isupper() and len(syl) > 1 else "") + p)
        return "".join(ipa)

    def synthesize(self, line: Line) -> np.ndarray:
        parts = parse_voice(line.voice)
        lang = "en-gb" if max(parts, key=lambda p: p[1])[0].startswith("b") else "en-us"
        seed = int(hashlib.sha1(line.text.encode()).hexdigest()[:8], 16)
        rng = np.random.default_rng(seed)
        speed = self.speed_for(line)
        sentences = split_sentences(line.text)
        out = []
        with self._lock:
            style = self._style(line.voice)
            for i, s in enumerate(sentences):
                ph = self.phonemes(s, lang)
                if not ph:
                    continue
                # a little natural variation in pace from sentence to sentence
                sp = float(speed * rng.uniform(0.975, 1.025))
                audio, sr = self._kokoro().create(ph, voice=style, speed=sp, lang=lang, is_phonemes=True,
                                                  sentence_pause=0.0, clause_pause=0.0)
                if sr != SAMPLE_RATE:
                    raise EngineError(f"Kokoro returned {sr} Hz")
                out.append(np.asarray(audio, dtype=np.float32))
                if i < len(sentences) - 1:
                    out.append(np.zeros(int(SAMPLE_RATE * sentence_pause(s, rng)), dtype=np.float32))
        if not out:
            raise EngineError(f"Nothing to say in {line.text!r}")
        return np.concatenate(out)
