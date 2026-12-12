"""The director: reads the book like a narrator preparing a performance, and writes the script.

This is where "human" comes from. A voice engine on its own reads sentence by sentence and
has no idea who is talking, what they want, or what just happened. A professional narrator
does all of that preparation before recording. The director does that preparation:

  1. Bible pass: tone of the book, the narrator's persona, the cast (gender, age, accent,
     how each person sounds), pronunciations of invented or tricky names.
  2. Chapter pass: splits the text by speaker and emotional beat, and writes an actable
     direction for every segment, keeping the author's words exactly.

Three ways to run it:
  - "claude":    Claude through the Anthropic API (automated, whole books)
  - "manual":    Claude Code itself (`narrate brief` prints the brief, Claude Code writes the
                 script, `narrate check` verifies it). No API key needed.
  - "heuristic": rule-based, offline, free. Gets speakers mostly right, directions basic.
"""
from __future__ import annotations

import json
import sys

from .project import SCENE_BREAK, Book
from .script import SEGMENT_SCHEMA, HeuristicDirector, clean_segment, repair

DEFAULT_MODEL = "claude-opus-5-5"
WINDOW_WORDS = 2500          # words of source per director call; output is ~2-3x that in tokens

DIRECTION_GUIDE = """\
You are the director and dialogue coach for a premium, full-cast audiobook. Your script is
performed by expressive AI voices that do exactly what your notes say, and nothing more. Flat
or generic notes produce a robotic reading; specific, human notes produce a performance.
Your job is to make a listener forget they are hearing a machine.

THE ONE HARD RULE
Copy the author's words exactly. Every character of every paragraph must appear in exactly
one segment, in order: same words, same punctuation, same quote marks. Never fix, trim,
modernize, summarize or add anything (not even "he said"). Paragraphs are numbered [P#]; set
"para" to that number. A paragraph may be split into several segments, but a segment never
spans two paragraphs. Paragraphs shown as "* * *" are scene breaks: produce no segment for them.

HOW TO SEGMENT
- Start a new segment when the speaker changes or the emotional temperature changes.
- Dialogue goes to the character who speaks it. The tag and any action around it ("she said,
  turning away") belong to the narrator. Example: “Get out,” she said. “Now.” becomes three
  segments: character / narrator / character.
- Keep calm narration together in long segments (a whole paragraph or more of one mood).
  Long segments sound natural; chopped-up segments sound robotic.
- Inner thoughts in italics or free indirect speech stay with the narrator, coloured by the
  point-of-view character's mood.
- In first-person books the narrator IS the protagonist: use speaker "narrator" for both
  their narration and their dialogue.
- Unnamed speakers: give a stable descriptive name ("Old fisherman", "Guard 2").

HOW TO WRITE A DIRECTION (the part that matters most)
Write what a real director would say to an actor in the booth, in under 25 words:
  intent (what the speaker wants) + emotion underneath + energy/volume + pace.
  GOOD: "trying to sound casual, failing; a nervous laugh under the words, quick"
  GOOD: "exhausted, flat, almost no breath behind it; slow"
  GOOD: "savoring the threat; quiet, smiling, each word placed"
  BAD:  "sad"      BAD: "neutral"      BAD: "read normally"
- Read for subtext. Lines often mean the opposite of what they say; direct the meaning.
- Narration is a performance too, but a restrained one: it follows the scene (tighter and
  quicker in action, softer and slower in grief, dry when the prose is dry). Never theatrical.
- Vary it. Real speech is uneven. Do not repeat the same note on consecutive segments unless
  the moment truly holds.
- Stay true to each character's established voice from the bible across the whole book.

CUE (optional, for voices that take audio tags)
One to three words naming an audible non-verbal or delivery tag, used sparingly and only when
the text earns it: whispers, sighs, laughs, chuckles, gasps, crying, shouting, nervous,
sarcastic, excited, exhales, clears throat, pause. Otherwise "".

PAUSE_AFTER
Seconds of silence after the segment, only for a dramatic beat a human narrator would hold:
before a reveal, after a death, at the end of a section (0.8 to 2.5). Otherwise 0, and the
natural rhythm is handled for you.

NEW CHARACTERS AND PRONUNCIATIONS
List any speaking character not already in the bible in "new_characters" with gender
(female/male/neutral), age (child/teen/young adult/adult/middle-aged/elderly), accent (or ""),
and a one-sentence persona describing how they sound. Add invented or ambiguous names to
"pronunciations" with a simple respelling ("Hermione" -> "her-MY-oh-nee").
"""

