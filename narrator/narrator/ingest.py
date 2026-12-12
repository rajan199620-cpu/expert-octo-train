"""Read a book file (EPUB, PDF, TXT, MD, DOCX, HTML) into clean chapters."""
from __future__ import annotations

import re
import zipfile
from pathlib import Path

from .project import SCENE_BREAK, Book, slugify, write_json
from .textclean import (
    clean_paragraph, is_scene_break, normalize_chars, pdf_lines_to_paragraphs,
    strip_gutenberg, strip_repeated_page_furniture, text_to_paragraphs,
)

WORDS_PER_FALLBACK_CHAPTER = 4500
NUM_WORDS = r"one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|" \
            r"sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|[\w-]+"
CHAPTER_RE = re.compile(
    rf"^\s*((chapter|part|book|prologue|epilogue|interlude)\b[\s.:-]*([0-9IVXLCDM]+|{NUM_WORDS})?\b.*|[0-9]{{1,3}}\.?|[IVXLC]{{1,7}}\.?)\s*$",
    re.I,
)
SKIP_TITLES = re.compile(r"^(contents|table of contents|copyright|also by|acknowledg|about the author|index|dedication|cover|title page)", re.I)


def ingest(path: Path, books_dir: Path, title: str | None = None, author: str | None = None) -> Book:
    path = Path(path)
    if not path.exists():
        raise SystemExit(f"File not found: {path}")
    ext = path.suffix.lower()
    cover = None
    if ext == ".epub":
        meta_title, meta_author, chapters, cover = read_epub(path)
    elif ext == ".pdf":
        meta_title, meta_author, chapters = read_pdf(path)
    elif ext == ".docx":
        meta_title, meta_author, chapters = None, None, split_chapters(text_to_paragraphs(read_docx(path)))
    elif ext in (".html", ".htm", ".xhtml"):
        meta_title, meta_author, chapters = None, None, split_chapters(html_to_paragraphs(path.read_bytes()))
    elif ext in (".txt", ".md", ".markdown", ""):
        raw = path.read_text(encoding="utf-8", errors="replace")
        meta_title, meta_author = gutenberg_meta(raw)
        raw = strip_gutenberg(raw)
        if ext in (".md", ".markdown"):
            raw = markdown_to_text(raw)
        chapters = split_chapters(text_to_paragraphs(raw))
    else:
        raise SystemExit(f"Unsupported file type '{ext}'. Use EPUB, PDF, TXT, MD, DOCX or HTML.")

    chapters = [c for c in chapters if sum(len(p) for p in c["paragraphs"]) > 0]
    if not chapters:
        raise SystemExit("No readable text found. If this is a scanned PDF it needs OCR first.")

    title = title or meta_title or path.stem.replace("_", " ").replace("-", " ").title()
    author = author or meta_author or ""
    book_root = Path(books_dir) / slugify(title)
    book_root.mkdir(parents=True, exist_ok=True)
    listing = []
    for i, ch in enumerate(chapters, 1):
        write_json(book_root / "chapters" / f"ch{i:03d}.json", ch)
        words = sum(len(p.split()) for p in ch["paragraphs"])
        listing.append({"n": i, "title": ch["title"], "words": words})
    meta = {"title": title, "author": author, "source": str(path.resolve()), "chapters": listing}
    if cover:
        (book_root / "cover.jpg").write_bytes(cover)
        meta["cover"] = "cover.jpg"
    write_json(book_root / "meta.json", meta)
    return Book(book_root)


# ---------- chaptering ----------

