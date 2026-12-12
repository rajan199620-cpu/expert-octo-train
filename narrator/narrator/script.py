"""The performance script: what a director hands a narrator.

A chapter script is a list of segments, each one a stretch of the book's exact words with
who says it and how:

    {"para": 12, "speaker": "Mara", "text": "“You came back.”",
     "direction": "barely above a whisper; relief she is trying to hide",
     "cue": "whispers", "pause_after": 0.0}

- para          index of the source paragraph (the read-along uses it)
- speaker       "narrator" or a character name from the bible
- text          the book's words, verbatim. Never paraphrased: checked by fidelity_check()
- direction     an actable note: intent, emotion, energy, pace
- cue           optional short audio tag for engines that take them (ElevenLabs v3): "whispers", "sighs"
- pause_after   seconds of silence after this segment for a dramatic beat; 0 = let the engine decide
"""
from __future__ import annotations

import difflib
import re
from collections import Counter, defaultdict

from .project import SCENE_BREAK
from .textclean import norm_for_compare

MAX_PAUSE = 4.0

SEGMENT_SCHEMA = {
    "type": "object",
    "properties": {
        "para": {"type": "integer"},
        "speaker": {"type": "string"},
        "text": {"type": "string"},
        "direction": {"type": "string"},
        "cue": {"type": "string"},
        "pause_after": {"type": "number"},
    },
    "required": ["para", "speaker", "text", "direction", "cue", "pause_after"],
    "additionalProperties": False,
}


def clean_segment(s: dict) -> dict:
    out = {
        "para": int(s.get("para", 0)),
        "speaker": (s.get("speaker") or "narrator").strip() or "narrator",
        "text": (s.get("text") or "").strip(),
        "direction": (s.get("direction") or "").strip(),
        "cue": re.sub(r"[\[\]]", "", (s.get("cue") or "")).strip(),
        "pause_after": 0.0,
    }
    try:
        out["pause_after"] = max(0.0, min(MAX_PAUSE, float(s.get("pause_after") or 0)))
    except (TypeError, ValueError):
        pass
    if out["speaker"].lower() in ("narrator", "narration", "the narrator"):
        out["speaker"] = "narrator"
    return out


def fidelity_check(chapter: dict, segments: list[dict]) -> dict:
    """Did the script keep every word of every paragraph, in order, exactly once?

    Returns {"ok": bool, "bad_paras": [i...], "missing_paras": [...], "coverage": float}.
    """
    paras = chapter["paragraphs"]
    by_para: dict[int, list[str]] = defaultdict(list)
    for s in segments:
        by_para[s["para"]].append(s["text"])
    bad, missing = [], []
    total = got = 0
    for i, p in enumerate(paras):
        if p == SCENE_BREAK:
            continue
        want = norm_for_compare(p)
        have = norm_for_compare("".join(by_para.get(i, [])))
        total += len(want)
        if not have:
            missing.append(i)
        elif have != want:
            bad.append(i)
            got += int(len(want) * difflib.SequenceMatcher(None, want, have, autojunk=False).ratio())
        else:
            got += len(want)
    extra = sorted(k for k in by_para if k >= len(paras) or k < 0 or paras[k] == SCENE_BREAK)
    order_ok = all(a["para"] <= b["para"] for a, b in zip(segments, segments[1:]))
    return {
        "ok": not bad and not missing and not extra and order_ok,
        "bad_paras": bad, "missing_paras": missing, "extra_paras": extra, "order_ok": order_ok,
        "coverage": (got / total) if total else 1.0,
    }


def repair(chapter: dict, segments: list[dict], bible: dict) -> tuple[list[dict], dict]:
    """Keep every paragraph the director got right; re-segment the rest with the rule-based
    director so no words are ever lost, added or reordered."""
    report = fidelity_check(chapter, segments)
    if report["ok"]:
        return segments, report
    broken = set(report["bad_paras"]) | set(report["missing_paras"])
    good_by_para: dict[int, list[dict]] = defaultdict(list)
    for s in segments:
        if 0 <= s["para"] < len(chapter["paragraphs"]) and s["para"] not in broken \
                and chapter["paragraphs"][s["para"]] != SCENE_BREAK:
            good_by_para[s["para"]].append(s)
    fallback = HeuristicDirector(bible).direct_chapter(chapter)
    fb_by_para: dict[int, list[dict]] = defaultdict(list)
    for s in fallback:
        fb_by_para[s["para"]].append(s)
    fixed: list[dict] = []
    for i, p in enumerate(chapter["paragraphs"]):
        if p == SCENE_BREAK:
            continue
        fixed.extend(fb_by_para[i] if i in broken else good_by_para[i])
    report["repaired_paras"] = sorted(broken)
    return fixed, report