BIBLE_GUIDE = """\
You are casting a premium audiobook. Read the opening of the book and decide how it should
sound. Return:
- tone: two or three sentences on genre, mood and pacing, as a note to the narrator.
- narrator: gender, age, accent and a vivid persona for the narrating voice. For a first-person
  book, the narrator is the protagonist: match their gender, age and background. For
  third-person, choose the voice that best serves the book's world and readership.
- first_person: the protagonist's name if the book is first-person, else "".
- characters: every speaking character you can identify, with gender, age, accent, aliases
  (other names they are called by in the text), and a one-sentence persona describing how
  they sound (pitch, texture, rhythm, attitude).
- pronunciations: invented or ambiguous names with a simple respelling.
"""

CHARACTER_SCHEMA = {
    "type": "object",
    "properties": {
        "name": {"type": "string"},
        "gender": {"type": "string"},
        "age": {"type": "string"},
        "accent": {"type": "string"},
        "aliases": {"type": "array", "items": {"type": "string"}},
        "persona": {"type": "string"},
    },
    "required": ["name", "gender", "age", "accent", "aliases", "persona"],
    "additionalProperties": False,
}
PRON_SCHEMA = {
    "type": "object",
    "properties": {"word": {"type": "string"}, "say": {"type": "string"}},
    "required": ["word", "say"],
    "additionalProperties": False,
}
CHAPTER_OUTPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "new_characters": {"type": "array", "items": CHARACTER_SCHEMA},
        "pronunciations": {"type": "array", "items": PRON_SCHEMA},
        "segments": {"type": "array", "items": SEGMENT_SCHEMA},
    },
    "required": ["new_characters", "pronunciations", "segments"],
    "additionalProperties": False,
}
BIBLE_OUTPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "tone": {"type": "string"},
        "narrator": {
            "type": "object",
            "properties": {
                "gender": {"type": "string"}, "age": {"type": "string"},
                "accent": {"type": "string"}, "persona": {"type": "string"},
            },
            "required": ["gender", "age", "accent", "persona"],
            "additionalProperties": False,
        },
        "first_person": {"type": "string"},
        "characters": {"type": "array", "items": CHARACTER_SCHEMA},
        "pronunciations": {"type": "array", "items": PRON_SCHEMA},
    },
    "required": ["tone", "narrator", "first_person", "characters", "pronunciations"],
    "additionalProperties": False,
}


# ---------------------------------------------------------------------------

def numbered(paragraphs: list[str], start: int, end: int) -> str:
    return "\n\n".join(f"[P{i}] {paragraphs[i]}" for i in range(start, end))


def windows(paragraphs: list[str], max_words: int = WINDOW_WORDS) -> list[tuple[int, int]]:
    out, start, words = [], 0, 0
    for i, p in enumerate(paragraphs):
        words += len(p.split())
        if words >= max_words and i + 1 < len(paragraphs):
            out.append((start, i + 1))
            start, words = i + 1, 0
    if start < len(paragraphs):
        out.append((start, len(paragraphs)))
    return out


def bible_for_prompt(bible: dict) -> str:
    slim = {
        "tone": bible.get("tone", ""),
        "narrator": {k: bible.get("narrator", {}).get(k, "") for k in ("gender", "age", "accent", "persona")},
        "first_person": bible.get("first_person", ""),
        "characters": {n: {k: c.get(k) for k in ("gender", "age", "accent", "aliases", "persona") if c.get(k)}
                       for n, c in bible.get("characters", {}).items()},
    }
    return json.dumps(slim, ensure_ascii=False, indent=1)


def chapter_brief(book: Book, n: int, start: int = 0, end: int | None = None) -> str:
    """Everything a director needs for one chapter (or a window of it)."""
    ch = book.chapter(n)
    end = len(ch["paragraphs"]) if end is None else end
    prev = book.script(n - 1) if n > 1 else None
    recap = ""
    if prev and prev.get("segments"):
        tail = prev["segments"][-4:]
        recap = "\n".join(f'{s["speaker"]}: {s["text"][:200]}' for s in tail)
    return (
        f"BOOK: {book.meta.get('title')} by {book.meta.get('author') or 'unknown'}\n"
        f"CHAPTER {n}: {ch['title']}\n\n"
        f"BIBLE (cast and tone so far):\n{bible_for_prompt(book.bible())}\n\n"
        + (f"HOW THE PREVIOUS CHAPTER ENDED:\n{recap}\n\n" if recap else "")
        + f"TEXT (paragraphs {start}-{end - 1}):\n\n{numbered(ch['paragraphs'], start, end)}\n"
    )


