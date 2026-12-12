"""Stress tests: every input format, nasty text, and the guarantees that matter for a human-sounding book.

Run: pytest -q tests/   (no API keys or voice models needed: a fake engine stands in for synthesis)
"""
from __future__ import annotations

import json
import shutil
import subprocess
import zipfile
from pathlib import Path

import numpy as np
import pytest

from narrator.engines.base import SAMPLE_RATE, Engine, Line
from narrator.ingest import ingest
from narrator.project import SCENE_BREAK, Book, write_json
from narrator.script import HeuristicDirector, fidelity_check, repair, split_quotes
from narrator.textclean import norm_for_compare

SAMPLE = Path(__file__).parent.parent / "samples" / "the-lighthouse-keepers-daughter.txt"


class FakeEngine(Engine):
    """Deterministic tone instead of speech: length proportional to text, with padding like real TTS."""
    name = "fake"
    max_chars = 400
    concurrency = 2
    calls: list = []

    def voices(self):
        return [{"id": f"{g}{i}", "name": f"{g}{i}", "gender": g, "age": "adult", "accent": "", "tags": []}
                for g in ("female", "male") for i in range(4)]

    def synthesize(self, line: Line):
        FakeEngine.calls.append(line)
        n = int(SAMPLE_RATE * (0.2 + 0.05 * len(line.text)))
        t = np.arange(n) / SAMPLE_RATE
        tone = 0.3 * np.sin(2 * np.pi * 180 * t) * (0.6 + 0.4 * np.sin(2 * np.pi * 3 * t))
        pad = np.zeros(int(SAMPLE_RATE * 0.3))
        return np.concatenate([pad, tone, pad]).astype(np.float32)


def all_words_kept(book: Book) -> None:
    for n in book.chapter_numbers():
        ch, sc = book.chapter(n), book.script(n)
        rep = fidelity_check(ch, sc["segments"])
        assert rep["ok"], (n, rep)


# ---------------------------------------------------------------- formats

def test_txt_gutenberg_chapters(tmp_path):
    raw = ("The Project Gutenberg eBook of Test\nTitle: Gutenberg Test\nAuthor: A. Writer\n\n"
           "*** START OF THE PROJECT GUTENBERG EBOOK TEST ***\n\nCHAPTER I\n\nIt was a dark night.[1]\n\n"
           "“Who goes there?” cried the guard.\n\n12\n\nCHAPTER II\n\nMorning came.\n\n"
           "*** END OF THE PROJECT GUTENBERG EBOOK TEST ***\nLicense blah blah")
    f = tmp_path / "g.txt"; f.write_text(raw)
    book = ingest(f, tmp_path / "books")
    assert book.meta["title"] == "Gutenberg Test" and book.meta["author"] == "A. Writer"
    assert [c["title"] for c in book.meta["chapters"]] == ["CHAPTER I", "CHAPTER II"] or \
        [c["title"] for c in book.meta["chapters"]] == ["Chapter I", "Chapter Ii"]
    text = " ".join(book.chapter(1)["paragraphs"])
    assert "[1]" not in text, "footnote markers must not be read aloud"
    assert "12" not in book.chapter(1)["paragraphs"], "page numbers must not be read aloud"
    assert "License" not in " ".join(book.chapter(2)["paragraphs"])


def test_epub(tmp_path):
    from ebooklib import epub
    b = epub.EpubBook()
    b.set_identifier("x"); b.set_title("Epub Test"); b.add_author("E. Author"); b.set_language("en")
    c0 = epub.EpubHtml(title="Copyright", file_name="c0.xhtml", content="<p>Copyright 2026.</p>")
    c1 = epub.EpubHtml(title="One", file_name="c1.xhtml",
                       content="<h1>One</h1><p>“Hello,” she said.<sup><a epub:type='noteref' href='#n'>1</a></sup></p>"
                               "<hr/><p>After the break the rain began, and it went on falling softly for a long time over the town.</p>"
                               + "<p>More text here to make this chapter long enough to count as one.</p>" * 6)
    c2 = epub.EpubHtml(title="Two", file_name="c2.xhtml",
                       content="<h2>Two</h2>" + "<p>The second chapter goes on for a while with plenty of words.</p>" * 6)
    for c in (c0, c1, c2):
        b.add_item(c)
    b.toc = (c0, c1, c2); b.spine = [c0, c1, c2]
    b.add_item(epub.EpubNcx()); b.add_item(epub.EpubNav())
    f = tmp_path / "t.epub"; epub.write_epub(str(f), b)
    book = ingest(f, tmp_path / "books")
    titles = [c["title"] for c in book.meta["chapters"]]
    assert titles == ["One", "Two"], titles          # copyright page skipped, nav skipped
    p = book.chapter(1)["paragraphs"]
    assert p[0] == "“Hello,” she said.", p[0]       # heading not duplicated, footnote ref removed
    assert SCENE_BREAK in p                           # <hr> is a scene break


