"""Text clean-up: what the listener should hear, and nothing they shouldn't.

Book files are full of things a human narrator silently skips: page numbers, running
headers, footnote markers, hyphenated line breaks, Gutenberg boilerplate. Reading those
aloud is the fastest way to sound like a machine.
"""
from __future__ import annotations

import re
from collections import Counter

from .project import SCENE_BREAK

SCENE_BREAK_RE = re.compile(r"^\s*(\*\s*){3,}\s*$|^\s*([#~•·◆◇❧⁂]\s*){1,5}$|^\s*(-\s*){3,}\s*$|^\s*_{3,}\s*$")
FOOTNOTE_RE = re.compile(r"(?<=[\w.,;:!?\"'”’)])\[(\d{1,3}|[a-z])\]|(?<=[a-z.,;:”’\"])[¹²³⁴⁵⁶⁷⁸⁹⁰]+")
PAGE_NUM_RE = re.compile(r"^\s*(page\s*)?\d{1,4}\s*$", re.I)
GUTENBERG_START = re.compile(r"\*\*\*\s*START OF (THE|THIS) PROJECT GUTENBERG.*?\*\*\*", re.I | re.S)
GUTENBERG_END = re.compile(r"\*\*\*\s*END OF (THE|THIS) PROJECT GUTENBERG", re.I)


def normalize_chars(text: str) -> str:
    text = text.replace("­", "")            # soft hyphen
    text = text.replace("﻿", "")
    text = text.replace(" ", " ").replace(" ", " ").replace(" ", " ")
    text = re.sub(r"[​-‍⁠]", "", text)
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    return text


def strip_gutenberg(text: str) -> str:
    m = GUTENBERG_START.search(text)
    if m:
        text = text[m.end():]
    m = GUTENBERG_END.search(text)
    if m:
        text = text[: m.start()]
    return text


def clean_paragraph(p: str) -> str:
    p = re.sub(r"(\w)-\n(\w)", r"\1\2", p)       # de-hyphenate line breaks
    p = re.sub(r"\s*\n\s*", " ", p)
    p = FOOTNOTE_RE.sub("", p)
    p = re.sub(r"[ \t]{2,}", " ", p)
    return p.strip()


def is_scene_break(line: str) -> bool:
    return bool(SCENE_BREAK_RE.match(line))


def text_to_paragraphs(text: str) -> list[str]:
    """Plain text (blank-line separated paragraphs) -> cleaned paragraphs with scene breaks."""
    text = normalize_chars(text)
    blocks = re.split(r"\n\s*\n", text)
    # Some .txt files hard-wrap with no blank lines between paragraphs but indent the first line.
    if len(blocks) <= 2 and text.count("\n") > 40:
        blocks = re.split(r"\n(?=[ \t]{2,}\S)", text)
    out: list[str] = []
    for b in blocks:
        if not b.strip():
            continue
        if is_scene_break(b.strip()):
            if out and out[-1] != SCENE_BREAK:
                out.append(SCENE_BREAK)
            continue
        if PAGE_NUM_RE.match(b):
            continue
        c = clean_paragraph(b)
        if c:
            out.append(c)
    while out and out[0] == SCENE_BREAK:
        out.pop(0)
    while out and out[-1] == SCENE_BREAK:
        out.pop()
    return out


def strip_repeated_page_furniture(pages: list[str]) -> list[str]:
    """Drop running headers/footers: short lines that repeat at the top/bottom of many PDF pages."""
    if len(pages) < 4:
        return pages
    edge = Counter()
    for pg in pages:
        lines = [l.strip() for l in pg.split("\n") if l.strip()]
        for l in lines[:2] + lines[-2:]:
            edge[re.sub(r"\d+", "#", l)] += 1
    threshold = max(3, len(pages) // 4)
    furniture = {k for k, v in edge.items() if v >= threshold and len(k) < 70 and not re.search(r"[.,;!?]$", k)}
    cleaned = []
    for pg in pages:
        lines = pg.split("\n")
        keep = []
        for i, l in enumerate(lines):
            s = l.strip()
            near_edge = i < 3 or i >= len(lines) - 3
            if near_edge and (re.sub(r"\d+", "#", s) in furniture or PAGE_NUM_RE.match(s)):
                continue
            keep.append(l)
        cleaned.append("\n".join(keep))
    return cleaned


HEADING_LINE = re.compile(r"^\s*((chapter|part|book|prologue|epilogue|interlude)\b.{0,50}|[0-9]{1,3}\.?|[IVXLC]{1,7}\.?)\s*$", re.I)


def pdf_lines_to_paragraphs(text: str) -> str:
    """PDF text comes as hard-wrapped lines. Rebuild paragraphs: a line that ends a sentence and is
    clearly shorter than the typical line ends a paragraph."""
    lines = text.split("\n")
    lengths = sorted(len(l) for l in lines if len(l.strip()) > 20)
    typical = lengths[int(len(lengths) * 0.6)] if lengths else 70
    out, cur = [], []
    for l in lines:
        s = l.rstrip()
        if not s.strip():
            if cur:
                out.append(" ".join(cur)); cur = []
            continue
        if HEADING_LINE.match(s):                 # a chapter heading is always its own paragraph
            if cur:
                out.append(" ".join(cur)); cur = []
            out.append(s.strip())
            continue
        cur.append(s.strip())
        if re.search(r"[.!?\"”’:]\s*$", s) and len(s) < typical * 0.8:
            out.append(" ".join(cur)); cur = []
    if cur:
        out.append(" ".join(cur))
    joined = "\n\n".join(out)
    return re.sub(r"(\w)- (\w)", r"\1\2", joined)


# ---------- spoken form ----------

def apply_lexicon(text: str, lexicon: dict[str, str]) -> str:
    """Replace words with how they should be said. Whole words, case-sensitive first, longest first."""
    if not lexicon:
        return text
    for word in sorted(lexicon, key=len, reverse=True):
        say = lexicon[word]
        if not word or not say:
            continue
        text = re.sub(rf"(?<![\w'’]){re.escape(word)}(?!\w)", say, text)
    return text


def spoken_text(text: str, lexicon: dict[str, str]) -> str:
    """What is actually sent to the voice engine. The read-along still shows the original."""
    t = apply_lexicon(text, lexicon)
    # Dashes, ellipses and quotes are kept on purpose: expressive engines use them for timing.
    # But a title's full stop is not the end of a sentence ("Mister. Gray" is a robotic tell),
    # and old typesetting's spaced dots (". . .") would be read as three full stops.
    for abbr, word in ABBREVIATIONS:
        t = re.sub(rf"\b{abbr}\.(?=\s|$)", word, t)
    t = re.sub(r"&c\.", "et cetera", t)
    t = re.sub(r"\s*\.(?:\s*\.){2,}", "…", t)       # ". . ." / "...." -> one ellipsis
    t = re.sub(r"…(?=\S)", "… ", t)
    t = re.sub(r"\s+", " ", t).strip()
    return t


ABBREVIATIONS = [("Mr", "Mister"), ("Mrs", "Missus"), ("Messrs", "Messieurs"), ("Dr", "Doctor"),
                 ("Mme", "Madame"), ("Mlle", "Mademoiselle")]


def norm_for_compare(text: str) -> str:
    """Loose form for checking the director kept every word: letters and digits only."""
    text = text.lower()
    text = text.replace("’", "'").replace("‘", "'").replace("“", '"').replace("”", '"')
    return re.sub(r"[^a-z0-9]+", "", text)