def merge_bible(bible: dict, new_chars: list[dict], prons: list[dict]) -> dict:
    chars = bible.setdefault("characters", {})
    for c in new_chars:
        name = (c.get("name") or "").strip()
        if not name or name.lower() == "narrator":
            continue
        cur = chars.setdefault(name, {})
        for k in ("gender", "age", "accent", "persona", "aliases"):
            if c.get(k) and not cur.get(k):
                cur[k] = c[k]
        cur.setdefault("voices", {})
    pr = bible.setdefault("pronunciations", {})
    for p in prons:
        if p.get("word") and p.get("say") and p["word"] not in pr:
            pr[p["word"]] = p["say"]
    return bible


def register_speakers(bible: dict, segments: list[dict], discovered: dict | None = None) -> dict:
    chars = bible.setdefault("characters", {})
    for name, info in (discovered or {}).items():
        if name not in chars:
            chars[name] = {k: v for k, v in info.items() if k != "lines"} | {"voices": {}}
        elif chars[name].get("gender", "unknown") in ("unknown", "") and info.get("gender") not in (None, "unknown"):
            chars[name]["gender"] = info["gender"]
    for s in segments:
        if s["speaker"] != "narrator" and s["speaker"] not in chars:
            chars[s["speaker"]] = {"gender": "unknown", "age": "adult", "accent": "", "persona": "", "voices": {}}
    return bible


def recount_lines(book: Book, bible: dict) -> dict:
    """Lines per character across every script (fresh count, so re-directing never double-counts)."""
    counts: dict[str, int] = {}
    for n in book.chapter_numbers():
        sc = book.script(n)
        for s in (sc or {}).get("segments", []):
            counts[s["speaker"]] = counts.get(s["speaker"], 0) + 1
    for name, c in bible.get("characters", {}).items():
        c["lines"] = counts.get(name, 0)
    return bible


# ---------------------------------------------------------------------------

class ClaudeDirector:
    def __init__(self, model: str = DEFAULT_MODEL, effort: str = "high"):
        try:
            import anthropic
        except ImportError:
            raise SystemExit("The Claude director needs the SDK: pip install anthropic")
        self.anthropic = anthropic
        self.client = anthropic.Anthropic()
        self.model = model
        self.effort = effort

    def _call(self, system: str, user: str, schema: dict) -> dict:
        a = self.anthropic
        try:
            with self.client.beta.messages.stream(
                model=self.model,
                max_tokens=64000,
                system=system,
                cache_control={"type": "ephemeral"},
                thinking={"type": "adaptive"},
                output_config={"effort": self.effort, "format": {"type": "json_schema", "schema": schema}},
                betas=["server-side-fallback-2026-07-01"],
                fallbacks="default",
                messages=[{"role": "user", "content": user}],
            ) as stream:
                msg = stream.get_final_message()
        except a.AuthenticationError:
            raise SystemExit("Anthropic API key rejected. Run `ant auth login` or set ANTHROPIC_API_KEY, "
                             "or use --director manual (Claude Code) or --director heuristic.")
        except a.NotFoundError:
            raise SystemExit(f"Model '{self.model}' not available to this account. Pass --model.")
        except a.RateLimitError:
            raise SystemExit("Still rate limited after retries. Wait a minute and re-run; finished chapters are kept.")
        except a.APIStatusError as e:
            raise SystemExit(f"Anthropic API error {e.status_code}: {e.message}")
        except a.APIConnectionError:
            raise SystemExit("Could not reach the Anthropic API (network).")
        if msg.stop_reason == "refusal":
            raise RuntimeError("refusal")
        if msg.stop_reason == "max_tokens":
            raise RuntimeError("max_tokens")
        text = next((b.text for b in msg.content if b.type == "text"), "")
        return json.loads(text)

    def make_bible(self, book: Book) -> dict:
        bible = book.bible()
        paras, words = [], 0
        for n in book.chapter_numbers():
            for p in book.chapter(n)["paragraphs"]:
                paras.append(p)
                words += len(p.split())
            if words > 12000:
                break
        user = (f"BOOK: {book.meta.get('title')} by {book.meta.get('author') or 'unknown'}\n"
                f"CHAPTERS: {', '.join(c['title'] for c in book.meta['chapters'][:60])}\n\n"
                f"OPENING TEXT:\n\n" + "\n\n".join(paras))
        out = self._call(BIBLE_GUIDE, user, BIBLE_OUTPUT_SCHEMA)
        bible["tone"] = out["tone"]
        bible["narrator"].update(out["narrator"])
        bible["first_person"] = out.get("first_person", "")
        return merge_bible(bible, out["characters"], out["pronunciations"])

    def direct_window(self, book: Book, n: int, start: int, end: int) -> dict:
        user = chapter_brief(book, n, start, end) + "\nWrite the performance script for these paragraphs."
        try:
            return self._call(DIRECTION_GUIDE, user, CHAPTER_OUTPUT_SCHEMA)
        except RuntimeError as e:
            if str(e) == "max_tokens" and end - start > 1:
                mid = (start + end) // 2
                a = self.direct_window(book, n, start, mid)
                b = self.direct_window(book, n, mid, end)
                return {k: a[k] + b[k] for k in a}
            if str(e) == "refusal":
                print(f"  ! chapter {n} paragraphs {start}-{end - 1}: declined by the model; using rule-based direction",
                      file=sys.stderr)
                return {"new_characters": [], "pronunciations": [], "segments": []}
            raise