def test_pdf_with_running_headers(tmp_path):
    pytest.importorskip("reportlab")
    from reportlab.lib.pagesizes import A6
    from reportlab.pdfgen import canvas
    f = tmp_path / "t.pdf"
    c = canvas.Canvas(str(f), pagesize=A6)
    body = ("The keeper climbed the stairs every night of his life, one hundred and twelve of them, counting each "
            "one under his breath as he went.").split()
    for page in range(1, 7):
        c.drawString(20, 400, "THE LIGHTHOUSE")                       # running header
        if page in (1, 4):
            c.drawString(20, 370, f"Chapter {1 if page == 1 else 2}")
        y = 340
        line = []
        for w in body * 2:
            line.append(w)
            if len(" ".join(line)) > 38:
                c.drawString(20, y, " ".join(line)); y -= 14; line = []
        c.drawString(20, y, " ".join(line) + ".")
        c.drawString(140, 20, str(page))                              # page number
        c.showPage()
    c.save()
    book = ingest(f, tmp_path / "books", title="PDF Test")
    assert len(book.meta["chapters"]) == 2
    text = " ".join(book.chapter(1)["paragraphs"])
    assert "THE LIGHTHOUSE" not in text, "running headers must be removed"
    assert "keeper climbed" in text


def test_docx(tmp_path):
    f = tmp_path / "t.docx"
    xml = ('<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>'
           + "".join(f"<w:p><w:r><w:t>{t}</w:t></w:r></w:p>" for t in
                     ["Chapter 1", "First chapter text that is here.", "Chapter 2", "Second chapter text."])
           + "</w:body></w:document>")
    with zipfile.ZipFile(f, "w") as z:
        z.writestr("word/document.xml", xml)
    book = ingest(f, tmp_path / "books", title="Docx")
    assert [c["title"] for c in book.meta["chapters"]] == ["Chapter 1", "Chapter 2"]


def test_no_headings_long_text_is_split_and_titles_not_announced(tmp_path):
    para = "The road ran on through the hills and the evening light stayed long on the grass. " * 6
    f = tmp_path / "long.txt"; f.write_text("\n\n".join([para] * 120))
    book = ingest(f, tmp_path / "books")
    assert len(book.meta["chapters"]) >= 2
    assert all(c["words"] < 7000 for c in book.meta["chapters"]), "parts must stay a listenable length"
    assert all(book.chapter(n).get("synthetic_title") for n in book.chapter_numbers())


def test_empty_and_scanned_inputs_fail_clearly(tmp_path):
    f = tmp_path / "empty.txt"; f.write_text("   \n\n  ")
    with pytest.raises(SystemExit, match="No readable text"):
        ingest(f, tmp_path / "books")
    f = tmp_path / "x.xyz"; f.write_text("hi")
    with pytest.raises(SystemExit, match="Unsupported"):
        ingest(f, tmp_path / "books")


# ---------------------------------------------------------------- direction

def test_quote_styles():
    assert split_quotes("“Go,” she said. “Now.”", "“", "”") == [("“Go,”", True), (" she said. ", False), ("“Now.”", True)]
    # British single quotes with apostrophes inside words
    s = split_quotes("‘I don’t know,’ said Tom. ‘It’s late.’", "‘", "’")
    assert [p for p, d in s if d] == ["‘I don’t know,’", "‘It’s late.’"], s
    assert split_quotes('"Hi," he said.', '"', '"')[0] == ('"Hi,"', True)
    # unclosed quote (multi-paragraph speech) runs to the end of the paragraph
    assert split_quotes("“And then we ran", "“", "”") == [("“And then we ran", True)]


def test_heuristic_director_speakers_and_exact_text(tmp_path):
    book = ingest(SAMPLE, tmp_path / "books")
    h = HeuristicDirector(book.bible())
    h.prelearn([book.chapter(n) for n in book.chapter_numbers()])
    segs = h.direct_chapter(book.chapter(1))
    assert fidelity_check(book.chapter(1), segs)["ok"]
    sp = {s["text"][:20]: s["speaker"] for s in segs}
    assert sp["“You’re going to wea"] == "Ellis"
    assert sp["“I haven’t decided i"] == "Mara"
    assert sp["“That’s never all he"] == "Mara"
    assert h.genders["Mara"] == "female" and h.genders["Ellis"] == "male"
    assert sp["said Ellis from the "] == "narrator"


