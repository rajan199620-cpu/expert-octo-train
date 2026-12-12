"""Render: script -> voice engine -> mastered chapter audio + timings for the read-along."""
from __future__ import annotations

import hashlib
import json
import random
import re
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

import numpy as np
import soundfile as sf

from . import align, master
from .casting import voice_for
from .engines import SAMPLE_RATE, Engine, EngineError, Line
from .project import SCENE_BREAK, Book, write_json
from .textclean import spoken_text

SMALL_NUMBERS = ("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen "
                 "sixteen seventeen eighteen nineteen twenty").split()
TENS = {2: "twenty", 3: "thirty", 4: "forty", 5: "fifty", 6: "sixty", 7: "seventy", 8: "eighty", 9: "ninety"}


def number_words(n: int) -> str:
    if n <= 20:
        return SMALL_NUMBERS[n]
    if n < 100:
        t, u = divmod(n, 10)
        return TENS[t] + (f"-{SMALL_NUMBERS[u]}" if u else "")
    return str(n)


def spoken_title(title: str) -> str:
    """'CHAPTER 3: The Long Night' -> 'Chapter Three. The Long Night.'"""
    t = title.strip()
    m = re.match(r"^(chapter|part|book)\s+(\d+)\b[\s.:—–-]*(.*)$", t, re.I)
    if m:
        head = f"{m.group(1).capitalize()} {number_words(int(m.group(2))).capitalize()}"
        t = f"{head}. {m.group(3)}" if m.group(3) else head
    elif re.fullmatch(r"\d+\.?", t):
        t = f"Chapter {number_words(int(t.rstrip('.'))).capitalize()}"
    t = t.strip()
    return t if t.endswith((".", "!", "?")) else t + "."


def split_sentences(text: str, limit: int) -> list[str]:
    if len(text) <= limit:
        return [text]
    sents = re.split(r"(?:(?<=[.!?…])|(?<=[.!?…][\"”’)]))\s+(?=[\"“‘(]?[A-Z0-9])", text)
    out, cur = [], ""
    for s in sents:
        while len(s) > limit:                        # a single monster sentence: break at a comma or space
            cut = max(s.rfind(", ", 0, limit), s.rfind("; ", 0, limit), s.rfind(" ", 0, limit))
            cut = cut if cut > limit // 3 else limit
            if cur:
                out.append(cur); cur = ""
            out.append(s[: cut + 1].strip()); s = s[cut + 1:].strip()
        if cur and len(cur) + 1 + len(s) > limit:
            out.append(cur); cur = s
        else:
            cur = f"{cur} {s}".strip()
    if cur:
        out.append(cur)
    return out