def split_chapters(paragraphs: list[str]) -> list[dict]:
    heads = [i for i, p in enumerate(paragraphs) if len(p) < 70 and CHAPTER_RE.match(p) and not p.endswith(",")]
    chapters: list[dict] = []
    if len(heads) >= 2:
        if heads[0] > 0 and sum(len(p.split()) for p in paragraphs[: heads[0]]) > 150:
            chapters.append({"title": "Opening", "paragraphs": paragraphs[: heads[0]], "synthetic_title": True})
        for a, b in zip(heads, heads[1:] + [len(paragraphs)]):
            title = paragraphs[a].strip()
            body = paragraphs[a + 1: b]
            # A subtitle line right after "Chapter 3" ("The Long Night") belongs to the title.
            if body and len(body[0]) < 60 and not re.search(r"[.!?\"”]$", body[0]) and body[0] != SCENE_BREAK:
                title = f"{title}: {body[0]}"
                body = body[1:]
            if body:
                chapters.append({"title": title_case_heading(title), "paragraphs": body})
        return chapters
    # No headings found: split into listenable lengths at scene breaks or paragraph ends.
    cur, words, n = [], 0, 1
    for p in paragraphs:
        cur.append(p)
        words += len(p.split())
        if words >= WORDS_PER_FALLBACK_CHAPTER and (p == SCENE_BREAK or words >= WORDS_PER_FALLBACK_CHAPTER * 1.3):
            while cur and cur[-1] == SCENE_BREAK:
                cur.pop()
            chapters.append({"title": f"Part {n}", "paragraphs": cur, "synthetic_title": True})
            cur, words, n = [], 0, n + 1
    if cur:
        chapters.append({"title": f"Part {n}" if chapters else "Text", "paragraphs": cur, "synthetic_title": True})
    return chapters


def title_case_heading(t: str) -> str:
    return t.title() if t.isupper() else t


# ---------- formats ----------

CH_MARK = "\u0000CHAPTER\u0000"
PARA_SEP = "\u2029"
PREFACE_RE = re.compile(r"^(.{0,50}\b)?(preface|prologue|foreword|author'?s note)\.?$", re.I)


def read_epub(path: Path):
    from ebooklib import ITEM_COVER, ITEM_DOCUMENT, ITEM_IMAGE, epub
    book = epub.read_epub(str(path), options={"ignore_ncx": False})
    title = _first(book.get_metadata("DC", "title"))
    author = _first(book.get_metadata("DC", "creator"))
    toc_titles: dict[str, str] = {}               # file -> title (TOC entry pointing at the whole file)
    anchors: dict[str, list[tuple[str, str]]] = {}  # file -> [(fragment id, title)] in TOC order

    def walk(items):
        for it in items:
            node, children = (it if isinstance(it, tuple) else (it, []))
            href = getattr(node, "href", None)
            if href:
                f, _, frag = href.partition("#")
                f = f.split("/")[-1]
                if frag:
                    anchors.setdefault(f, []).append((frag, node.title))
                else:
                    toc_titles.setdefault(f, node.title)
            walk(children)
    walk(book.toc)
    # A "table of contents" page inside the text is not read aloud.
    stop_anchors: dict[str, str] = {}
    for ref in getattr(book, "guide", []) or []:
        if (ref.get("type") or "").lower() == "toc" and "#" in (ref.get("href") or ""):
            f, _, frag = ref["href"].partition("#")
            stop_anchors[f.split("/")[-1]] = frag

    chapters: list[dict] = []
    for idref, _linear in book.spine:
        item = book.get_item_with_id(idref)
        if item is None or item.get_type() != ITEM_DOCUMENT:
            continue
        fname = item.get_name().split("/")[-1]
        marks = anchors.get(fname, [])
        if marks or fname in stop_anchors:
            # Several chapters in one file (common in Calibre conversions): cut at the TOC anchors.
            paras = html_to_paragraphs(item.get_content(), marks=marks, stop=stop_anchors.get(fname))
            cur = None
            for p in paras:
                if p.startswith(CH_MARK):
                    cur = {"title": p[len(CH_MARK):].strip(), "paragraphs": []}
                    chapters.append(cur)
                elif cur is not None:
                    cur["paragraphs"].append(p)
                elif chapters:
                    chapters[-1]["paragraphs"].append(p)   # chapter (or preface) continued from the previous file
                elif PREFACE_RE.match(p):
                    # The author's own preface/prologue is part of the book even if the TOC skips it.
                    cur = {"title": PREFACE_RE.match(p).group(2).title(), "paragraphs": []}
                    chapters.append(cur)
                # else: front matter before the first chapter (about the author, contents): skipped
            for c in chapters:
                ps = c["paragraphs"]
                while ps and (ps[0] == SCENE_BREAK or _same_heading(ps[0], c["title"])):
                    ps.pop(0)
            continue
        paras, heading = html_to_paragraphs(item.get_content(), want_heading=True)
        words = sum(len(p.split()) for p in paras)
        name = toc_titles.get(fname) or heading or ""
        if words < 40 and (not name or SKIP_TITLES.match(name) or words < 15):
            continue
        if name and SKIP_TITLES.match(name):
            continue
        if paras and heading and (paras[0].strip() == heading.strip() or _same_heading(paras[0], name)):
            paras = paras[1:]
        chapters.append({"title": (name or "").strip(), "paragraphs": paras})
    chapters = [c for c in chapters if c["paragraphs"] and not SKIP_TITLES.match(c["title"] or "")]
    for k, c in enumerate(chapters, 1):
        if not c["title"]:
            c["title"] = f"Chapter {k}"
        c["title"] = c["title"].rstrip(". ") if re.fullmatch(r"(chapter|part)\s+\w+\.?", c["title"], re.I) else c["title"]
    cover = None
    for item in list(book.get_items_of_type(ITEM_COVER)) + list(book.get_items_of_type(ITEM_IMAGE)):
        if "cover" in item.get_name().lower() or item.get_type() == ITEM_COVER:
            cover = item.get_content()
            break
    return title, author, chapters, cover