# ---------------------------------------------------------------------------
# Rule-based director: works offline with no AI. Used as the free fallback and to
# repair any paragraph an AI director mangled.
# ---------------------------------------------------------------------------

SPEECH_VERBS = {
    "whisper": ("whispering, hushed and close to the ear", "whispers"),
    "murmur": ("murmuring, soft and low", "softly"),
    "breathe": ("breathed out, barely voiced", "whispers"),
    "mutter": ("muttering under the breath", "muttering"),
    "mumble": ("mumbling, half to themself", "muttering"),
    "shout": ("shouting, loud and raw", "shouting"),
    "yell": ("yelling, at full volume", "shouting"),
    "scream": ("screaming, frantic", "shouting"),
    "roar": ("roaring with fury", "shouting"),
    "bellow": ("bellowing", "shouting"),
    "cry": ("crying out, emotional", "emotional"),
    "sob": ("through sobs, voice breaking", "crying"),
    "snap": ("snapping, sharp and irritated", "annoyed"),
    "snarl": ("snarling, menacing", "angry"),
    "growl": ("growling, low and dangerous", "angry"),
    "hiss": ("hissing through clenched teeth", "angry"),
    "laugh": ("laughing as the words come out", "laughs"),
    "chuckle": ("with a warm chuckle", "chuckles"),
    "giggle": ("giggling", "giggles"),
    "sigh": ("with a tired sigh", "sighs"),
    "groan": ("groaning", "groans"),
    "gasp": ("gasping, shocked", "gasps"),
    "stammer": ("stammering, nervous", "nervous"),
    "stutter": ("stuttering, nervous", "nervous"),
    "plead": ("pleading, desperate", "pleading"),
    "beg": ("begging, desperate", "pleading"),
    "tease": ("teasing, playful", "playfully"),
    "joke": ("joking, light", "playfully"),
    "demand": ("demanding, forceful", "firm"),
    "insist": ("insisting, firm", "firm"),
    "warn": ("warning, serious", "serious"),
    "ask": ("asking", ""),
    "wonder": ("wondering aloud, thoughtful", "thoughtful"),
    "reply": ("", ""), "answer": ("", ""), "say": ("", ""), "tell": ("", ""), "add": ("", ""),
    "continue": ("", ""), "call": ("calling out, projecting", ""), "admit": ("admitting, reluctant", ""),
    "agree": ("agreeing", ""), "explain": ("explaining, patient", ""), "announce": ("announcing", ""),
    "repeat": ("repeating, with emphasis", ""), "protest": ("protesting", ""), "exclaim": ("exclaiming", "excited"),
    "interrupt": ("cutting in", ""), "offer": ("offering, gentle", ""), "promise": ("promising, sincere", ""),
}
ADVERBS = {
    "softly": "softly", "quietly": "quietly", "gently": "gently", "coldly": "coldly", "angrily": "angrily",
    "sadly": "sadly", "bitterly": "bitterly", "sharply": "sharply", "nervously": "nervously",
    "cheerfully": "cheerfully", "dryly": "dryly", "drily": "dryly", "flatly": "flatly", "quickly": "quickly",
    "slowly": "slowly", "firmly": "firmly", "tenderly": "tenderly", "wearily": "wearily", "sarcastically": "sarcastically",
    "hoarsely": "hoarsely", "breathlessly": "breathlessly", "calmly": "calmly", "impatiently": "impatiently",
    "warmly": "warmly", "icily": "icily", "eagerly": "eagerly", "anxiously": "anxiously", "brightly": "brightly",
}
_VERB_FORMS = "|".join(sorted({f"{v}s|{v}ed|{v}d|{v}es|{v}" for v in SPEECH_VERBS} | {
    "said", "says", "told", "cried", "replied", "asked", "added", "began", "went on", "called", "breathed",
    "snapped", "sobbed", "stammered", "begged", "laughed", "sighed", "gasped", "muttered", "whispered"}, key=len, reverse=True))
