"""narrate: turn a book into a directed, human-sounding audiobook.

Quick start:
    narrate make mybook.epub --engine elevenlabs --director claude
Step by step:
    narrate ingest mybook.epub            # clean text, find chapters
    narrate direct my-book                 # Claude reads it and writes the performance script
    narrate cast my-book --engine gemini   # pick voices for narrator and characters
    narrate audition my-book --engine gemini --role narrator   # hear candidate voices
    narrate render my-book --engine gemini --preview 12        # quick listen before spending
    narrate render my-book --engine gemini                     # the whole thing
    narrate build my-book                  # read-along player + .m4b audiobook
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

from .project import Book, parse_chapter_range, read_json, write_json

BOOKS_DIR = Path(os.environ.get("NARRATOR_BOOKS", "books"))


def _book(ref: str) -> Book:
    return Book.open(ref, BOOKS_DIR)


def cmd_ingest(a):
    from .ingest import ingest
    book = ingest(Path(a.file), BOOKS_DIR, a.title, a.author)
    m = book.meta
    words = sum(c["words"] for c in m["chapters"])
    print(f"Ingested '{m['title']}'{' by ' + m['author'] if m['author'] else ''}: "
          f"{len(m['chapters'])} chapters, {words:,} words (~{words / 155 / 60:.1f} h of audio)")
    print(f"Workspace: {book.root}")
    for c in m["chapters"][:12]:
        print(f"  {c['n']:>3}. {c['title'][:60]:<60} {c['words']:>6} words")
    if len(m["chapters"]) > 12:
        print(f"  ... {len(m['chapters']) - 12} more")
    return book


def cmd_info(a):
    book = _book(a.book)
    m, bible = book.meta, book.bible()
    print(f"{m['title']} — {m.get('author', '')}\n{book.root}\n")
    print(f"Tone: {bible.get('tone') or '(not set: run `narrate direct --director claude`)'}")
    nv = bible["narrator"]
    print(f"Narrator: {nv.get('gender')}, {nv.get('age')}, {nv.get('accent') or 'any accent'}; voices {nv.get('voices', {})}")
    chars = bible.get("characters", {})
    if chars:
        print("Cast:")
        for n, c in sorted(chars.items(), key=lambda x: -x[1].get("lines", 0)):
            print(f"  {n:<22} {c.get('gender', '?'):<8} {c.get('age', ''):<12} lines={c.get('lines', 0):<4} {c.get('voices', {})}")
    print("\nChapters:")
    for c in m["chapters"]:
        n = c["n"]
        s = "scripted" if book.script_path(n).exists() else "-"
        r = "rendered" if (book.audio_dir / f"ch{n:03d}.mp3").exists() else "-"
        print(f"  {n:>3}. {c['title'][:50]:<50} {c['words']:>6}w  {s:<9} {r}")


def cmd_brief(a):
    """For Claude Code (manual director): print the chapter brief + direction guide."""
    from .director import CHAPTER_OUTPUT_SCHEMA, DIRECTION_GUIDE, chapter_brief, windows
    book = _book(a.book)
    ch = book.chapter(a.chapter)
    wins = windows(ch["paragraphs"], a.window)
    if a.part is None:
        print(f"Chapter {a.chapter} has {len(ch['paragraphs'])} paragraphs in {len(wins)} part(s): "
              + ", ".join(f"part {i}: P{s}-P{e - 1}" for i, (s, e) in enumerate(wins)))
        print("Print each with --part N. Write segments for all parts into one script file.\n")
        s, e = wins[0]
    else:
        s, e = wins[a.part]
    print(DIRECTION_GUIDE)
    print("OUTPUT: write JSON to", book.script_path(a.chapter), "shaped as:")
    print('{"chapter": N, "title": "...", "director": "claude-code", "segments": [ {para, speaker, text, direction, cue, pause_after}, ... ]}')
    print("and add new characters / pronunciations to", book.bible_path, "(characters: {name: {gender, age, accent, aliases, persona}}).\n")
    print(chapter_brief(book, a.chapter, s, e))


def cmd_check(a):
    from .director import register_speakers
    from .script import clean_segment, repair
    book = _book(a.book)
    bad = 0
    for n in parse_chapter_range(a.chapters, book.chapter_numbers()):
        sc = book.script(n)
        if not sc:
            continue
        segs = [clean_segment(s) for s in sc["segments"]]
        fixed, rep = repair(book.chapter(n), segs, book.bible())
        status = "OK" if rep["ok"] else f"FIXED {len(rep.get('repaired_paras', []))} paragraph(s)"
        if not rep["ok"]:
            bad += 1
            print(f"Chapter {n}: coverage {rep['coverage']:.1%}; re-segmented paragraphs {rep.get('repaired_paras')}"
                  + ("" if rep["order_ok"] else "; segments were out of order"))
        sc["segments"] = fixed
        write_json(book.script_path(n), sc)
        bible = book.bible()
        known = set(bible.get("characters", {}))
        new = {s["speaker"] for s in fixed if s["speaker"] != "narrator"} - known
        if new:
            register_speakers(bible, [s for s in fixed if s["speaker"] in new])
            print(f"Chapter {n}: added {sorted(new)} to the cast (edit bible.json to describe them)")
        from .director import recount_lines
        book.save_bible(recount_lines(book, bible))
        print(f"Chapter {n}: {len(fixed)} segments, {status}")
    return bad


def cmd_table(a):
    """Compact view of a chapter script, for Claude Code (or you) to review and annotate."""
    book = _book(a.book)
    sc = book.script(a.chapter)
    if not sc:
        raise SystemExit(f"No script for chapter {a.chapter}. Run `narrate direct {a.book} -c {a.chapter} -d heuristic` for a draft.")
    print(f"# Chapter {a.chapter}: {sc['title']}  (director: {sc.get('director')})")
    print("# i | para | speaker | cue | pause | direction | text")
    for i, s in enumerate(sc["segments"]):
        print(f"{i} | P{s['para']} | {s['speaker']} | {s['cue']} | {s['pause_after'] or ''} | {s['direction']} | {s['text']}")


def cmd_apply(a):
    """Apply annotations to a chapter script without touching the author's text.

    The edits file is a JSON list: [{"i": 3, "speaker": "Mara", "direction": "...", "cue": "...", "pause_after": 1.2}, ...]
    Optional "split": ["first part", "second part"] replaces segment i's text with exact sub-pieces
    (each later item may carry its own "speaker"/"direction" via "split_meta": [{...}, {...}]).
    """
    from .script import clean_segment, fidelity_check
    book = _book(a.book)
    sc = book.script(a.chapter)
    edits = json.loads(Path(a.edits).read_text(encoding="utf-8"))
    segs = sc["segments"]
    out = []
    by_i = {e["i"]: e for e in edits}
    for i, s in enumerate(segs):
        e = by_i.get(i)
        if not e:
            out.append(s); continue
        s = dict(s)
        for k in ("speaker", "direction", "cue", "pause_after"):
            if k in e:
                s[k] = e[k]
        if e.get("split"):
            metas = e.get("split_meta") or [{}] * len(e["split"])
            for txt, meta in zip(e["split"], metas):
                out.append(clean_segment(dict(s, text=txt, **meta)))
        else:
            out.append(clean_segment(s))
    rep = fidelity_check(book.chapter(a.chapter), out)
    if not rep["ok"]:
        raise SystemExit(f"Refused: the edits would change the author's words in paragraphs "
                         f"{rep['bad_paras'] + rep['missing_paras']}. Splits must reproduce the text exactly.")
    sc["segments"] = out
    sc["director"] = "claude-code"
    write_json(book.script_path(a.chapter), sc)
    from .director import recount_lines, register_speakers
    bible = register_speakers(book.bible(), out)
    book.save_bible(recount_lines(book, bible))
    print(f"Chapter {a.chapter}: applied {len(edits)} edit(s); text verified exact; {len(out)} segments.")


def cmd_direct(a):
    from .director import DEFAULT_MODEL, direct_book
    book = _book(a.book)
    chapters = parse_chapter_range(a.chapters, book.chapter_numbers())
    director = a.director or ("claude" if _have_claude() else "heuristic")
    if director == "heuristic":
        print("Using the rule-based director (offline). For a far more human performance use --director claude "
              "(Anthropic API) or let Claude Code direct (see .claude/skills/audiobook).", file=sys.stderr)
    direct_book(book, chapters, director, a.model or DEFAULT_MODEL, a.force, a.effort)


def _have_claude() -> bool:
    if os.environ.get("ANTHROPIC_API_KEY") or os.environ.get("ANTHROPIC_AUTH_TOKEN") or os.environ.get("ANTHROPIC_PROFILE"):
        return True
    return (Path.home() / ".config" / "anthropic").exists()


def cmd_voices(a):
    from .engines import get_engine
    eng = get_engine(a.engine)
    for v in eng.voices():
        print(f"{v['id']:<26} {v['name'][:20]:<20} {v.get('gender', ''):<8} {v.get('age', ''):<12} {v.get('accent', ''):<12} "
              f"{' '.join(v.get('tags', []))[:50]}")


def cmd_cast(a):
    from .casting import cast
    from .engines import get_engine
    book = _book(a.book)
    eng = get_engine(a.engine)
    from .director import recount_lines
    bad = [x for x in (a.set or []) if "=" not in x]
    if bad:
        raise SystemExit(f'Use --set "Name=Voice" (got {bad[0]!r})')
    overrides = dict(x.split("=", 1) for x in (a.set or []))
    bible = cast(recount_lines(book, book.bible()), eng, overrides, recast=a.recast, style=a.style)
    book.save_bible(bible)
    names = {v["id"]: v["name"] for v in eng.voices()}
    nv = bible["narrator"]["voices"][eng.name]
    print(f"{'narrator':<24} -> {names.get(nv, nv)}")
    for n, c in sorted(bible.get("characters", {}).items(), key=lambda x: -x[1].get("lines", 0)):
        v = c["voices"].get(eng.name)
        print(f"{n:<24} -> {names.get(v, v):<20} ({c.get('gender', '?')}, {c.get('age', '')}, {c.get('lines', 0)} lines)")
    print('\nChange any with: narrate cast BOOK --engine E --set "Name=Voice"')


def cmd_audition(a):
    """Render the same passage in several voices so you can choose by ear."""
    from . import master
    from .casting import voice_for
    from .engines import get_engine
    from .render import synthesize_units
    from .textclean import spoken_text
    book = _book(a.book)
    eng = get_engine(a.engine)
    bible = book.bible()
    role = a.role
    n = book.chapter_numbers()[0]
    sc = book.script(n)
    if sc:
        lines = [s for s in sc["segments"] if (s["speaker"] == role)][:3]
    else:
        lines = []
    if not lines:
        text = " ".join(book.chapter(n)["paragraphs"][:2])[:600]
        lines = [{"text": text, "direction": "", "cue": ""}]
    if a.voices:
        cands = a.voices.split(",")
    else:
        from .casting import score
        r = bible["narrator"] if role == "narrator" else bible["characters"].get(role, {})
        cands = [v["id"] for v in sorted(eng.voices(), key=lambda v: -score(v, r, role == "narrator"))[:4]]
    _, persona = voice_for(bible, role, eng.name) if bible["narrator"].get("voices") else ("", "")
    out_dir = book.root / "auditions"
    out_dir.mkdir(exist_ok=True)
    clips = []
    names = {v["id"]: v["name"] for v in eng.voices()}
    for vid in cands:
        units = [dict(kind="speech", segs=[], para=0, speaker=role, text=l["text"], spoken=spoken_text(l["text"], book.lexicon()),
                      direction=l["direction"], cue=l["cue"], voice=vid, persona=persona, tone=bible.get("tone", ""),
                      pause=0.6) for l in lines]
        raw = synthesize_units(book, eng, units, f"audition {names.get(vid, vid)}")
        audio, _ = master.assemble([(master.level(master.trim(x), u["direction"], u["cue"]), u["pause"])
                                    for x, u in zip(raw, units)], lead_in=0.3, tail=0.5)
        p = out_dir / f"{role}_{eng.name}_{names.get(vid, vid)}.wav"
        master.write_wav(p, audio)
        master.to_mp3(p, p.with_suffix(".mp3"))
        p.unlink()
        clips.append(p.with_suffix(".mp3"))
    print("Listen and pick one:")
    for c in clips:
        print(f"  {c}")
    print(f'Then: narrate cast {book.slug} --engine {eng.name} --set "{role}=VOICE"')


def cmd_render(a):
    from .engines import get_engine
    from .render import render_chapter
    book = _book(a.book)
    eng = get_engine(a.engine)
    if eng.quality == "offline":
        print("Note: kokoro is free and offline but cannot act out directions; cloud engines (elevenlabs, gemini) can.",
              file=sys.stderr)
    bible = book.bible()
    if eng.name not in bible["narrator"].get("voices", {}) or any(
            eng.name not in c.get("voices", {}) for c in bible.get("characters", {}).values()):
        from .casting import cast
        book.save_bible(cast(bible, eng))
        print(f"Cast voices for {eng.name} automatically (see `narrate info`).", file=sys.stderr)
    chapters = parse_chapter_range(a.chapters, book.chapter_numbers())
    if a.preview:
        chapters = chapters[:1]
    for n in chapters:
        if not book.script_path(n).exists():
            print(f"Chapter {n}: no script, skipping (run `narrate direct`).", file=sys.stderr)
            continue
        info = render_chapter(book, n, eng, preview=a.preview, credits=not a.no_credits,
                              room_tone_db=a.room_tone, mode=a.cast, breaths=getattr(a, "breaths", False))
        stem = f"ch{n:03d}" + ("_preview" if a.preview else "")
        print(f"Chapter {n}: {info['duration'] / 60:.1f} min -> {book.audio_dir / (stem + '.mp3')}")


def cmd_build(a):
    from . import master
    from .player import build_player
    book = _book(a.book)
    path, k = build_player(book)
    print(f"Read-along player ({k} chapters): {path}")
    if a.site:
        spath, _ = build_player(book, Path(a.site))
        print(f"Hostable copy with audio (e.g. for a claude.ai artifact): {spath}")
    if a.no_m4b:
        return
    wavs = [(c["title"] or f"Chapter {c['n']}", book.audio_dir / f"ch{c['n']:03d}.wav") for c in book.meta["chapters"]
            if (book.audio_dir / f"ch{c['n']:03d}.wav").exists()]
    if wavs:
        out = book.root / f"{book.slug}.m4b"
        cover = book.root / book.meta["cover"] if book.meta.get("cover") else None
        master.build_m4b(wavs, out, book.meta.get("title", ""), book.meta.get("author", ""), cover)
        print(f"Audiobook file ({len(wavs)} chapters, with chapter marks): {out}")


def cmd_where(a):
    from .player import where
    parts = [float(x) for x in a.at.split(":")]
    secs = sum(x * 60 ** k for k, x in enumerate(reversed(parts)))
    r = where(_book(a.book), a.chapter, secs)
    print(f"{r['title'] or 'Chapter ' + str(r['chapter'])} at {a.at}")
    for line in r["before"]:
        print("  " + line)
    print(f"> {r['speaker']}: {r['line']}")
    if r["heard_so_far"] != r["line"]:
        print(f"  (heard so far: ...{r['heard_so_far'][-120:]})")


def cmd_qc(a):
    """Audio quality check against audiobook (ACX) specs."""
    from . import master
    book = _book(a.book)
    ok = True
    for n in book.chapter_numbers():
        p = book.audio_dir / f"ch{n:03d}.wav"
        if not p.exists():
            continue
        m = master.measure(p)
        issues = []
        if m["rms_db"] > -18 or m["rms_db"] < -23:
            issues.append(f"RMS {m['rms_db']} dB (spec -23..-18)")
        if m["true_peak_db"] is not None and m["true_peak_db"] > -3:
            issues.append(f"peak {m['true_peak_db']} dB (spec <= -3)")
        if m["noise_floor_db"] > -60:
            issues.append(f"noise floor {m['noise_floor_db']} dB (spec <= -60)")
        ok &= not issues
        print(f"Chapter {n}: {m['seconds'] / 60:.1f} min, {m['lufs']} LUFS, RMS {m['rms_db']} dB, peak {m['true_peak_db']} dB, "
              f"floor {m['noise_floor_db']} dB  {'PASS' if not issues else 'CHECK: ' + '; '.join(issues)}")
    return 0 if ok else 1


def cmd_estimate(a):
    from .engines import ENGINES
    book = _book(a.book)
    chars = sum(len(p) for n in book.chapter_numbers() for p in book.chapter(n)["paragraphs"])
    words = sum(c["words"] for c in book.meta["chapters"])
    print(f"{words:,} words, {chars:,} characters, about {words / 155 / 60:.1f} hours of audio.")
    print("Voice engines bill per character (ElevenLabs, OpenAI) or per audio token (Gemini); check current prices.")
    print("Re-renders are free for unchanged lines (everything is cached).")
    print("Director (Claude): roughly 3x the book's words in output tokens, about 1x in input.")


def cmd_lexicon(a):
    book = _book(a.book)
    lex = read_json(book.lexicon_path, {}) or {}
    for item in a.add or []:
        w, say = item.split("=", 1)
        lex[w.strip()] = say.strip()
    for w in a.remove or []:
        lex.pop(w, None)
    write_json(book.lexicon_path, lex)
    merged = book.lexicon()
    for w, s in sorted(merged.items()):
        print(f"  {w} -> {s}")
    print("Changed words re-render automatically on the next `narrate render`; nothing else does.")


def cmd_make(a):
    book = cmd_ingest(a)
    a.book = str(book.root)
    a.chapters = a.chapters or "all"
    a.model = a.model
    a.force = False
    cmd_direct(a)
    a.recast = False
    a.set = []
    cmd_cast(a)
    a.preview = None
    cmd_render(a)
    a.no_m4b = False
    cmd_build(a)


def main(argv=None):
    p = argparse.ArgumentParser(prog="narrate", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    def add_engine(sp, required=True):
        sp.add_argument("--engine", "-e", required=required, choices=["elevenlabs", "gemini", "openai", "kokoro"],
                        default=None if required else "kokoro")

    s = sub.add_parser("ingest", help="read a book file into chapters"); s.add_argument("file")
    s.add_argument("--title"); s.add_argument("--author"); s.set_defaults(fn=cmd_ingest)
    s = sub.add_parser("info", help="show a book's chapters, cast and progress"); s.add_argument("book"); s.set_defaults(fn=cmd_info)
    s = sub.add_parser("direct", help="write the performance script (who speaks, how)")
    s.add_argument("book"); s.add_argument("--chapters", "-c")
    s.add_argument("--director", "-d", choices=["claude", "heuristic", "manual"])
    s.add_argument("--model"); s.add_argument("--effort", default="high", choices=["low", "medium", "high", "xhigh", "max"])
    s.add_argument("--force", action="store_true"); s.set_defaults(fn=cmd_direct)
    s = sub.add_parser("brief", help="print a chapter brief for Claude Code to direct by hand")
    s.add_argument("book"); s.add_argument("--chapter", type=int, required=True); s.add_argument("--part", type=int)
    s.add_argument("--window", type=int, default=2500); s.set_defaults(fn=cmd_brief)
    s = sub.add_parser("table", help="show a chapter script compactly (for review/annotation)")
    s.add_argument("book"); s.add_argument("--chapter", type=int, required=True); s.set_defaults(fn=cmd_table)
    s = sub.add_parser("apply", help="apply speaker/direction edits to a chapter script (text stays exact)")
    s.add_argument("book"); s.add_argument("--chapter", type=int, required=True); s.add_argument("edits")
    s.set_defaults(fn=cmd_apply)
    s = sub.add_parser("check", help="verify scripts keep the author's words exactly; repair if not")
    s.add_argument("book"); s.add_argument("--chapters", "-c"); s.set_defaults(fn=cmd_check)
    s = sub.add_parser("voices", help="list an engine's voices"); add_engine(s); s.set_defaults(fn=cmd_voices)
    s = sub.add_parser("cast", help="assign voices to narrator and characters")
    s.add_argument("book"); add_engine(s); s.add_argument("--set", action="append", metavar="NAME=VOICE")
    s.add_argument("--recast", action="store_true")
    s.add_argument("--style", choices=["narrator", "cast"],
                   help="narrator: one narrator performs every voice (default where the engine can blend voices); "
                        "cast: a separate voice per character")
    s.set_defaults(fn=cmd_cast)
    s = sub.add_parser("audition", help="hear candidate voices for a role")
    s.add_argument("book"); add_engine(s); s.add_argument("--role", default="narrator"); s.add_argument("--voices")
    s.set_defaults(fn=cmd_audition)
    s = sub.add_parser("render", help="synthesize and master chapters")
    s.add_argument("book"); add_engine(s); s.add_argument("--chapters", "-c")
    s.add_argument("--preview", type=int, metavar="LINES", help="only the first N lines of the first chosen chapter")
    s.add_argument("--no-credits", action="store_true", help="skip the opening title/author announcement")
    s.add_argument("--room-tone", type=float, default=-66.0, help="room tone level in dBFS (-120 = off)")
    s.add_argument("--breaths", action="store_true", help="add a soft breath before some paragraphs, as a narrator would")
    s.add_argument("--cast", choices=["solo", "full"], help="solo: one narrator voices everyone, a paragraph per take "
                   "(default for cloud engines, most natural); full: a separate voice per character")
    s.set_defaults(fn=cmd_render)
    s = sub.add_parser("build", help="read-along player + .m4b audiobook")
    s.add_argument("book"); s.add_argument("--no-m4b", action="store_true")
    s.add_argument("--site", metavar="DIR", help="also write a self-contained copy (page + audio) to host")
    s.set_defaults(fn=cmd_build)
    s = sub.add_parser("where", help="what was being read at a moment, e.g. `where my-book --chapter 3 --at 14:20`")
    s.add_argument("book"); s.add_argument("--chapter", "-c", type=int, required=True); s.add_argument("--at", required=True)
    s.set_defaults(fn=cmd_where)
    s = sub.add_parser("qc", help="check audio against audiobook loudness/noise specs"); s.add_argument("book"); s.set_defaults(fn=cmd_qc)
    s = sub.add_parser("estimate", help="size of the job"); s.add_argument("book"); s.set_defaults(fn=cmd_estimate)
    s = sub.add_parser("lexicon", help="fix how words are pronounced")
    s.add_argument("book"); s.add_argument("--add", action="append", metavar="WORD=SAY"); s.add_argument("--remove", action="append")
    s.set_defaults(fn=cmd_lexicon)
    s = sub.add_parser("make", help="everything: ingest, direct, cast, render, build")
    s.add_argument("file"); add_engine(s); s.add_argument("--title"); s.add_argument("--author")
    s.add_argument("--director", "-d", choices=["claude", "heuristic"]); s.add_argument("--model")
    s.add_argument("--effort", default="high"); s.add_argument("--chapters", "-c")
    s.add_argument("--no-credits", action="store_true"); s.add_argument("--room-tone", type=float, default=-66.0)
    s.add_argument("--cast", choices=["solo", "full"]); s.add_argument("--breaths", action="store_true")
    s.set_defaults(fn=cmd_make)

    a = p.parse_args(argv)
    try:
        import signal
        signal.signal(signal.SIGPIPE, signal.SIG_DFL)   # quiet exit when piped into `head`
    except (AttributeError, ValueError):
        pass
    try:
        rc = a.fn(a)
    except KeyboardInterrupt:
        print("\nStopped. Everything finished so far is cached; re-run the same command to continue.", file=sys.stderr)
        rc = 130
    sys.exit(rc if isinstance(rc, int) else 0)


if __name__ == "__main__":
    main()
