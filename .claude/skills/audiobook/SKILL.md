---
name: audiobook
description: Turn a book the user gives you (EPUB, PDF, TXT, MD, DOCX, HTML) into a human-sounding, directed audiobook with a read-along player, using the `narrate` tool in narrator/. Use whenever the user asks to read, recite, narrate or "audiobook" a book, chapter or story, wants to listen to a document, or invokes /audiobook. Claude acts as the audiobook director (who speaks, how, with what emotion) and a voice engine performs it.
---

# Audiobook director

The user's non-negotiable: it must sound like a human performance, not a machine reading.
That comes from two things: **direction** (you) and an **expressive voice engine**. Never skip
the direction step, and be honest about engine quality.

## 0. Setup (once)

```bash
cd narrator && pip install -e ".[all]" -q   # skip if `narrate --help` already works
```

Pick the engine from the keys that exist (check env vars, never print them):
`ELEVENLABS_API_KEY` -> `elevenlabs` (most expressive), `GEMINI_API_KEY` -> `gemini`,
`OPENAI_API_KEY` -> `openai`, none -> `kokoro` (offline, free). If the user wants free only, use
kokoro and don't push paid keys. With kokoro: `narrate cast <slug> -e kokoro` (the narrator voices
everyone through blends, the most natural free option), offer `render --breaths`, and audition
narrators before the full render. Be honest that it can't act out directions the way cloud
engines do.

## 1. Ingest

```bash
narrate ingest "<path to book>"      # prints the workspace slug, chapters, length
```
Check the chapter list looks right (no copyright pages, no merged chapters). If the user gave a
title or author, pass `--title/--author`.

## 2. Direct (this is your job, and it matters most)

**If Anthropic API credentials exist** (`ANTHROPIC_API_KEY` or an `ant auth login` profile), let the
automated director do the whole book: `narrate direct <slug> -d claude`.

**Otherwise you direct it yourself, chapter by chapter:**

1. Draft: `narrate direct <slug> -d heuristic` (exact text, rough speakers, bland directions).
2. Bible: read the first chapter or two (`narrate brief <slug> --chapter 1` prints the text with
   paragraph numbers and the full direction guide; read the guide once). Edit
   `books/<slug>/bible.json`: `tone`, `narrator` (gender, age, accent, persona), `first_person`,
   each character's gender/age/accent/persona/aliases, and `pronunciations` for invented names.
   Rename placeholder speakers ("Unknown man") to real names or stable descriptions.
3. Per chapter: `narrate table <slug> --chapter N` shows every segment as
   `i | para | speaker | cue | pause | direction | text`. Write an edits file (JSON list) and apply it:
   ```json
   [{"i": 4, "speaker": "Mara", "direction": "defensive, quiet, not looking at him; clipped"},
    {"i": 9, "cue": "sarcastic", "direction": "dry, deflecting"},
    {"i": 12, "pause_after": 1.5},
    {"i": 7, "split": ["She almost smiled. Almost.", "Then she turned the envelope over, slid her thumb under the flap, and tore."],
     "split_meta": [{"direction": "warm, catching on the second almost", "pause_after": 0.5}, {"direction": "decisive, quicker"}]}]
   ```
   `narrate apply <slug> --chapter N edits.json` refuses anything that changes the author's words.
   Fix every wrong speaker, give every segment a specific, actable direction (intent + emotion +
   energy + pace, under 25 words, never "neutral" or "sad"), add cues only where the text earns them,
   and pauses only for real dramatic beats. Follow the guide printed by `narrate brief`.
4. `narrate check <slug>` at the end.

Long books: work through chapters in order and keep going without asking between chapters. If the
user wants it faster, offer to split chapters across subagents (each one: table -> edits -> apply).

## 3. Cast, audition, preview: before spending money

```bash
narrate cast <slug> -e <engine>                       # auto-cast from the bible
narrate audition <slug> -e <engine> --role narrator   # same passage in 4 candidate voices
narrate render <slug> -e <engine> --preview 12        # first ~2 minutes
```
Send the audition/preview MP3s to the user (SendUserFile) and let them choose the narrator and
confirm before rendering the whole book: cloud engines bill per character.
`--cast solo` (default on cloud engines) is one narrator voicing everyone, a paragraph per take: the
most natural sound. `--cast full` gives each character their own voice. Offer both on the preview
if the user cares.

## 4. Render and deliver

```bash
narrate render <slug> -e <engine>      # resumable: re-run after any failure, cached lines are free
narrate build <slug>                   # player/index.html + <slug>.m4b with chapter marks
narrate qc <slug>                      # loudness/peak/noise vs audiobook (ACX) spec
```
"Recite it to me": send `books/<slug>/audio/chNNN.mp3` for the chapter they want (SendUserFile,
display render), or the read-along player, or the `.m4b` for any audiobook app.

The player highlights each word as it is spoken (tap a word to jump there) and lets the listener
highlight, write notes, flag words that sound wrong, and ask Claude about what they just heard,
with no spoilers. Asking only works when the player runs as a claude.ai artifact (it uses the page's
`sample`, `tts` and `dictation` capabilities, so no key): `narrate build <slug> --site <dir>` writes
the page plus its audio; publish that folder with the artifacts tools (files of at most 64 MiB a call,
so send index.html and a few chapters first, then the rest in patch mode), then declare
`{sample:{}, tts:{}, dictation:{}}`. Opened from disk, it offers "copy question for Claude" instead.

## Questions about the audiobook in chat

If the user asks about a moment ("what did he mean at 14:20 in chapter 3?"), run
`narrate where <slug> --chapter N --at 14:20`: it prints the line being read then, who says it,
the words heard so far and the lines before. Answer from that without spoiling anything later.
If they paste their exported notes, "Sounds wrong" entries name the word and chapter file: fix
them with `narrate lexicon` and re-render those chapters (only the affected lines re-synthesize).

## Fixing what the user hears

- Mispronounced word: `narrate lexicon <slug> --add "Siobhan=shi-VAWN"` then re-render (only lines
  with that word re-synthesize).
- Wrong voice for a character: `narrate cast <slug> -e <engine> --set "Mara=Kore"`.
- A line performed badly: change its direction with `table` + `apply`, re-render.
