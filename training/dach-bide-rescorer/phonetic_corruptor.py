"""Phone-Attentive German ASR & Case Confusion Generator (P-ELECTRA Training Signal).

Corrupts clean German sentences from our license-audited DACH shards with realistic Parakeet-TDT
spoken assimilations, dative/accusative case errors, homophones, and noun-capitalization slips,
returning `(corrupted_text, word_level_authentic_mask)` for single-pass discriminator training.
"""

from __future__ import annotations

import random
import re

TOKEN_SPLIT_RE = re.compile(r"([A-Za-zÄÖÜäöüß]+(?:-[A-Za-zÄÖÜäöüß]+)?|[^A-Za-zÄÖÜäöüß]+)")

# Realistic German spoken ASR confusion sets (bidirectional acoustic & case neighbors).
GERMAN_ASR_CONFUSIONS: dict[str, tuple[str, ...]] = {
    "dir": ("ihr", "wir", "dich"),
    "ihr": ("dir", "wir"),
    "mir": ("mich", "wir", "dir"),
    "mich": ("mir", "dich"),
    "dich": ("dir", "mich"),
    "den": ("dem", "denn"),
    "dem": ("den", "denn"),
    "denn": ("den", "dem"),
    "ihn": ("ihm", "in"),
    "ihm": ("ihn", "im"),
    "im": ("ihm", "in"),
    "in": ("ihn", "im"),
    "ein": ("einen", "einem"),
    "einen": ("ein", "einem"),
    "einem": ("ein", "einen"),
    "das": ("dass",),
    "dass": ("das",),
    "seit": ("seid",),
    "seid": ("seit",),
    "wieder": ("wider",),
    "wider": ("wieder",),
    "ist": ("isst",),
    "isst": ("ist",),
    "viel": ("fiel",),
    "fiel": ("viel",),
    "war": ("wahr",),
    "wahr": ("war",),
    "wenn": ("wen",),
    "wen": ("wenn",),
    "man": ("Mann",),
    "mann": ("man",),
    "mehr": ("Meer",),
    "meer": ("mehr",),
    "tot": ("Tod",),
    "tod": ("tot",),
    "weise": ("Waise",),
    "rad": ("Rat",),
    "rat": ("Rad",),
    "seite": ("Saite",),
    "lied": ("Lid",),
}

SUFFIX_CONFUSIONS: tuple[tuple[str, str], ...] = (
    ("en", "em"),
    ("em", "en"),
    ("er", "e"),
    ("es", "en"),
    ("ß", "ss"),
    ("ä", "e"),
    ("äu", "eu"),
)


def corrupt_german_sentence(
    clean_text: str,
    rng: random.Random,
    corruption_prob: float = 0.24,
) -> tuple[str, list[tuple[str, bool]]]:
    """Return `(corrupted_text, [(span_text, is_authentic), ...])`.

    Non-word whitespace/punctuation spans always carry `is_authentic=True`.
    Corrupted word spans carry `is_authentic=False` (target label 0.0 for P-ELECTRA BCE loss).
    """
    pieces = TOKEN_SPLIT_RE.findall(clean_text)
    if not pieces:
        return clean_text, []

    annotated: list[tuple[str, bool]] = []
    word_idx = 0
    for piece in pieces:
        if not piece[0].isalpha():
            annotated.append((piece, True))
            continue

        at_start = word_idx == 0
        word_idx += 1
        low = piece.lower()

        if rng.random() > corruption_prob:
            annotated.append((piece, True))
            continue

        # 1. Targeted German acoustic/case confusion swap (highest priority, 65% weight when eligible).
        alts = GERMAN_ASR_CONFUSIONS.get(low)
        if alts and rng.random() < 0.75:
            chosen = rng.choice(alts)
            if at_start and chosen[0].islower():
                chosen = chosen[0].upper() + chosen[1:]
            if chosen != piece:
                annotated.append((chosen, False))
                continue

        # 2. Mid-sentence noun lowercasing or verb uppercasing ("18 Uhr Abfahrt" -> "18 Uhr abfahrt").
        if not at_start and len(piece) >= 4 and rng.random() < 0.55:
            flipped = piece.lower() if piece[0].isupper() else (piece[0].upper() + piece[1:])
            if flipped != piece:
                annotated.append((flipped, False))
                continue

        # 3. Inflectional suffix / umlaut / Eszett phonetic corruption ("deinen" -> "deinem", "großen" -> "grossen").
        mutated = None
        for src_suf, dst_suf in SUFFIX_CONFUSIONS:
            if len(low) >= 5 and low.endswith(src_suf):
                stem = piece[: len(piece) - len(src_suf)]
                mutated = stem + dst_suf
                break
        if mutated and mutated != piece:
            annotated.append((mutated, False))
        else:
            annotated.append((piece, True))

    rebuilt = "".join(p for p, _ in annotated)
    return rebuilt, annotated
