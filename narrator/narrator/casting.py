"""Casting: give the narrator and every character a voice that fits, and keep it for the whole book.

Like a casting director: the narrator is cast first and gets the best storytelling voice; then
characters in order of how much they speak, each matched on gender, age and accent, and kept
distinct from the narrator and from each other. Minor characters may share voices. Your manual
choices (`narrate cast --set "Mara=Kore"`) are never overwritten.
"""
from __future__ import annotations

import re

NARRATOR_TAGS = {"warm", "smooth", "storyteller", "mature", "narration", "narrative", "calm", "soft", "gentle",
                 "deep", "rich", "audiobook", "even", "natural", "expressive"}
AGES = ["child", "teen", "young adult", "adult", "middle-aged", "elderly"]


def _norm_gender(g: str) -> str:
    g = (g or "").lower()
    if g.startswith(("f", "w", "girl")):
        return "female"
    if g.startswith(("m", "boy")) and not g.startswith("mid"):
        return "male"
    return "neutral" if g in ("neutral", "nonbinary", "non-binary") else "unknown"


def _age_idx(a: str) -> int:
    a = (a or "").lower()
    for i, name in enumerate(AGES):
        if name in a:
            return i
    if "old" in a or "senior" in a:
        return 5
    if "young" in a:
        return 2
    if "middle" in a:
        return 4
    return 3


def score(voice: dict, role: dict, narrator: bool = False) -> float:
    s = 0.0
    want_g, have_g = _norm_gender(role.get("gender")), _norm_gender(voice.get("gender"))
    if want_g in ("female", "male"):
        s += 4 if have_g == want_g else -8
    s -= abs(_age_idx(role.get("age")) - _age_idx(voice.get("age"))) * 0.6
    acc = (role.get("accent") or "").lower()
    if acc and voice.get("accent"):
        if acc.split()[0] in voice["accent"].lower() or voice["accent"].lower() in acc:
            s += 2.5
    words = set(re.findall(r"[a-z]+", (role.get("persona") or "").lower()))
    tags = set(voice.get("tags") or [])
    s += 0.8 * len(words & tags)
    if narrator:
        s += 1.2 * len(tags & NARRATOR_TAGS)
    # Voice quality matters more than a perfect description match: a low-grade voice sounds synthetic.
    if "quality" in voice:
        s += (2.0 if narrator else 1.2) * voice["quality"]
    return s


# How far the narrator's voice leans toward a character when "doing" them (narrator style).
TINT_SAME_GENDER = 0.30
TINT_OTHER_GENDER = 0.45


def cast(bible: dict, engine, overrides: dict[str, str] | None = None, recast: bool = False,
         style: str | None = None) -> dict:
    """style "cast": every character gets their own voice. style "narrator": one narrator performs everyone,
    leaning their voice toward a character voice (engines that can blend voices, e.g. Kokoro)."""
    voices = engine.voices()
    style = style or getattr(engine, "voice_style", "cast")
    if style == "narrator" and not hasattr(engine, "blend"):
        style = "cast"
    if not voices:
        raise SystemExit(f"No voices available from {engine.name}.")
    by_id = {v["id"]: v for v in voices}
    by_name = {v["name"].lower(): v for v in voices}
    eng = engine.name
    overrides = overrides or {}

    def valid(v: str) -> bool:
        return v in by_id or (hasattr(engine, "valid_voice") and engine.valid_voice(v))

    def resolve(v: str) -> str:
        if valid(v):
            return v
        if v.lower() in by_name:
            return by_name[v.lower()]["id"]
        raise SystemExit(f"Voice '{v}' not found for {eng}. See `narrate voices --engine {eng}`.")

    used: dict[str, int] = {}
    nar = bible["narrator"]
    nar.setdefault("voices", {})
    if "narrator" in overrides:
        nar["voices"][eng] = resolve(overrides["narrator"])
        nar.setdefault("locked", []).append(eng)
    elif recast or eng not in nar["voices"] or not valid(nar["voices"][eng]):
        if eng not in nar.get("locked", []) or recast:
            nar["voices"][eng] = max(voices, key=lambda v: score(v, nar, narrator=True))["id"]
    used[nar["voices"][eng]] = 99   # never give the narrator's voice to a character if avoidable

    chars = bible.get("characters", {})
    order = sorted(chars, key=lambda n: -chars[n].get("lines", 0))
    house_accent = nar.get("accent") or by_id[nar["voices"][eng]].get("accent", "")
    for name in order:
        c = chars[name]
        c.setdefault("voices", {})
        if name in overrides:
            c["voices"][eng] = resolve(overrides[name])
            c.setdefault("locked", []).append(eng)
        elif ((recast or style == "narrator") and eng not in c.get("locked", [])) or eng not in c["voices"] \
                or not valid(c["voices"][eng]):   # narrator style: always follow the current narrator voice
            if _norm_gender(c.get("gender")) not in ("female", "male"):
                # We don't know who this is: the narrator voices them, as in a solo reading. Never a
                # random voice that might be the wrong gender.
                c["voices"][eng] = nar["voices"][eng]
                continue
            role = dict(c, accent=c.get("accent") or house_accent)   # a cast shares the book's accent by default
            major = c.get("lines", 0) >= 3
            penalty = 6 if major else 2
            pool = voices
            if style == "narrator":    # colour only with decent voices; a bad voice drags the blend down
                pool = [v for v in voices if v.get("quality", 2) >= 1.6 and v["id"] != nar["voices"][eng]] or voices
            best = max(pool, key=lambda v: score(v, role) - penalty * used.get(v["id"], 0))
            if style == "narrator":
                nar_g = _norm_gender(by_id.get(nar["voices"][eng], {}).get("gender"))
                amount = TINT_SAME_GENDER if _norm_gender(c.get("gender")) == nar_g else TINT_OTHER_GENDER
                c["voices"][eng] = engine.blend(nar["voices"][eng], best["id"], amount)
                used[best["id"]] = used.get(best["id"], 0) + 1
                continue
            c["voices"][eng] = best["id"]
        used[c["voices"][eng]] = used.get(c["voices"][eng], 0) + 1
    return bible


def voice_for(bible: dict, speaker: str, engine_name: str) -> tuple[str, str]:
    """(voice id, persona text) for a speaker."""
    if speaker == "narrator" or speaker not in bible.get("characters", {}):
        role = bible["narrator"]
    else:
        role = bible["characters"][speaker]
    vid = role.get("voices", {}).get(engine_name) or bible["narrator"].get("voices", {}).get(engine_name)
    if not vid:
        raise SystemExit(f"No {engine_name} voice cast for '{speaker}'. Run `narrate cast <book> --engine {engine_name}`.")
    bits = [x for x in (role.get("gender") if role.get("gender") not in ("unknown", "") else "",
                        role.get("age"), role.get("accent")) if x]
    persona = role.get("persona") or ""
    if bits:
        persona = f"{', '.join(bits)}. {persona}".strip()
    return vid, persona