def test_fidelity_repair_never_loses_words(tmp_path):
    book = ingest(SAMPLE, tmp_path / "books")
    ch = book.chapter(1)
    segs = HeuristicDirector(book.bible()).direct_chapter(ch)
    segs[1]["text"] = segs[1]["text"][:-10]                 # truncated
    segs[4]["text"] = "Something the author never wrote."  # hallucinated
    del segs[7]                                             # dropped
    segs.insert(3, dict(segs[3]))                           # duplicated
    fixed, rep = repair(ch, segs, book.bible())
    assert not rep["ok"] and rep["repaired_paras"]
    assert fidelity_check(ch, fixed)["ok"]


# ---------------------------------------------------------------- render + master

@pytest.fixture
def directed_book(tmp_path):
    from narrator.casting import cast
    from narrator.director import direct_book
    book = ingest(SAMPLE, tmp_path / "books")
    direct_book(book, book.chapter_numbers(), "heuristic")
    book.save_bible(cast(book.bible(), FakeEngine()))
    return book


@pytest.mark.parametrize("mode", ["solo", "full"])
def test_render_modes_and_timings(directed_book, mode):
    from narrator.render import build_units, render_chapter
    FakeEngine.calls = []
    units = build_units(directed_book, 1, FakeEngine(), mode=mode)
    speech = [u for u in units if u["kind"] == "speech"]
    # every segment is spoken exactly once, in order
    seen = [p["seg"] for u in speech for p in u["pieces"]]
    assert sorted(set(seen)) == list(range(len(directed_book.script(1)["segments"])))
    assert all(len(u["spoken"]) <= FakeEngine.max_chars for u in speech)
    if mode == "solo":
        assert all(u["speaker"] == "narrator" for u in speech)
        assert len({u["voice"] for u in speech}) == 1
    else:
        assert len({u["voice"] for u in speech}) >= 3
    # pauses vary (human rhythm) and stay in sensible bounds
    pauses = [u["pause"] for u in units[:-1]]
    assert len(set(pauses)) > 5 and max(pauses) <= 4.5
    info = render_chapter(directed_book, 1, FakeEngine(), mode=mode)
    starts = [u["start"] for u in info["units"]]
    assert starts == sorted(starts) and info["duration"] > starts[-1]
    # credits + chapter title announced in chapter 1
    assert units[0]["kind"] == "credit" and units[1]["kind"] == "title"
    assert "Chapter One" in units[1]["text"]


def test_cache_means_rerender_is_free_and_edits_are_local(directed_book):
    from narrator.render import render_chapter
    render_chapter(directed_book, 2, FakeEngine(), mode="full")
    FakeEngine.calls = []
    render_chapter(directed_book, 2, FakeEngine(), mode="full")
    assert FakeEngine.calls == [], "unchanged lines must come from cache"
    write_json(directed_book.lexicon_path, {"Carrow": "CARE-oh"})
    render_chapter(directed_book, 2, FakeEngine(), mode="full")
    assert 1 <= len(FakeEngine.calls) <= 2 and "CARE-oh" in FakeEngine.calls[0].text