NOT_NAMES = {
    "I", "He", "She", "It", "They", "We", "You", "His", "Her", "Their", "The", "A", "An", "But", "And", "Then",
    "When", "What", "Why", "How", "Who", "Where", "Yes", "No", "Oh", "Well", "Now", "There", "This", "That",
    "My", "Your", "Our", "Its", "If", "So", "Not", "All", "Just", "Mr", "Mrs", "Ms", "Dr", "Sir", "Lady", "Lord",
    "God", "OK", "Okay", "Please", "Thank", "Good", "Come", "Look", "Wait", "Stop", "Don't", "Do", "Is", "Are",
}
NAME = r"((?:Mr\.|Mrs\.|Ms\.|Dr\.|Miss|Sir|Lady|Lord|Captain|Aunt|Uncle|Father|Mother)\s+[A-Z][\w'-]+|[A-Z][\w'-]+(?:\s[A-Z][\w'-]+)?)"
TAG_AFTER = re.compile(rf"^[\s,.;:—–-]*(?:{NAME}\s+(?:{_VERB_FORMS})\b|(?:{_VERB_FORMS})\s+{NAME}|(he|she|they|I)\s+(?:{_VERB_FORMS})\b)")
TAG_BEFORE = re.compile(rf"(?:{NAME}|\b(he|she|they|I))\s+(?:{_VERB_FORMS})\b[^.!?]*[,:]?\s*$")
HONORIFIC_WORD = r"^(Mr\.|Mrs\.|Ms\.|Dr\.|Miss|Sir|Lady|Lord|Captain|Aunt|Uncle|Father|Mother)$"
FEMALE = {"she", "her", "hers", "herself"}
MALE = {"he", "him", "his", "himself"}
FEMALE_HONORIFIC = re.compile(r"^(Mrs\.|Ms\.|Miss|Lady|Aunt|Mother|Queen|Princess|Sister|Madam)")
MALE_HONORIFIC = re.compile(r"^(Mr\.|Sir|Lord|Uncle|Father|King|Prince|Brother|Captain)")


def detect_quote_style(paragraphs: list[str]) -> tuple[str, str]:
    text = " ".join(paragraphs[:400])
    if text.count("“") >= 2:
        return "“", "”"
    singles = len(re.findall(r"(^|\s)‘", text))
    if singles >= 3:
        return "‘", "’"
    return '"', '"'


def split_quotes(p: str, qo: str, qc: str) -> list[tuple[str, bool]]:
    """Split a paragraph into (text, is_dialogue) pieces, keeping the quote marks with the dialogue."""
    pieces: list[tuple[str, bool]] = []
    i, n = 0, len(p)
    buf = ""
    while i < n:
        ch = p[i]
        opening = ch == qo and (qo != qc or not buf.endswith("\\")) and (
            qo != "‘" or i == 0 or not p[i - 1].isalnum())
        if opening:
            if qo == qc:
                j = p.find(qc, i + 1)
            else:
                j = i + 1
                while True:
                    j = p.find(qc, j)
                    if j == -1 or qc != "’" or j + 1 >= n or not p[j + 1].isalpha():
                        break
                    j += 1  # apostrophe inside a word ("don’t"), keep looking
            if j == -1:
                j = n - 1  # unclosed quote: dialogue runs to paragraph end (multi-paragraph speech)
            if buf.strip():
                pieces.append((buf, False))
            buf = ""
            pieces.append((p[i: j + 1], True))
            i = j + 1
            continue
        buf += ch
        i += 1
    if buf.strip():
        pieces.append((buf, False))
    return pieces