def build_units(book: Book, n: int, engine: Engine, credits: bool = True, mode: str | None = None) -> list[dict]:
    """Group script segments into the takes actually sent to the engine, with the pause after each.

    mode "solo": one narrator performs everything, a paragraph per take, shifting into each character's
                 voice the way a human narrator does. No seams mid-paragraph: the most natural sound.
    mode "full": a different voice per character (full-cast production). Consecutive lines of one
                 speaker in a paragraph are still performed as one take.
    """
    mode = mode or engine.default_mode
    script = book.script(n)
    if not script:
        raise SystemExit(f"Chapter {n} has no script. Run `narrate direct` first.")
    ch = book.chapter(n)
    bible = book.bible()
    lex = book.lexicon()
    tone = bible.get("tone", "")
    rng = random.Random(f"{book.slug}:{n}")       # reproducible "human" variation
    jitter = lambda x: round(x * rng.uniform(0.88, 1.12), 3)
    nv, npersona = voice_for(bible, "narrator", engine.name)

    def piece(seg_idx, text, speaker, direction, cue):
        _, persona = voice_for(bible, speaker, engine.name)
        return dict(seg=seg_idx, text=text, spoken=spoken_text(text, lex), speaker=speaker,
                    direction=direction, cue=cue, persona=persona)

    units: list[dict] = []
    first = book.chapter_numbers()[0] == n
    if credits and first and book.meta.get("title"):
        by = f", written by {book.meta['author']}" if book.meta.get("author") else ""
        units.append(dict(kind="credit", para=-1, speaker="narrator", voice=nv, persona=npersona, pause=jitter(2.0),
                          pieces=[piece(None, f"{book.meta['title']}{by}.", "narrator",
                                        "the opening announcement of the book: warm, unhurried, inviting", "")]))
    if ch.get("title") and not ch.get("synthetic_title"):
        units.append(dict(kind="title", para=-1, speaker="narrator", voice=nv, persona=npersona, pause=jitter(1.6),
                          pieces=[piece(None, spoken_title(ch["title"]), "narrator",
                                        "announcing the chapter, calm and clear, slight lift of anticipation", "")]))

    # 1) break any over-long segment at sentence boundaries (same segment index, same direction)
    flat = []
    for i, s in enumerate(script["segments"]):
        parts = split_sentences(s["text"], engine.max_chars)
        for k, t in enumerate(parts):
            flat.append(dict(s, seg=i, text=t, cue=s["cue"] if k == 0 else "",
                             pause_after=s["pause_after"] if k == len(parts) - 1 else 0.0))
    # 2) group into takes
    groups: list[dict] = []
    for f in flat:
        g = groups[-1] if groups else None
        take_speaker = "narrator" if mode == "solo" else f["speaker"]
        if (g and g["para"] == f["para"] and g["speaker"] == take_speaker and not g["pieces"][-1]["pause_after"]
                and sum(len(x["text"]) for x in g["pieces"]) + len(f["text"]) + 1 <= engine.max_chars):
            g["pieces"].append(f)
        else:
            groups.append(dict(para=f["para"], speaker=take_speaker, pieces=[f]))
    # 3) pauses between takes: depend on what is happening, never a fixed metronome
    paras = ch["paragraphs"]
    for gi, g in enumerate(groups):
        last = g["pieces"][-1]
        nxt = groups[gi + 1] if gi + 1 < len(groups) else None
        if last["pause_after"]:
            pause = last["pause_after"]
        elif nxt is None:
            pause = 0.0
        elif nxt["para"] == g["para"]:
            pause = 0.22 if nxt["pieces"][0]["speaker"] != last["speaker"] else 0.32
        else:
            between = paras[g["para"] + 1: nxt["para"]]
            a, b = last["speaker"], nxt["pieces"][0]["speaker"]
            if SCENE_BREAK in between:
                pause = 2.2
            elif a != "narrator" and b != "narrator" and a != b:
                pause = 0.45                       # quick back-and-forth dialogue
            elif a == "narrator" and b == "narrator":
                pause = 0.75
            else:
                pause = 0.6
        vid, persona = voice_for(bible, g["speaker"], engine.name)
        units.append(dict(kind="speech", para=g["para"], speaker=g["speaker"], voice=vid, persona=persona,
                          pause=jitter(pause),
                          pieces=[piece(f["seg"], f["text"], f["speaker"], f["direction"], f["cue"]) for f in g["pieces"]]))
    for u in units:
        u["spoken"] = " ".join(p["spoken"] for p in u["pieces"])
        u["text"] = " ".join(p["text"] for p in u["pieces"])
        u["segs"] = sorted({p["seg"] for p in u["pieces"] if p["seg"] is not None})
        u["direction"] = u["pieces"][0]["direction"]
        u["cue"] = u["pieces"][0]["cue"]
        u["tone"] = tone
        u["mode"] = mode
    for i, u in enumerate(units):             # context for engines that use it (ElevenLabs v2 stitching)
        u["previous_text"] = units[i - 1]["spoken"] if i else ""
        u["next_text"] = units[i + 1]["spoken"] if i + 1 < len(units) else ""
    return units


def unit_line(u: dict) -> Line:
    return Line(text=u["spoken"], voice=u["voice"], direction=u["direction"], cue=u["cue"], persona=u["persona"],
                tone=u["tone"], speaker=u["speaker"],
                extra={"previous_text": u.get("previous_text", ""), "next_text": u.get("next_text", ""),
                       "pieces": u["pieces"]})


def cache_path(book: Book, engine: Engine, u: dict) -> Path:
    key = json.dumps([engine.settings_key(), u["voice"], u["persona"], u["tone"] if engine.name != "kokoro" else "",
                      [[p["spoken"], p["speaker"], p["direction"], p["cue"], p["persona"]] for p in u["pieces"]]],
                     ensure_ascii=False)
    h = hashlib.sha256(key.encode()).hexdigest()[:24]
    return book.cache_dir / engine.name / f"{h}.wav"


