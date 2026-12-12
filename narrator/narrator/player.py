"""Build the read-along player: one self-contained HTML page next to the chapter MP3s.

Open player/index.html in any browser (works offline from disk, or put the book folder on any web
host and open it on your phone). Text highlights as it is read, tap a sentence to jump there.
"""
from __future__ import annotations

import json
import shutil
from importlib import resources

from .project import Book, read_json


def build_player(book: Book) -> tuple[str, int]:
    chapters = []
    for n in book.chapter_numbers():
        t = read_json(book.audio_dir / f"ch{n:03d}.timings.json")
        if not t or not (book.audio_dir / f"ch{n:03d}.mp3").exists():
            continue
        ch = book.chapter(n)
        script = book.script(n)
        chapters.append({
            "n": n, "title": ch.get("title", ""), "duration": t["duration"],
            "audio": f"../audio/ch{n:03d}.mp3",
            "paragraphs": ch["paragraphs"],
            "segments": [{"para": s["para"], "text": s["text"], "speaker": s["speaker"]} for s in script["segments"]],
            "units": [{"start": u["start"], "segs": u["segs"], "speaker": u["speaker"], "kind": u.get("kind", "speech")} for u in t["units"]],
        })
    if not chapters:
        raise SystemExit("No rendered chapters yet. Run `narrate render` first.")
    meta = book.meta
    data = {"slug": book.slug, "title": meta.get("title", ""), "author": meta.get("author", ""), "chapters": chapters}
    book.player_dir.mkdir(parents=True, exist_ok=True)
    if meta.get("cover") and (book.root / meta["cover"]).exists():
        shutil.copy(book.root / meta["cover"], book.player_dir / "cover.jpg")
        data["cover"] = "cover.jpg"
    tpl = resources.files("narrator").joinpath("player_template.html").read_text(encoding="utf-8")
    payload = json.dumps(data, ensure_ascii=False).replace("</", "<\\/")
    html = tpl.replace("__TITLE__", (meta.get("title") or "Audiobook").replace("<", "&lt;")).replace("__DATA__", payload)
    out = book.player_dir / "index.html"
    out.write_text(html, encoding="utf-8")
    return str(out), len(chapters)