def direct_book(book: Book, chapters: list[int], director: str, model: str = DEFAULT_MODEL,
                force: bool = False, effort: str = "high") -> None:
    if director == "manual":
        raise SystemExit("Manual (Claude Code) direction: run `narrate brief` for a chapter, write "
                         "scripts/chNNN.json, then `narrate check`. See .claude/skills/audiobook/SKILL.md.")
    claude = ClaudeDirector(model, effort) if director == "claude" else None
    bible = book.bible()
    if claude and not book.bible_path.exists():
        print("Reading the opening and casting the book...", file=sys.stderr)
        bible = claude.make_bible(book)
        book.save_bible(bible)
        print(f"  tone: {bible['tone'][:140]}", file=sys.stderr)
        print(f"  cast: {', '.join(bible['characters']) or '(none yet)'}", file=sys.stderr)
    heur = HeuristicDirector(bible)
    if not claude:
        heur.prelearn([book.chapter(k) for k in book.chapter_numbers()])
    for n in chapters:
        if book.script_path(n).exists() and not force:
            print(f"Chapter {n}: script exists (use --force to redo)", file=sys.stderr)
            continue
        ch = book.chapter(n)
        segments: list[dict] = []
        if claude:
            for (a, b) in windows(ch["paragraphs"]):
                if all(p == SCENE_BREAK for p in ch["paragraphs"][a:b]):
                    continue
                out = claude.direct_window(book, n, a, b)
                bible = merge_bible(book.bible(), out["new_characters"], out["pronunciations"])
                book.save_bible(bible)
                segments += [clean_segment(s) for s in out["segments"]]
                print(f"  chapter {n}: directed paragraphs {a}-{b - 1}", file=sys.stderr)
            # Self-healing: any paragraph whose words were not kept exactly gets one more try from Claude
            # before falling back to the rule-based director.
            from .script import fidelity_check
            rep = fidelity_check(ch, segments)
            broken = sorted(set(rep["bad_paras"]) | set(rep["missing_paras"]))
            if broken:
                print(f"  chapter {n}: retrying {len(broken)} paragraph(s) whose text was not kept exactly", file=sys.stderr)
                runs, cur = [], [broken[0]]
                for k in broken[1:]:
                    if k == cur[-1] + 1:
                        cur.append(k)
                    else:
                        runs.append(cur); cur = [k]
                runs.append(cur)
                for run in runs:
                    out = claude.direct_window(book, n, run[0], run[-1] + 1)
                    retry = [clean_segment(x) for x in out["segments"] if run[0] <= x.get("para", -1) <= run[-1]]
                    segments = [x for x in segments if x["para"] not in run] + retry
                segments.sort(key=lambda x: x["para"])   # stable: keeps order within a paragraph
            heur.bible = bible
        else:
            segments = heur.direct_chapter(ch)
        segments, report = repair(ch, segments, bible)
        bible = register_speakers(book.bible() if claude else bible, segments,
                                  None if claude else heur.bible_updates())
        if not claude:
            heur.counts.clear()
        book.save_bible(bible)
        from .project import write_json
        write_json(book.script_path(n), {"chapter": n, "title": ch["title"], "director": director,
                                         "model": model if claude else None, "segments": segments})
        book.save_bible(recount_lines(book, book.bible()))
        fixed = report.get("repaired_paras", [])
        print(f"Chapter {n}: {len(segments)} segments"
              + (f" ({len(fixed)} paragraph(s) re-segmented by rules to keep the text exact)" if fixed else ""),
              file=sys.stderr)
