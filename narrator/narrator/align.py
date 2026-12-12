"""Word timings for the read-along player, with no speech recognition.

The offline engine speaks one sentence at a time and puts digital silence (exact zeros) between
sentences, so every sentence boundary can be found exactly in the take. Words inside a sentence
are placed by their length, which is close because speech rate within one sentence is steady.
When the boundaries can't be matched to the text (other engines, odd punctuation), the words are
spread over the whole take with extra time at punctuation, which is still close.
"""
from __future__ import annotations

import re

import numpy as np

# what the offline engine splits on (it sees "Mister", not "Mr.", so those never end a sentence)
SENT_END = re.compile(r"[.!?…][\"”’)]*$")
NEXT_START = re.compile(r"^[\"“‘(]?[A-Z0-9]")
NO_END = re.compile(r"^[\"“‘(]?(?:Mr|Mrs|Messrs|Dr|Mme|Mlle|St|No|Vol|Ch|pp?|vs|etc|viz|cf|&c|[A-Z])\.$")


def sentence_word_counts(words: list[str]) -> list[int]:
    """How many of these words fall in each spoken sentence."""
    counts, n = [], 0
    for i, w in enumerate(words):
        n += 1
        nxt = words[i + 1] if i + 1 < len(words) else None
        if nxt is None or (SENT_END.search(w) and not NO_END.match(w) and NEXT_START.match(nxt)):
            counts.append(n)
            n = 0
    return counts


def silent_gaps(audio: np.ndarray, sr: int, min_gap: float = 0.08) -> list[tuple[int, int]]:
    """Runs of exact digital silence at least min_gap long: [(start_sample, end_sample)]."""
    if len(audio) == 0:
        return []
    z = np.concatenate([[0], (np.abs(audio) < 1e-7).astype(np.int8), [0]])
    d = np.diff(z)
    starts, ends = np.where(d == 1)[0], np.where(d == -1)[0]
    # only gaps between sounds: silence at the very start or end of a take is padding, not a boundary
    keep = ((ends - starts) >= int(min_gap * sr)) & (starts > 0) & (ends < len(audio))
    return list(zip(starts[keep].tolist(), ends[keep].tolist()))


def _weight(w: str) -> float:
    return len(w) + 1.0 + (3.0 if re.search(r"[,;:—–-]$", w) else 0.0)


def _spread(words: list[str], start: float, end: float) -> list[float]:
    ws = [_weight(w) for w in words]
    total = sum(ws) or 1.0
    out, t = [], start
    for x in ws:
        out.append(t)
        t += (end - start) * x / total
    return out


def word_starts(words: list[str], start: float, end: float, audio: np.ndarray | None = None,
                sr: int = 24000) -> tuple[list[float], bool]:
    """Start time of every word in a take that runs from start to end (seconds in the chapter).
    Returns (times, exact) where exact means the sentence boundaries came from the audio."""
    if not words:
        return [], False
    counts = sentence_word_counts(words)
    if audio is not None and len(counts) > 1:
        gaps = silent_gaps(audio, sr)
        if len(gaps) == len(counts) - 1:
            bounds = [0] + [x for g in gaps for x in g] + [len(audio)]
            times, k = [], 0
            for j, n in enumerate(counts):
                s, e = start + bounds[2 * j] / sr, start + bounds[2 * j + 1] / sr
                times += _spread(words[k:k + n], s, e)
                k += n
            return times, True
    if len(counts) <= 1 and audio is not None:
        return _spread(words, start, end), True
    # no usable boundaries: spread over the take, with room for a pause after each sentence
    pause_w = 12.0                                       # a sentence pause weighs about a dozen letters
    total = sum(_weight(w) for w in words) + pause_w * (len(counts) - 1)
    out, t, k, step = [], start, 0, (end - start) / total
    for j, n in enumerate(counts):
        for w in words[k:k + n]:
            out.append(t)
            t += step * _weight(w)
        if j < len(counts) - 1:
            t += step * pause_w
        k += n
    return out, False
