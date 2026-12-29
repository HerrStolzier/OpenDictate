#!/usr/bin/env python3
"""Build OpenDictate's shared German/DACH + English Unicode CLDR Emoji & Skin-Tone catalog.

Combines:
- Unicode `emoji-test.txt` (Unicode License v3) for canonical ordering, 8 standard groups,
  and automatic grouping of Fitzpatrick skin-tone variants (`U+1F3FB..U+1F3FF`) under their base emoji.
- Official Unicode CLDR `de.xml`, `de_derived.xml`, `de_CH.xml`, and `en.xml` annotations
  (Unicode License v3) for localized German names (`tts`) and 18,000+ search keywords.
- Curated DACH everyday/slang aliases (MIT, authored for OpenDictate: `bussi`, `oida`, `prost`,
  `feierabend`, `schnitzel`, `brezn`, `velo`, `cringe`, `digga`, `geil`, etc.).

Outputs deterministic gzip TSV (`ios/Keyboard/emoji-cldr-de.tsv.gz`) shared by Android & iOS:
`<category_0_to_7>\t<base_emoji>\t<de_tts_name>\t<kw1|kw2|...>\t<variant1,variant2,...>`
"""

from __future__ import annotations

import argparse
import gzip
import io
import json
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

SKIN_TONE_RE = re.compile(r"[\U0001F3FB-\U0001F3FF]")
VS16 = "\ufe0f"

# Map official Unicode `emoji-test.txt` group names to OpenDictate's 8 compact tabs (0..7).
GROUP_TO_CATEGORY: dict[str, int] = {
    "Smileys & Emotion": 0,
    "People & Body": 0,
    "Animals & Nature": 1,
    "Food & Drink": 2,
    "Activities": 3,
    "Travel & Places": 4,
    "Objects": 5,
    "Symbols": 6,
    "Flags": 7,
}

# Everyday DACH chat/slang/regional aliases (MIT) layered on top of CLDR.
DACH_EXTRA_ALIASES: dict[str, list[str]] = {
    "😂": ["lol", "haha", "totlachen", "tränen lachen"],
    "🤣": ["rofl", "lmao", "lachkick"],
    "🙄": ["augenrollen", "genervt", "cringe", "echt jetzt"],
    "🤦": ["facepalm", "kopfklatsch", "peinlich"],
    "🤷": ["schulterzucken", "keine ahnung", "egal", "ka"],
    "🙏": ["danke", "bitte", "beten", "merci", "dankeschön"],
    "👍": ["daumen", "daumen hoch", "top", "passt", "ok", "okay", "super", "stabil"],
    "🤞": ["daumen drücken", "viel glück", "hoffentlich", "finger kreuzen"],
    "😘": ["bussi", "kuss", "küsschen", "schmatz"],
    "🥰": ["lieb", "verliebt", "herzen", "bussi"],
    "🤗": ["umarmung", "drücken", "knuddeln", "umarmen"],
    "🤮": ["kotzen", "übel", "eklig", "würgen"],
    "🤯": ["mindblown", "krass", "wahnsinn", "kopf explodiert"],
    "🥳": ["party", "feiern", "geburtstag", "feierabend", "wochenende"],
    "😎": ["cool", "lässig", "sonnenbrille", "geil", "leiwand", "stabil"],
    "🔥": ["feuer", "heiß", "geil", "krass", "lit", "brennt"],
    "💀": ["totenkopf", "skull", "tot", "ich sterbe"],
    "💩": ["kacke", "scheiße", "mist", "haufen"],
    "🖕": ["mittelfinger", "stinkefinger", "fuck"],
    "👋": ["hallo", "hi", "hey", "moin", "servus", "grüezi", "tschüss", "ciao", "winken"],
    "💪": ["stark", "muskel", "stabil", "maschine", "gym"],
    "🍺": ["bier", "prost", "feierabend", "feierabendbier", "halbe", "krügel", "maß"],
    "🍻": ["prost", "anstoßen", "bier", "feierabend", "cheers", "stammtisch"],
    "🥂": ["prost", "sekt", "anstoßen", "cheers", "silvester"],
    "☕️": ["kaffee", "käffchen", "espresso", "morgen", "pause"],
    "🥨": ["brezel", "brezn", "breze", "bayern"],
    "🍖": ["fleisch", "schnitzel", "braten", "bbq"],
    "🚲": ["fahrrad", "rad", "velo", "radeln"],
    "🚆": ["zug", "bahn", "ice", "sbb", "öbb", "abfahrt"],
    "🚗": ["auto", "fahren", "stau", "abfahrt"],
    "🦄": ["einhorn", "unicorn", "magie"],
    "🌈": ["regenbogen", "bunt", "pride"],
    "✅": ["erledigt", "fertig", "check", "passt", "ok", "haken"],
    "❌": ["nein", "falsch", "fehler", "abbruch"],
    "❤️": ["herz", "liebe", "love", "bussi", "herzchen"],
    "🇩🇪": ["deutschland", "schland", "de", "germany"],
    "🇦🇹": ["österreich", "austria", "at", "oida", "leiwand"],
    "🇨🇭": ["schweiz", "swiss", "ch", "grüezi"],
}


