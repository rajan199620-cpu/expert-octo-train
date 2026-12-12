"""A book workspace on disk.

books/<slug>/
  meta.json              title, author, source, chapter list
  chapters/ch001.json    {"title", "paragraphs": [str, ...]}  (cleaned source text; "* * *" marks a scene break)
  bible.json             cast + tone + pronunciations (written by the director, editable by you)
  scripts/ch001.json     the performance script for a chapter (written by the director, editable by you)
  lexicon.json           your pronunciation fixes: {"Hermione": "her-MY-oh-nee"}
  cache/                 one wav per rendered line, keyed by a hash of everything that affects it
  audio/ch001.wav        mastered chapter audio, plus ch001.mp3 and ch001.timings.json
  player/index.html      the read-along player
  <slug>.m4b             the finished audiobook with chapter marks
"""
from __future__ import annotations

import json
import os
import re
import tempfile
import unicodedata
from pathlib import Path

SCENE_BREAK = "* * *"


def slugify(text: str) -> str:
    text = unicodedata.normalize("NFKD", text).encode("ascii", "ignore").decode()
    text = re.sub(r"[^a-zA-Z0-9]+", "-", text).strip("-").lower()
    return text[:60] or "book"


def read_json(path: Path, default=None):
    if not path.exists():
        return default
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def write_json(path: Path, data) -> None:
    """Atomic write so a crash never leaves a half-written script or bible."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=path.parent, suffix=".tmp")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


class Book:
    def __init__(self, root: Path):
        self.root = Path(root)

    @classmethod
    def open(cls, ref: str, books_dir: Path) -> "Book":
        p = Path(ref)
        if (p / "meta.json").exists():
            return cls(p)
        p = books_dir / ref
        if (p / "meta.json").exists():
            return cls(p)
        raise SystemExit(f"No book workspace found for '{ref}'. Run `narrate ingest <file>` first.")

    # paths
    @property
    def meta_path(self): return self.root / "meta.json"
    @property
    def bible_path(self): return self.root / "bible.json"
    @property
    def lexicon_path(self): return self.root / "lexicon.json"
    @property
    def cache_dir(self): return self.root / "cache"
    @property
    def audio_dir(self): return self.root / "audio"
    @property
    def player_dir(self): return self.root / "player"

    def chapter_path(self, n: int) -> Path: return self.root / "chapters" / f"ch{n:03d}.json"
    def script_path(self, n: int) -> Path: return self.root / "scripts" / f"ch{n:03d}.json"

    # data
    @property
    def meta(self) -> dict: return read_json(self.meta_path, {})
    @property
    def slug(self) -> str: return self.root.name

    def chapter_numbers(self) -> list[int]:
        return [c["n"] for c in self.meta.get("chapters", [])]

    def chapter(self, n: int) -> dict: return read_json(self.chapter_path(n))
    def script(self, n: int) -> dict | None: return read_json(self.script_path(n))

    def bible(self) -> dict:
        return read_json(self.bible_path) or default_bible(self.meta)

    def save_bible(self, bible: dict) -> None: write_json(self.bible_path, bible)

    def lexicon(self) -> dict:
        lex = dict(self.bible().get("pronunciations", {}))
        lex.update(read_json(self.lexicon_path, {}) or {})  # yours wins over the director's
        return lex


def default_bible(meta: dict) -> dict:
    return {
        "title": meta.get("title", ""),
        "author": meta.get("author", ""),
        "tone": "",
        "narrator": {
            "gender": "neutral",
            "age": "adult",
            "accent": "",
            "persona": "A warm, intimate storyteller who has read this book many times and loves it. "
                       "Unhurried, never theatrical in narration, leans in at tense moments.",
            "voices": {},
        },
        "characters": {},
        "pronunciations": {},
    }


def parse_chapter_range(spec: str | None, available: list[int]) -> list[int]:
    if not spec or spec == "all":
        return available
    chosen: set[int] = set()
    for part in spec.split(","):
        part = part.strip()
        if "-" in part:
            a, b = part.split("-", 1)
            chosen.update(range(int(a), int(b) + 1))
        elif part:
            chosen.add(int(part))
    missing = sorted(chosen - set(available))
    if missing:
        raise SystemExit(f"Chapters not in this book: {missing}. Available: {available[0]}-{available[-1]}")
    return sorted(chosen)