class HeuristicDirector:
    def __init__(self, bible: dict):
        self.bible = bible
        self.genders: dict[str, str] = {k: v.get("gender", "unknown") for k, v in bible.get("characters", {}).items()}
        self.recent: list[str] = []      # recent speakers, newest last
        self.counts: Counter = Counter()
        self.vocab: set[str] = set()

    def _canonical(self, name: str) -> str:
        """One person, one name: "Dorian", "Gray" and "Mr. Gray" all become "Dorian Gray" when that is
        the only full name containing them; "Lord Henry" stays itself (an honorific + name is complete)."""
        name = re.sub(r"[’']s$", "", name.strip())
        for known, info in self.bible.get("characters", {}).items():
            if name == known or name in info.get("aliases", []):
                return known
        full = getattr(self, "full_names", None)
        if full:
            core = [w for w in name.split() if not re.match(HONORIFIC_WORD, w)]
            if name in full:
                return name
            cands = [f for f in full if core and all(w in f.split() for w in core) and f != name]
            if len(cands) == 1:
                return cands[0]
            if len(cands) > 1:
                return max(cands, key=lambda f: full[f])
            return name
        for known in list(self.genders):
            if name.split()[-1] == known.split()[-1] and len(name.split()[-1]) > 2:
                return known
        return name

    def _learn_gender(self, name: str, context: str) -> None:
        if self.genders.get(name, "unknown") not in ("unknown", "", None):
            return
        if FEMALE_HONORIFIC.match(name):
            self.genders[name] = "female"; return
        if MALE_HONORIFIC.match(name):
            self.genders[name] = "male"; return
        after = context.split(name, 1)[-1][:160].lower()
        words = re.findall(r"[a-z]+", after)
        f = sum(w in FEMALE for w in words[:25]); m = sum(w in MALE for w in words[:25])
        if f > m:
            self.genders[name] = "female"
        elif m > f:
            self.genders[name] = "male"

    def _by_pronoun(self, pron: str) -> str:
        pron = pron.lower()
        if pron == "i":
            return self.bible.get("first_person") or "narrator"
        want = "female" if pron == "she" else "male" if pron == "he" else None
        for name in reversed(self.recent[-6:]):
            if want is None or self.genders.get(name) == want:
                return name
        return "Unknown woman" if want == "female" else "Unknown man" if want == "male" else "unknown"

    def _attrib(self, narr_after: str, narr_before: str, whole: str) -> tuple[str | None, str, str]:
        """Find who speaks and how, from the tag next to a quote."""
        for src, rx in ((narr_after, TAG_AFTER), (narr_before, TAG_BEFORE)):
            if not src:
                continue
            m = rx.search(src)
            if not m:
                continue
            name = next((g for g in m.groups()[:-1] if g), None)
            pron = m.groups()[-1]
            speaker = None
            if name and self._is_name(name):
                speaker = self._canonical(name)
                self._learn_gender(speaker, whole)
            elif pron:
                speaker = self._by_pronoun(pron)
            direction, cue = "", ""
            seg = m.group(0).lower()
            for verb, (d, c) in SPEECH_VERBS.items():
                if re.search(rf"\b{verb}", seg):
                    direction, cue = d, c
                    break
            adv = re.search(r"\b(" + "|".join(ADVERBS) + r")\b", src[: m.end() + 30].lower())
            if adv:
                direction = (direction + ", " if direction else "") + ADVERBS[adv.group(1)]
            if speaker:
                return speaker, direction, cue
        return None, "", ""

    def _line_direction(self, text: str, base: str) -> str:
        bits = [base] if base else []
        core = text.strip("“”\"‘’ ")
        if core.endswith("?") and "ask" not in base:
            bits.append("a real question")
        if core.endswith("!") and not base:
            bits.append("with heightened energy")
        if "…" in core or "..." in core:
            bits.append("hesitant, letting the pauses breathe")
        if core.endswith(("—", "–", "-")):
            bits.append("cut off abruptly")
        if not bits:
            bits.append("natural and conversational, in character")
        return "; ".join(bits)

    def learn_vocabulary(self, paras: list[str]) -> None:
        """Which capitalised words are names? A name never appears in lower case, and either shows up
        mid-sentence or more than once. ("Almost." starts a sentence but "almost" also appears: not a name.)"""
        text = " ".join(paras)
        lower = set(re.findall(r"\b[a-z][\w'-]*", text))
        caps = Counter(re.findall(r"\b[A-Z][\w'-]+", text))
        mid = set(re.findall(r"(?<=[a-z,;] )[A-Z][\w'-]+", text))
        self.vocab = {w for w, k in caps.items()
                      if w.lower() not in lower and w not in NOT_NAMES and (w in mid or k >= 2)}
        self.vocab |= {n.split()[-1] for n in self.bible.get("characters", {})}

    def _is_name(self, name: str) -> bool:
        if re.match(r"(Mr\.|Mrs\.|Ms\.|Dr\.|Miss|Sir|Lady|Lord|Captain|Aunt|Uncle|Father|Mother)\s+[A-Z]", name):
            return True
        first = name.split()[0]
        if first in NOT_NAMES:
            return False
        return all(w.rstrip("’'s") in self.vocab or w in self.vocab for w in name.split())

    def learn_genders(self, paras: list[str]) -> None:
        """Before directing: who is he and who is she? Count pronouns in the narration after each name
        (quoted speech removed, so "He says he's sorry" in Mara's mouth does not make Mara male)."""
        votes: dict[str, Counter] = defaultdict(Counter)
        for p in paras:
            narr = re.sub(r"“[^”]*”|\"[^\"]*\"", " | ", p)      # quoted speech removed
            for m in re.finditer(NAME, narr):
                name = m.group(1)
                if not self._is_name(name) or narr[m.end(): m.end() + 2] in ("’s", "'s"):
                    continue                                  # possessive: pronouns after it are someone else
                name = self._canonical(name)
                after = narr[m.end():]
                stop = [k.end() for k in re.finditer(r"[.!?…]\s", after)]
                window = after[: stop[1] if len(stop) > 1 else len(after)].split("|")[0]   # rest of sentence + next
                for w in re.findall(r"[a-z]+", window.lower()):
                    if w in FEMALE:
                        votes[name]["female"] += 1; break
                    if w in MALE:
                        votes[name]["male"] += 1; break
        for name, v in votes.items():
            if self.genders.get(name, "unknown") not in ("unknown", "", None):
                continue
            if FEMALE_HONORIFIC.match(name):
                self.genders[name] = "female"
            elif MALE_HONORIFIC.match(name):
                self.genders[name] = "male"
            elif v["female"] > v["male"]:
                self.genders[name] = "female"
            elif v["male"] > v["female"]:
                self.genders[name] = "male"

    def _named_in(self, text: str) -> list[str]:
        named = [n for n in re.findall(NAME, text) if self._is_name(n)]
        out = list(dict.fromkeys(self._canonical(n) for n in named))
        seen = getattr(self, "speakers_seen", None)
        return [n for n in out if n in seen] if seen else out

    def prelearn(self, chapters: list[dict]) -> None:
        """Learn names and genders from the whole book before directing chapter one."""
        allp = [p for c in chapters for p in c["paragraphs"]]
        self.learn_vocabulary(allp)
        self.book_vocab = set(self.vocab)
        # Full names: multi-word names (or honorific + name) seen at least twice in the book.
        counts: Counter = Counter()
        for p in allp:
            for m in re.finditer(NAME, p):
                n = re.sub(r"[’']s$", "", m.group(1))
                if len(n.split()) > 1 and self._is_name(n):
                    counts[n] += 1
        self.full_names = {n: k for n, k in counts.items() if k >= 2}
        # Who ever speaks? Only names seen with a speech verb ("said Lord Henry", "Basil answered") can be
        # credited with untagged lines; place names and other proper nouns never speak.
        self.speakers_seen = set()
        for p in allp:
            for piece, is_dlg in split_quotes(p, *detect_quote_style(allp[:400])):
                if is_dlg:
                    continue
                for rx in (TAG_AFTER, TAG_BEFORE):
                    m = rx.search(piece)
                    if m:
                        n = next((g for g in m.groups()[:-1] if g), None)
                        if n and self._is_name(n):
                            self.speakers_seen.add(self._canonical(n))
        self.learn_genders(allp)

    def direct_chapter(self, chapter: dict) -> list[dict]:
        paras = chapter["paragraphs"]
        qo, qc = detect_quote_style(paras)
        self.recent = []
        if getattr(self, "book_vocab", None):
            self.vocab = set(self.book_vocab)     # names are decided at book level (a word capitalised
        else:                                     # only at sentence starts in one chapter is not a name)
            self.learn_vocabulary(paras)
        self.learn_genders(paras)
        mentioned: list[str] = []      # characters named in recent narration, newest last
        segs: list[dict] = []
        last_speakers: list[str] = []   # speakers of recent dialogue paragraphs, for alternation
        for i, p in enumerate(paras):
            if p == SCENE_BREAK:
                last_speakers = []
                continue
            pieces = split_quotes(p, qo, qc)
            has_dialogue = any(d for _, d in pieces)
            para_speaker = None
            for k, (text, is_dlg) in enumerate(pieces):
                if not is_dlg:
                    t = text.strip()
                    if not t:
                        continue
                    short_end = len(t) < 90 and (i + 1 < len(paras) and paras[i + 1] == SCENE_BREAK)
                    segs.append({"para": i, "speaker": "narrator", "text": t,
                                 "direction": "unhurried, engaged storytelling; follow the mood of the scene"
                                 if not short_end else "let this line land; slower, quieter",
                                 "cue": "", "pause_after": 1.0 if short_end else 0.0})
                    continue
                before = "".join(t for t, d in pieces[:k] if not d)[-160:]
                after = pieces[k + 1][0] if k + 1 < len(pieces) and not pieces[k + 1][1] else ""
                speaker, how, cue = self._attrib(after, before, p)
                if not speaker and para_speaker:
                    speaker = para_speaker
                narr = " ".join(t for t, d in pieces if not d)
                if not speaker:
                    # Action beat: one character named in this paragraph's narration ("Mara turned. “...”").
                    named = self._named_in(narr)
                    if len(named) == 1:
                        speaker = named[0]
                if not speaker:
                    # Action beat led by a pronoun ("Her voice caught.", "He shook his head.").
                    m = re.search(r"(?:^|[.!?…]\s+|[”\"’]\s*)(She|He|Her|His)\b", narr)
                    if m:
                        pron = {"Her": "she", "His": "he"}.get(m.group(1), m.group(1).lower())
                        guess = self._by_pronoun(pron)
                        if not guess.startswith("Unknown"):
                            speaker = guess
                if not speaker and len(last_speakers) >= 2 and last_speakers[-1] != last_speakers[-2]:
                    speaker = last_speakers[-2]   # A/B conversation alternates
                if not speaker and last_speakers:
                    # Two-person scene where only one has spoken yet: the other recently named character.
                    others = [n for n in reversed(mentioned[-8:]) if n != last_speakers[-1]]
                    if others:
                        speaker = others[0]
                if not speaker:
                    m = re.search(r"\b(she|he)\b", narr, re.I)
                    speaker = self._by_pronoun(m.group(1)) if m else "unknown"
                speaker = speaker or "unknown"
                para_speaker = speaker
                if speaker not in ("unknown", "narrator"):
                    self.recent.append(speaker)
                self.counts[speaker] += 1
                segs.append({"para": i, "speaker": speaker, "text": text.strip(),
                             "direction": self._line_direction(text, how), "cue": cue, "pause_after": 0.0})
            narr_all = " ".join(t for t, d in pieces if not d)
            mentioned.extend(self._named_in(narr_all))
            if para_speaker and self.genders.get(para_speaker, "unknown") in ("unknown", "", None) \
                    and not self._named_in(narr_all):
                m = re.search(r"(?:^|[.!?…]\s+)\s*(She|He)\b", narr_all.strip())
                if m and not para_speaker.startswith("Unknown") and para_speaker not in ("unknown", "narrator"):
                    self.genders[para_speaker] = "female" if m.group(1) == "She" else "male"
            if has_dialogue and para_speaker:
                last_speakers.append(para_speaker)
            elif not has_dialogue and len(p) > 200:
                last_speakers = []
        return [clean_segment(s) for s in segs]

    def bible_updates(self) -> dict:
        """Characters discovered while directing, for casting."""
        chars = {}
        for name, n in self.counts.items():
            if name in ("narrator",):
                continue
            g = self.genders.get(name, "unknown")
            if name == "Unknown woman":
                g = "female"
            elif name == "Unknown man":
                g = "male"
            chars[name] = {"gender": g or "unknown", "age": "adult", "accent": "", "persona": "", "lines": n}
        return chars