def strip_vs16(s: str) -> str:
    return s.replace(VS16, "")


def strip_skin_tones(s: str) -> str:
    return SKIN_TONE_RE.sub("", s)


def parse_cldr_xml(xml_path: Path) -> tuple[dict[str, str], dict[str, list[str]]]:
    tts_map: dict[str, str] = {}
    kw_map: dict[str, list[str]] = defaultdict(list)
    root = ET.parse(xml_path).getroot()
    for ann in root.iter("annotation"):
        cp = (ann.attrib.get("cp") or "").strip()
        text = (ann.text or "").strip()
        if not cp or not text:
            continue
        key = strip_vs16(cp)
        if ann.attrib.get("type") == "tts":
            tts_map[key] = text
        else:
            for part in text.split("|"):
                cleaned = part.strip().lower()
                if cleaned and cleaned not in kw_map[key]:
                    kw_map[key].append(cleaned)
    return tts_map, kw_map


def build_catalog(
    emoji_test_path: Path,
    de_xml: Path,
    de_derived_xml: Path,
    de_ch_xml: Path,
    en_xml: Path,
    out_tsv_gz: Path,
) -> dict:
    de_tts, de_kw = parse_cldr_xml(de_xml)
    der_tts, der_kw = parse_cldr_xml(de_derived_xml)
    ch_tts, ch_kw = parse_cldr_xml(de_ch_xml)
    en_tts, en_kw = parse_cldr_xml(en_xml)

    # Parse Unicode `emoji-test.txt` in exact visual specification order.
    current_cat: int | None = None
    base_entries: list[tuple[int, str]] = []
    base_index_by_norm: dict[str, int] = {}
    variants_by_base_idx: dict[int, list[str]] = defaultdict(list)

    for raw_line in emoji_test_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("# group:"):
            grp = line.split(":", 1)[1].strip()
            current_cat = GROUP_TO_CATEGORY.get(grp)
            continue
        if line.startswith("#") or current_cat is None:
            continue
        # Format: `1F600 ; fully-qualified # 😀 E1.0 grinning face`
        if ";" not in line or "#" not in line:
            continue
        status_part = line.split(";", 1)[1].split("#", 1)[0].strip()
        if status_part != "fully-qualified":
            continue
        after_hash = line.split("#", 1)[1].strip()
        emoji = after_hash.split(" ", 1)[0].strip()
        if not emoji:
            continue

        norm = strip_vs16(emoji)
        if SKIN_TONE_RE.search(emoji):
            # Attach single-person / uniform skin-tone variants to their neutral base emoji!
            base_norm = strip_vs16(strip_skin_tones(emoji))
            b_idx = base_index_by_norm.get(base_norm)
            if b_idx is not None:
                # Keep the 5 canonical single-tone variants + up to 25 multi-person variants cleanly bounded:
                tones = SKIN_TONE_RE.findall(emoji)
                if len(set(tones)) == 1 and len(variants_by_base_idx[b_idx]) < 5:
                    if emoji not in variants_by_base_idx[b_idx]:
                        variants_by_base_idx[b_idx].append(emoji)
            continue

        if norm in base_index_by_norm:
            continue
        idx = len(base_entries)
        base_entries.append((current_cat, emoji))
        base_index_by_norm[norm] = idx

    total_keywords = 0
    with_variants = 0
    rows: list[str] = []

    for idx, (cat, emoji) in enumerate(base_entries):
        norm = strip_vs16(emoji)
        tts = (
            de_tts.get(norm)
            or der_tts.get(norm)
            or ch_tts.get(norm)
            or en_tts.get(norm)
            or emoji
        ).replace("\t", " ").strip()

        kws: list[str] = []
        seen_kw: set[str] = set()

        def add_kw(raw_k: str) -> None:
            k = raw_k.replace("\t", " ").replace("|", " ").strip().lower()
            if len(k) < 2 or k in seen_kw:
                return
            seen_kw.add(k)
            kws.append(k)

        # 1. Curated DACH chat/slang terms first (highest relevance!).
        for extra in DACH_EXTRA_ALIASES.get(emoji, ()) or DACH_EXTRA_ALIASES.get(norm, ()):
            add_kw(extra)

        # 2. German TTS words & phrases.
        add_kw(tts)
        for tok in re.split(r"[\s,\-/()]+", tts):
            if len(tok) >= 3:
                add_kw(tok)

        # 3. CLDR German + Swiss German + Derived German keywords.
        for src in (de_kw.get(norm, ()), ch_kw.get(norm, ()), der_kw.get(norm, ())):
            for k in src:
                add_kw(k)

        # 4. Selected concise English CLDR keywords (`fire`, `heart`, `skull`, `party`, `coffee`).
        if en_tts.get(norm):
            add_kw(en_tts[norm])
        for k in en_kw.get(norm, ())[:6]:
            if len(k) <= 20:
                add_kw(k)

        kws = kws[:28]
        total_keywords += len(kws)
        variants = variants_by_base_idx.get(idx, [])
        if variants:
            with_variants += 1

        rows.append(
            f"{cat}\t{emoji}\t{tts}\t{'|'.join(kws)}\t{','.join(variants)}"
        )

    out_tsv_gz.parent.mkdir(parents=True, exist_ok=True)
    with out_tsv_gz.open("wb") as raw_fh:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_fh, compresslevel=9, mtime=0) as gz_raw:
            with io.TextIOWrapper(gz_raw, encoding="utf-8", newline="\n") as gz:
                gz.write("# OpenDictate Shared German/DACH + English Emoji & Skin-Tone Catalog v1\n")
                gz.write("# Sources: Unicode emoji-test.txt & Unicode CLDR (de, de_CH, en) under Unicode License v3\n")
                gz.write("#          (see ios/Keyboard/LICENSE-Unicode.txt), plus OpenDictate DACH aliases (MIT).\n")
                for row in rows:
                    gz.write(row + "\n")

    return {
        "base_emojis": len(rows),
        "emojis_with_skin_tones": with_variants,
        "total_search_keywords": total_keywords,
        "gzip_bytes": out_tsv_gz.stat().st_size,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--cldr-dir", type=Path, required=True, help="Directory with de.xml, de_derived.xml, de_CH.xml, en.xml, emoji-test.txt")
    parser.add_argument("--out", type=Path, default=Path("ios/Keyboard/emoji-cldr-de.tsv.gz"))
    args = parser.parse_args(argv)

    stats = build_catalog(
        emoji_test_path=args.cldr_dir / "emoji-test.txt",
        de_xml=args.cldr_dir / "de.xml",
        de_derived_xml=args.cldr_dir / "de_derived.xml",
        de_ch_xml=args.cldr_dir / "de_CH.xml",
        en_xml=args.cldr_dir / "en.xml",
        out_tsv_gz=args.out,
    )
    print(json.dumps(stats, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