ROMAN = {"i": 1, "v": 5, "x": 10, "l": 50, "c": 100}


def _roman(s: str) -> int | None:
    if not re.fullmatch(r"[ivxlc]+", s):
        return None
    total = 0
    for a, b in zip(s, s[1:] + " "):
        v = ROMAN[a]
        total += -v if b != " " and ROMAN.get(b, 0) > v else v
    return total


def _same_heading(p: str, title: str) -> bool:
    """'CHAPTER I.' == 'Chapter 1' == 'chapter one'? (A duplicate heading must not be read twice.)"""
    def n(x: str) -> str:
        words = re.sub(r"[^a-z0-9 ]", " ", x.lower()).split()
        out = []
        for w in words:
            r = _roman(w) if out and out[-1] in ("chapter", "part", "book") else None
            out.append(str(r) if r else str(NUMBER_WORDS.index(w) + 1) if w in NUMBER_WORDS else w)
        return "".join(out)
    return len(p) < 80 and n(p) == n(title)


NUMBER_WORDS = ["one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve",
                "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty"]


def _first(md):
    return md[0][0] if md else None


BLOCKS = ["p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "li", "div", "pre"]
TEXT_BLOCKS = ["p", "h1", "h2", "h3", "h4", "h5", "h6", "li", "pre"]


def _anchor_block(el):
    """The element to cut before: the text block holding the anchor, else the anchor itself
    (never a big wrapper div, which would move the cut to the top of the file)."""
    if el.name in TEXT_BLOCKS:
        return el
    parent = el.find_parent(TEXT_BLOCKS)
    return parent if parent is not None else el


def html_to_paragraphs(html: bytes, want_heading: bool = False, marks=None, stop: str | None = None):
    from bs4 import BeautifulSoup
    soup = BeautifulSoup(html, "html.parser")
    if stop:
        el = soup.find(id=stop)
        if el is not None:
            block = _anchor_block(el)
            for sib in list(block.find_all_next()):
                if sib.parent is not None:
                    sib.extract()
            block.extract()
    for frag, title in marks or []:
        el = soup.find(id=frag) or soup.find(attrs={"name": frag})
        if el is None:
            continue
        block = _anchor_block(el)
        marker = soup.new_tag("p")
        marker.string = CH_MARK + (title or "")
        block.insert_before(marker)
    # Some books separate paragraphs (or verse lines) with <br/> inside one <p>: treat as breaks.
    for br in soup.find_all("br"):
        br.replace_with(PARA_SEP)
    for tag in soup(["script", "style", "nav", "aside", "figure", "sup"]):
        if tag.name == "sup" and not (tag.find("a") or tag.get_text(strip=True).isdigit()):
            continue
        tag.decompose()
    for a in soup.find_all("a", attrs={"epub:type": "noteref"}):
        a.decompose()
    heading = None
    h = soup.find(["h1", "h2", "h3"])
    if h:
        heading = " ".join(h.get_text(" ", strip=True).split())
    paras: list[str] = []
    blocks = soup.find_all(["p", "h1", "h2", "h3", "h4", "blockquote", "li", "hr", "div", "pre"])
    for b in blocks:
        if b.name == "hr":
            if paras and paras[-1] != SCENE_BREAK:
                paras.append(SCENE_BREAK)
            continue
        if b.name == "div" and b.find(["p", "div", "h1", "h2", "h3", "blockquote"]):
            continue  # container; its children are handled
        if b.find_parent(["p", "li", "blockquote"]) and b.name in ("p", "div"):
            continue
        raw = b.get_text(" ", strip=False)
        if raw.startswith(CH_MARK):
            paras.append(raw)
            continue
        for piece in raw.split(PARA_SEP):
            txt = clean_paragraph(normalize_chars(piece))
            if not txt:
                continue
            if is_scene_break(txt):
                if paras and paras[-1] != SCENE_BREAK:
                    paras.append(SCENE_BREAK)
                continue
            paras.append(txt)
    if not blocks:
        paras = text_to_paragraphs(soup.get_text("\n"))
    while paras and paras[0] == SCENE_BREAK:
        paras.pop(0)
    while paras and paras[-1] == SCENE_BREAK:
        paras.pop()
    return (paras, heading) if want_heading else paras


def read_pdf(path: Path):
    from pypdf import PdfReader
    reader = PdfReader(str(path))
    info = reader.metadata or {}
    title = (info.get("/Title") or None) if info else None
    author = (info.get("/Author") or None) if info else None
    pages = [normalize_chars(pg.extract_text() or "") for pg in reader.pages]
    if sum(len(p.strip()) for p in pages) < 200:
        raise SystemExit("This PDF has almost no text layer (probably scanned). Run OCR on it first, e.g. `ocrmypdf in.pdf out.pdf`.")
    pages = strip_repeated_page_furniture(pages)
    text = pdf_lines_to_paragraphs("\n".join(pages))
    return title, author, split_chapters(text_to_paragraphs(text))


def read_docx(path: Path) -> str:
    from bs4 import BeautifulSoup
    with zipfile.ZipFile(path) as z:
        xml = z.read("word/document.xml")
    import warnings
    from bs4 import XMLParsedAsHTMLWarning
    warnings.filterwarnings("ignore", category=XMLParsedAsHTMLWarning)
    soup = BeautifulSoup(xml, "html.parser")
    paras = []
    for p in soup.find_all("w:p"):
        t = "".join(x.get_text() for x in p.find_all("w:t"))
        paras.append(t)
    return "\n\n".join(paras)


def markdown_to_text(md: str) -> str:
    md = re.sub(r"^#{1,6}\s*", "", md, flags=re.M)
    md = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", md)
    md = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", md)
    md = re.sub(r"(\*\*|__)(.+?)\1", r"\2", md)
    md = re.sub(r"(?<![\w*])\*(?!\s)(.+?)(?<!\s)\*(?!\w)", r"\1", md)
    md = re.sub(r"`([^`]+)`", r"\1", md)
    return md


def gutenberg_meta(raw: str):
    t = re.search(r"^Title:\s*(.+)$", raw[:5000], re.M)
    a = re.search(r"^Author:\s*(.+)$", raw[:5000], re.M)
    return (t.group(1).strip() if t else None), (a.group(1).strip() if a else None)
