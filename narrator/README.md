# Narrator

Put a book in, get back an audiobook that sounds performed, not read.

```
book.epub ──► ingest ──► DIRECTOR ──► cast ──► PERFORMER ──► master ──► read-along player + .m4b
              clean       Claude reads    a voice     expressive     human rhythm,
              chapters    it like a       per role    voice engine   room tone, ACX
                          narrator                                   loudness
```

## Why it doesn't sound mechanical

A text-to-speech engine on its own reads sentence by sentence. It doesn't know who is talking,
what they want, or what just happened. That's what makes it sound like a machine. A human narrator
prepares first. Narrator does that preparation:

1. **Direction.** Claude reads each chapter the way a narrator preps a performance. For every
   stretch of text it decides who is speaking and writes an actable note covering intent,
   emotion, energy and pace ("trying to sound casual, failing; nervous laugh under it, quick").
   It also builds a *bible* for the whole book: its tone, a narrator persona, the cast with how
   each character sounds, and how to pronounce invented names.
2. **One breath per paragraph.** In the default *solo* mode, one narrator performs a whole
   paragraph per take and shifts subtly into each character's voice, as a human narrator does.
   No seams mid-thought. This is the single biggest difference from typical AI audiobooks,
   which stitch isolated sentences together. *Full-cast* mode, with a voice per character, is
   also available.
3. **Expressive engines, steered.** Each engine gets the direction in the form it understands:
   inline audio tags for ElevenLabs v3, structured director's notes for Gemini, acting
   instructions for OpenAI.
4. **Human rhythm in the edit.** Pauses depend on context: a quick dialogue exchange,
   a paragraph turn, a scene break, a held dramatic beat. Each pause varies a little, like
   breath. Every line is levelled, but whispers stay soft and shouts stay loud. A faint room
   tone runs underneath, so silences sound like a quiet booth, not a dropout. The final mix is
   normalised to audiobook (ACX) loudness spec.
5. **The author's words, exactly.** Every script is checked word by word against the book.
   Anything a director dropped, paraphrased or invented is caught and repaired automatically.

## Features borrowed from the best apps

| From | Feature |
|---|---|
| Audible | `.m4b` with chapter marks, cover and metadata; variable speed; sleep timer (minutes or end of chapter); bookmarks; resume where you left off |
| Speechify / Voice Dream | read-along: the text highlights as it's spoken; tap any sentence to jump there; adjustable font size; dark mode |
| Voice Dream | pronunciation dictionary (`narrate lexicon`) |
| ElevenReader | bring your own EPUB/PDF/TXT/DOCX; choose voices; audition before committing |
| Pro audiobook studios | casting per character, a director's script, ACX loudness / peak / noise-floor QC (`narrate qc`) |
| Lock screen | media-session controls (play/pause/skip from headphones or lock screen) |

## Install

```bash
cd narrator
pip install -e ".[all]"        # needs Python 3.10+ and ffmpeg
```

## Use

```bash
# Everything in one go
narrate make mybook.epub --engine elevenlabs --director claude

# Or step by step, listening before you spend
narrate ingest mybook.epub
narrate direct my-book --director claude          # or: heuristic (offline), or let Claude Code direct
narrate cast my-book --engine gemini
narrate audition my-book --engine gemini --role narrator
narrate render my-book --engine gemini --preview 12
narrate render my-book --engine gemini
narrate build my-book                              # books/my-book/player/index.html + my-book.m4b
narrate qc my-book
narrate where my-book --chapter 3 --at 14:20       # what was being read at that moment
```

### The read-along player

- Each word lights up as it is spoken; tap any word to jump there. With the offline engine the
  sentence starts are exact (found from the silence between sentences); words inside a sentence
  are placed by their length.
- Speed 0.75–3× (`[` and `]` step by 0.05), sleep timer, bookmarks, text size, dark mode, follow mode.
- Select words to **highlight**, add a **note**, **ask** about them, get their **meaning**, or flag
  that they **sound wrong**. "Copy all" exports everything as text, including the fix list.
- **Ask** pauses the book and answers questions about what you have heard so far: what just
  happened, explain this passage, who's who, catch me up, what did they mean, or anything you type
  or say. Only the text up to your position is sent, with an instruction not to spoil anything later.
  After a long break it offers to catch you up.
- Asking needs the claude.ai version: `narrate build my-book --site out/` writes the page with its
  audio, ready to publish as an artifact (it then uses your Claude plan; no key). Opened from disk,
  the player offers "Copy question for Claude" instead.

Inside Claude Code you can just say *"make an audiobook of ~/Books/mybook.epub"* or run
`/audiobook`. Claude Code becomes the director itself (no Anthropic API key needed). See
`.claude/skills/audiobook/SKILL.md`.

### Keys

| Engine | Env var | Notes |
|---|---|---|
| `elevenlabs` | `ELEVENLABS_API_KEY` | Eleven v3. Rated most expressive for narration in 2026 reviews. |
| `gemini` | `GEMINI_API_KEY` | Gemini TTS. Natural-language direction, strong long-form consistency, free tier for trying it. |
| `openai` | `OPENAI_API_KEY` | gpt-4o-mini-tts. Cheapest. |
| `kokoro` | none | Offline and free, no key, no limits. Can't act from directions like the cloud engines, so the free path does the acting in post: audiobook pace, varied sentence pauses, the narrator voicing characters by blending toward them, optional breaths. |
| director | `ANTHROPIC_API_KEY` or `ant auth login` | Claude, adaptive thinking, structured output |

Optional: `NARRATOR_GEMINI_MODEL`, `NARRATOR_ELEVENLABS_MODEL`, `NARRATOR_ELEVENLABS_STABILITY`
(0 creative, 0.5 natural, 1 robust), `NARRATOR_BOOKS` (workspace folder).

### The free path (Kokoro, offline)

```bash
narrate cast my-book -e kokoro                 # narrator does every voice (blends), best-graded voices only
narrate cast my-book -e kokoro --style cast    # or: a separate voice per character
narrate render my-book -e kokoro --breaths     # soft breaths before longer phrases (optional)
```

- Full-precision model by default (`NARRATOR_KOKORO_MODEL=fp32|fp16|int8`). On CPU it is also the
  fastest: about 3.7x real time on 4 cores, so a 9-hour book takes about 2.5 hours. int8 is slower
  and sounds worse.
- About 150 words a minute, the audiobook norm. Pauses follow the punctuation and vary a little,
  so the rhythm doesn't tick like a metronome.
- "Mr." is read as "Mister" without a stop, and spaced ellipses as one trailing pause.
- Lexicon respellings ("shi-VAWN") are turned into phonemes, not spelled out letter by letter.

### Fixing what you hear

- **Mispronounced name:** `narrate lexicon my-book --add "Siobhan=shi-VAWN"`, then re-render.
  Only the lines with that word are re-synthesized.
- **Wrong voice:** `narrate cast my-book -e gemini --set "Mara=Kore"`
- **A line performed badly:** `narrate table my-book --chapter 3` to see it, change its direction
  with `narrate apply`, then re-render.
- **Crash or rate limit:** re-run the same command. Every finished line is cached.

## Workspace

```
books/<slug>/
  meta.json  chapters/  bible.json  scripts/  lexicon.json
  cache/        one wav per performed line
  audio/        chNNN.wav, chNNN.mp3, chNNN.timings.json
  player/       index.html (read-along player)
  <slug>.m4b
```

## Tests

```bash
pytest -q tests/     # 37 tests: every input format, text fidelity, mastering, player, m4b, engines (mocked APIs)
```
