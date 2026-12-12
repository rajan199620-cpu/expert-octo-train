"""Build the read-along player: one self-contained HTML page next to the chapter MP3s.

Open player/index.html in any browser (works offline from disk, or put the book folder on any web
host and open it on your phone). Text highlights as it is read, tap a sentence to jump there.
"""
from __future__ import annotations

import json
import shutil
from pathlib import Path
from importlib import resources

from .project import Book, read_json


def build_player(book: Book, site: Path | None = None) -> tuple[str, int]:
    """Write player/index.html (plays ../audio/*.mp3), or with site, a self-contained folder
    (index.html, audio/, cover.jpg) ready to host anywhere, e.g. as a claude.ai artifact."""
    out_dir = Path(site) if site else book.player_dir
    chapters = []
    for n in book.chapter_numbers():
        t = read_json(book.audio_dir / f"ch{n:03d}.timings.json")
        if not t or not (book.audio_dir / f"ch{n:03d}.mp3").exists():
            continue
        ch = book.chapter(n)
        script = book.script(n)
        chapters.append({
            "n": n, "title": ch.get("title", ""), "duration": t["duration"],
            "audio": f"{'audio' if site else '../audio'}/ch{n:03d}.mp3",
            "paragraphs": ch["paragraphs"],
            "segments": [{"para": s["para"], "text": s["text"], "speaker": s["speaker"]} for s in script["segments"]],
            "units": [dict({"start": u["start"], "end": u.get("end"), "segs": u["segs"], "speaker": u["speaker"],
                            "kind": u.get("kind", "speech")}, **({"w": u["w"]} if u.get("w") else {})) for u in t["units"]],
        })
    if not chapters:
        raise SystemExit("No rendered chapters yet. Run `narrate render` first.")
    meta = book.meta
    data = {"slug": book.slug, "title": meta.get("title", ""), "author": meta.get("author", ""), "chapters": chapters}
    out_dir.mkdir(parents=True, exist_ok=True)
    if site:
        (out_dir / "audio").mkdir(exist_ok=True)
        for c in chapters:
            src, dst = book.audio_dir / f"ch{c['n']:03d}.mp3", out_dir / c["audio"]
            if not dst.exists() or dst.stat().st_mtime < src.stat().st_mtime:
                shutil.copy2(src, dst)
    if meta.get("cover") and (book.root / meta["cover"]).exists():
        shutil.copy(book.root / meta["cover"], out_dir / "cover.jpg")
        data["cover"] = "cover.jpg"
    tpl = resources.files("narrator").joinpath("player_template.html").read_text(encoding="utf-8")
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")
    html = tpl.replace("__TITLE__", (meta.get("title") or "Audiobook").replace("<", "&lt;")).replace("__DATA__", payload)
    out = out_dir / "index.html"
    out.write_text(html, encoding="utf-8")
    return str(out), len(chapters)


def where(book: Book, n: int, at: float, before: int = 3) -> dict:
    """What was being read at a moment of a chapter: the line, who says it, the words up to that
    moment, and the lines before it. Lets Claude answer "what did he mean at 14:20 in chapter 3?"."""
    t = read_json(book.audio_dir / f"ch{n:03d}.timings.json")
    if not t:
        raise SystemExit(f"Chapter {n} hasn't been rendered yet.")
    segs = book.script(n)["segments"]
    units = [u for u in t["units"] if u["segs"]]
    cur = None
    for u in units:
        if u["start"] <= at + 0.05:
            cur = u
    if cur is None:
        cur = units[0]
    i = cur["segs"][-1]
    said = segs[i]["text"]
    upto = said
    times = [x for u in units if u["segs"] == [i] for x in u.get("w", [])]
    ws = said.split()
    if times and len(times) == len(ws):
        upto = " ".join(ws[: max(1, sum(1 for x in times if x <= at + 0.03))])
    return {"chapter": n, "title": book.chapter(n).get("title", ""), "at": at, "speaker": segs[i]["speaker"],
            "line": said, "heard_so_far": upto, "before": [f'{segs[j]["speaker"]}: {segs[j]["text"]}' for j in range(max(0, i - before), i)]}
