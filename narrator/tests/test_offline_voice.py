"""The free offline voice: pacing, pronunciation and casting rules that keep it from sounding mechanical."""
from __future__ import annotations

import numpy as np

from narrator import master
from narrator.casting import cast
from narrator.engines.kokoro_engine import (BASE_SPEED, KokoroEngine, parse_voice, sentence_pause,
                                            split_sentences)
from narrator.engines.base import Line
from narrator.textclean import spoken_text


def test_titles_and_old_typesetting_are_not_read_as_sentence_ends():
    assert spoken_text("“Mr. Dorian Gray? Who is he?”", {}) == "“Mister Dorian Gray? Who is he?”"
    assert spoken_text("Mrs. Vane and Dr. Smith &c.", {}) == "Missus Vane and Doctor Smith et cetera"
    assert spoken_text("if he is rich . . .", {}) == "if he is rich…"
    assert spoken_text("Of course.... I knew", {}) == "Of course… I knew"


def test_sentences_split_naturally():
    assert split_sentences("He came in. She left! Did he? “Yes.” Then—silence.") == \
        ["He came in.", "She left!", "Did he?", "“Yes.”", "Then—silence."]
    assert split_sentences("A play by J. M. Barrie opened. It ran.") == ["A play by J. M. Barrie opened.", "It ran."]


def test_sentence_pauses_vary_and_follow_punctuation():
    rng = np.random.default_rng(1)
    full = [sentence_pause("He went home.", rng) for _ in range(50)]
    trail = [sentence_pause("If only…", rng) for _ in range(50)]
    assert 0.25 < np.mean(full) < 0.55 and np.std(full) > 0.01        # human, not a metronome
    assert np.mean(trail) > np.mean(full)                              # a trailing thought lingers


def test_pace_is_audiobook_pace():
    e = KokoroEngine()
    plain = e.speed_for(Line(text="x", voice="bm_george", direction="warm, unhurried storytelling"))
    hushed = e.speed_for(Line(text="x", voice="bm_george", direction="slow, a near whisper"))
    urgent = e.speed_for(Line(text="x", voice="bm_george", direction="urgent, frantic"))
    assert 0.8 <= BASE_SPEED <= 0.92 and hushed < plain < urgent


def test_voice_blends():
    assert parse_voice("bm_george") == [("bm_george", 1.0)]
    assert parse_voice("bm_george:0.7+am_puck:0.3") == [("bm_george", 0.7), ("am_puck", 0.3)]
    e = KokoroEngine()
    assert e.valid_voice("bm_george:0.7+am_puck:0.3") and not e.valid_voice("bm_george:0.7+nobody:0.3")
    assert e.blend("bm_george", "am_puck", 0.3) == "bm_george:0.70+am_puck:0.30"


def test_casting_prefers_good_voices_and_narrator_performs_everyone():
    bible = {"narrator": {"gender": "male", "age": "adult", "accent": "british", "persona": "warm storyteller"},
             "characters": {"Basil": {"gender": "male", "age": "adult", "lines": 50},
                            "Sibyl": {"gender": "female", "age": "young adult", "lines": 30},
                            "Someone": {"gender": "unknown", "lines": 2}}}
    e = KokoroEngine()
    grades = {v["id"]: v["grade"] for v in e.voices()}
    b = cast(bible, e)
    nar = b["narrator"]["voices"]["kokoro"]
    assert grades[nar] in ("C", "C+", "B-", "A-", "A")                  # never a D voice for the narrator
    for name in ("Basil", "Sibyl"):
        parts = parse_voice(b["characters"][name]["voices"]["kokoro"])
        assert parts[0][0] == nar and parts[0][1] > 0.5                  # mostly the narrator
        assert grades[parts[1][0]] not in ("D", "D+", "D-", "F", "F+")   # coloured only by decent voices
    assert parse_voice(b["characters"]["Sibyl"]["voices"]["kokoro"])[1][1] > \
        parse_voice(b["characters"]["Basil"]["voices"]["kokoro"])[1][1]  # leans further for the other gender
    assert b["characters"]["Someone"]["voices"]["kokoro"] == nar
    full = cast({**bible, "characters": {k: dict(v, voices={}) for k, v in bible["characters"].items()}}, e,
                style="cast", recast=True)
    assert "+" not in full["characters"]["Basil"]["voices"]["kokoro"]


def test_breaths_are_soft_short_and_fit_the_pause():
    b = master.breath(42, -41.0)
    rms = 20 * np.log10(np.sqrt(np.mean(b ** 2)))
    assert 0.25 < len(b) / master.SR < 0.5 and -43 < rms < -39
    speech = (0.1 * np.sin(np.arange(master.SR) / 3)).astype(np.float32)
    out, spans = master.assemble([(speech, 0.7, None), (speech, 0.0, b)], tone_db=-120)
    gap = out[int(spans[0][1] * master.SR): int(spans[1][0] * master.SR)]
    assert np.abs(gap).max() > 0.001                                    # the breath is in the gap
    assert np.abs(gap[-int(0.08 * master.SR):]).max() < 1e-6            # and ends before the words