def test_mastering_spec_and_dynamics():
    from narrator import master
    sr = SAMPLE_RATE
    t = np.arange(sr) / sr
    loud = (0.8 * np.sin(2 * np.pi * 200 * t)).astype(np.float32)
    quiet = (0.08 * np.sin(2 * np.pi * 200 * t)).astype(np.float32)
    a = master.level(loud, "normal"); b = master.level(quiet, "normal"); w = master.level(quiet, "whispering")
    ra, rb, rw = (master.db(float(np.sqrt(np.mean(x ** 2)))) for x in (a, b, w))
    assert abs(ra - rb) < 1.0, "different engines/voices must come out at the same level"
    assert rw < rb - 3, "a whisper must stay softer than normal speech"
    padded = np.concatenate([np.zeros(sr // 2), loud, np.zeros(sr // 2)]).astype(np.float32)
    tr = master.trim(padded)
    assert len(tr) < len(padded) - sr * 0.8
    assert abs(tr[0]) < 1e-3 and abs(tr[-1]) < 1e-3, "edges are faded: no clicks"
    tone = master.room_tone(sr * 5)
    assert -70 < master.db(float(np.sqrt(np.mean(tone ** 2)))) < -62


def test_player_and_m4b(directed_book, tmp_path):
    from narrator import master
    from narrator.player import build_player
    from narrator.render import render_chapter
    for n in directed_book.chapter_numbers():
        render_chapter(directed_book, n, FakeEngine(), mode="solo")
    path, k = build_player(directed_book)
    html = Path(path).read_text()
    assert k == 2 and "__DATA__" not in html and "ch002.mp3" in html
    # every spoken line carries one start time per word, in order, inside its take
    for n in directed_book.chapter_numbers():
        t = json.loads((directed_book.audio_dir / f"ch{n:03d}.timings.json").read_text())
        segs = directed_book.script(n)["segments"]
        for i, s in enumerate(segs):
            ws = [x for u in t["units"] if u["segs"] == [i] for x in u.get("w", [])]
            assert len(ws) == len(s["text"].split()) and ws == sorted(ws)
        bad = [u for u in t["units"] if u.get("w") and not (u["start"] - 0.01 <= u["w"][0] and u["w"][-1] <= u["end"])]
        assert not bad, [(u["start"], u["end"], u["w"][-3:], len(u["w"])) for u in bad[:2]]
    # a hostable copy carries its own audio; the moment lookup finds the line being read
    site, _ = build_player(directed_book, tmp_path / "site")
    assert (tmp_path / "site" / "audio" / "ch002.mp3").exists() and '"audio/ch002.mp3"' in Path(site).read_text()
    from narrator.player import where
    t = json.loads((directed_book.audio_dir / "ch001.timings.json").read_text())
    u = next(u for u in t["units"] if u.get("w") and len(u["w"]) > 3)
    r = where(directed_book, 1, u["w"][2] + 0.01)
    assert r["line"] == directed_book.script(1)["segments"][u["segs"][0]]["text"]
    assert len(r["heard_so_far"].split()) >= 3 and r["line"].startswith(r["heard_so_far"])
    wavs = [(f"Ch {n}", directed_book.audio_dir / f"ch{n:03d}.wav") for n in directed_book.chapter_numbers()]
    out = tmp_path / "b.m4b"
    master.build_m4b(wavs, out, "T", "A")
    probe = subprocess.run(["ffprobe", "-v", "error", "-show_chapters", "-of", "json", str(out)],
                           capture_output=True, text=True)
    assert len(json.loads(probe.stdout)["chapters"]) == 2


def test_spoken_title_and_lexicon():
    from narrator.render import spoken_title
    from narrator.textclean import apply_lexicon
    assert spoken_title("CHAPTER 3: The Long Night") == "Chapter Three. The Long Night."
    assert spoken_title("Chapter 21") == "Chapter Twenty-one."
    assert spoken_title("12") == "Chapter Twelve."
    assert apply_lexicon("Hermione's wand; Hermionean", {"Hermione": "her-MY-oh-nee"}) == "her-MY-oh-nee's wand; Hermionean"


def test_engine_prompts_carry_direction(directed_book):
    from narrator.engines.elevenlabs import ElevenLabsEngine, derive_tag
    from narrator.engines.gemini import GeminiEngine
    from narrator.render import build_units, unit_line
    units = build_units(directed_book, 1, FakeEngine(), mode="solo")
    multi = next(u for u in units if len({p["speaker"] for p in u["pieces"]}) > 1)
    prompt = GeminiEngine.prompt(unit_line(multi))
    assert "TRANSCRIPT:" in prompt and multi["spoken"] in prompt and "line by line" in prompt
    assert derive_tag("barely above a whisper; relief") == "whispers"
    assert derive_tag("dry, faintly sarcastic") == "deadpan"
    e = ElevenLabsEngine()
    txt = e.text_with_tags(unit_line(multi))
    assert norm_for_compare(txt.replace("[", "").replace("]", "")).endswith(norm_for_compare(multi["spoken"])[-30:])


def test_casting_rules():
    from narrator.casting import cast
    from narrator.project import default_bible
    voices = [{"id": i, "name": i, "gender": g, "age": "adult", "accent": a, "tags": t} for i, g, a, t in [
        ("nf", "female", "british", ["warm", "storyteller"]), ("bm", "male", "british", []), ("am", "male", "american", []),
        ("bf", "female", "british", []), ("af", "female", "american", [])]]

    class E(FakeEngine):
        def voices(self):
            return voices
    bible = default_bible({})
    bible["narrator"].update(gender="female", accent="british")
    bible["characters"] = {"Tom": {"gender": "male", "lines": 9}, "Ann": {"gender": "female", "lines": 5},
                           "Stranger": {"gender": "unknown", "lines": 2}}
    b = cast(bible, E(), {})
    v = {n: c["voices"]["fake"] for n, c in b["characters"].items()}
    assert b["narrator"]["voices"]["fake"] == "nf"
    assert v["Tom"] == "bm", "male, and the book's (narrator's) accent by default"
    assert v["Ann"] == "bf", "female, distinct from the narrator"
    assert v["Stranger"] == "nf", "unknown gender is voiced by the narrator, never a random voice"
    b = cast(b, E(), {"Tom": "am"})
    assert b["characters"]["Tom"]["voices"]["fake"] == "am"
    b = cast(b, E(), {}, recast=True)
    assert b["characters"]["Tom"]["voices"]["fake"] == "am", "a manual choice survives a recast"


def test_epub_chapters_by_toc_anchors_and_br_paragraphs(tmp_path):
    """Real-world EPUBs (e.g. scanned-library editions) put several chapters in one file, marked only by TOC
    anchors, and separate paragraphs with <br/>. Both must come out as proper chapters and paragraphs."""
    from ebooklib import epub
    b = epub.EpubBook()
    b.set_identifier("y"); b.set_title("Anchors"); b.add_author("A. Author"); b.set_language("en")
    body = ("<p>Front matter that is not a chapter.</p>"
            "<h2 id='pre'>PREFACE</h2><p>The artist is the creator of beautiful things.</p>"
            "<h2 id='c1'>CHAPTER I.</h2><div><p>" + "First chapter line one.<br/>“Hello,” said Lord Henry.<br/>" * 8 + "</p></div>"
            "<h2 id='c2'>CHAPTER II.</h2><p>" + "Second chapter sentence with words. " * 20 + "</p>")
    c = epub.EpubHtml(title="Book", file_name="all.xhtml", content=body)
    b.add_item(c)
    b.toc = (epub.Link("all.xhtml#pre", "Preface", "pre"), epub.Link("all.xhtml#c1", "Chapter 1.", "c1"),
             epub.Link("all.xhtml#c2", "Chapter 2.", "c2"))
    b.spine = [c]; b.add_item(epub.EpubNcx()); b.add_item(epub.EpubNav())
    f = tmp_path / "a.epub"; epub.write_epub(str(f), b)
    book = ingest(f, tmp_path / "books")
    titles = [ch["title"] for ch in book.meta["chapters"]]
    assert titles == ["Preface", "Chapter 1", "Chapter 2"], titles
    p1 = book.chapter(2)["paragraphs"]
    assert p1[:2] == ["First chapter line one.", "“Hello,” said Lord Henry."], p1[:3]
    assert not any("CHAPTER" in x for x in p1)
    assert "Front matter" not in " ".join(book.chapter(1)["paragraphs"])


def test_heuristic_honorific_speakers_and_no_place_names():
    """'said Lord Henry' must credit Lord Henry (honorifics used to be rejected), and proper nouns that never
    speak (places, nationalities) must not be credited with untagged lines."""
    paras = ["Lord Henry looked at Basil and smiled at the thought of London.",
             "“It is your best work, Basil,” said Lord Henry languidly.",
             "“I shall not send it anywhere,” Basil answered.",
             "London was hot. “Why not?”",
             "“Because I have put too much of myself into it.”"] * 2
    h = HeuristicDirector({"characters": {}})
    ch = {"number": 1, "title": "One", "paragraphs": paras}
    h.prelearn([ch])
    segs = h.direct_chapter(ch)
    assert fidelity_check(ch, segs)["ok"]
    speakers = {s["speaker"] for s in segs if s["speaker"] != "narrator"}
    assert "Lord Henry" in speakers, speakers
    assert "London" not in speakers, speakers


def test_long_paragraph_splits_at_sentences():
    """Paragraphs longer than an engine's take limit (Wilde's run to 3,000+ characters) split at sentence ends."""
    from narrator.render import split_sentences
    text = ("“It is your best work, Basil,” he said. " + "The Academy is too large and too vulgar. " * 30
            + "Whenever I have gone there, there have been so many people that I could not see the pictures.”")
    parts = split_sentences(text, 500)
    assert len(parts) > 2 and all(len(p) <= 500 for p in parts)
    assert norm_for_compare(" ".join(parts)) == norm_for_compare(text)
    assert all(p.rstrip().endswith((".", "”")) for p in parts)