def synthesize_units(book: Book, engine: Engine, units: list[dict], label: str) -> list[np.ndarray]:
    paths = [cache_path(book, engine, u) for u in units]
    todo = [i for i, p in enumerate(paths) if not p.exists()]
    if todo:
        print(f"  {label}: synthesizing {len(todo)} of {len(units)} lines with {engine.name}...", file=sys.stderr)
    t0 = time.time()
    done = 0

    def work(i):
        audio = engine.synthesize(unit_line(units[i]))
        if audio is None or len(audio) < SAMPLE_RATE * 0.05:
            raise EngineError(f"empty audio for: {units[i]['text'][:60]!r}")
        p = paths[i]
        p.parent.mkdir(parents=True, exist_ok=True)
        tmp = p.with_name(p.name + ".tmp")
        sf.write(str(tmp), audio, SAMPLE_RATE, subtype="PCM_16", format="WAV")
        tmp.replace(p)
        return i

    errors = []
    with ThreadPoolExecutor(max_workers=max(1, engine.concurrency)) as ex:
        futs = {ex.submit(work, i): i for i in todo}
        for f in as_completed(futs):
            try:
                f.result()
                done += 1
                if done % 10 == 0 or done == len(todo):
                    rate = done / max(time.time() - t0, 1e-6)
                    left = (len(todo) - done) / rate if rate else 0
                    print(f"    {done}/{len(todo)} lines  (~{int(left)}s left)", file=sys.stderr)
            except EngineError as e:
                errors.append(str(e))
                if len(errors) >= 3:
                    for other in futs:
                        other.cancel()
                    break
    if errors:
        raise SystemExit(f"{label}: voice engine failed ({len(errors)} error(s)); finished lines are cached, "
                         f"re-run to continue.\n  " + "\n  ".join(errors[:3]))
    out = []
    for p in paths:
        a, sr = sf.read(str(p), dtype="float32")
        out.append(a if a.ndim == 1 else a.mean(axis=1))
    return out


def render_chapter(book: Book, n: int, engine: Engine, preview: int | None = None,
                   credits: bool = True, room_tone_db: float = -66.0, mode: str | None = None,
                   breaths: bool = False) -> dict:
    units = build_units(book, n, engine, credits=credits, mode=mode)
    if preview:
        units = units[:preview]
        units[-1]["pause"] = 0.0
    label = f"Chapter {n}" + (" (preview)" if preview else "")
    raw = synthesize_units(book, engine, units, label)
    clips, takes = [], []
    for i, (u, a) in enumerate(zip(units, raw)):
        a = master.trim(a)
        soft_all = all(master.SOFT.search(p["direction"] + " " + p["cue"]) for p in u["pieces"])
        a = master.level(a, u["direction"] if (len(u["pieces"]) == 1 or soft_all) else "", u["cue"] if len(u["pieces"]) == 1 else "")
        pre = None
        if breaths and i and u["kind"] == "speech" and units[i - 1]["pause"] >= 0.5:
            words = len(u["text"].split())
            seed = int(hashlib.sha1(u["text"].encode()).hexdigest()[:8], 16)
            if words >= 30 or (words >= 6 and seed % 100 < 60):     # not before every line: people don't
                pre = master.breath(seed, -44.0 if master.SOFT.search(u["direction"]) else -41.0)
                # taking a breath takes time: the pause before grows to fit it, as it does for a person
                prev = clips[-1]
                clips[-1] = (prev[0], max(prev[1], len(pre) / master.SR + 0.32), prev[2])
        clips.append((a, u["pause"], pre))
        takes.append(a)
    audio, spans = master.assemble(clips, tone_db=room_tone_db)
    stem = f"ch{n:03d}" + ("_preview" if preview else "")
    book.audio_dir.mkdir(parents=True, exist_ok=True)
    pre = book.audio_dir / f".{stem}.pre.wav"
    master.write_wav(pre, audio)
    final = book.audio_dir / f"{stem}.wav"
    master.loudnorm(pre, final)
    pre.unlink(missing_ok=True)
    master.to_mp3(final, book.audio_dir / f"{stem}.mp3")
    timings = []
    for u, a, (s, e) in zip(units, takes, spans):
        words = [(p["seg"], w) for p in u.get("pieces", []) for w in p["text"].split()] if u["segs"] else []
        times, _ = align.word_starts([w for _, w in words], s, e, a, master.SR)
        groups: list[tuple[int, list[float]]] = []         # consecutive words of the same line
        for (seg, _), t in zip(words, times):
            if groups and groups[-1][0] == seg:
                groups[-1][1].append(t)
            else:
                groups.append((seg, [t]))
        if not groups:
            timings.append({"segs": u["segs"], "para": u["para"], "speaker": u["speaker"], "kind": u["kind"],
                            "start": round(s, 3), "end": round(e, 3)})
            continue
        for j, (seg, ts) in enumerate(groups):
            spk = next(p["speaker"] for p in u["pieces"] if p["seg"] == seg)
            end = groups[j + 1][1][0] if j + 1 < len(groups) else e
            timings.append({"segs": [seg], "para": u["para"], "speaker": spk, "kind": u["kind"],
                            "start": round(s if j == 0 else ts[0], 3), "end": round(end, 3),
                            "w": [round(t, 2) for t in ts]})
    info = {"chapter": n, "engine": engine.name, "settings": engine.settings_key(), "mode": units[-1]["mode"], "units": timings,
            "duration": round(sf.info(str(final)).duration, 2)}
    write_json(book.audio_dir / f"{stem}.timings.json", info)
    return info
