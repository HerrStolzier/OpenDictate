#!/usr/bin/env python3
"""Build and compile OpenDictate's 220k+ DACH everyday lexicon (`dach-v3.oddict`).

Supports two deterministic modes:
1. `--build-tsv`: Merges extracted license-clean spoken/chat/web DACH counts (`perword.json`),
   Wortschatz Leipzig (`wortschatz-de.txt`, `wortschatz-de-pairs.txt`, CC-BY-4.0), uncensored
   colloquial/slang terms (`dach-alltag.txt`, MIT), and curated everyday DACH chat collocations
   into a tracked, auditable gzipped TSV bundle (`ios/Keyboard/dach-lexicon-v3.tsv.gz`).
2. `--compile-oddict`: Compiles `dach-lexicon-v3.tsv.gz` into the flat, 4-byte-aligned `ODDC` v1
   binary file (`dach-v3.oddict`) for zero-copy `mmap` loading (< 2 MB RAM, 0 ms cold parse) on
   Android and iOS.
"""

from __future__ import annotations

import argparse
import gzip
import json
import struct
import sys
from collections import defaultdict
from pathlib import Path

ODDC_MAGIC = b"ODDC"
ODDC_VERSION = 1

# Word role & morphology bitmask flags (stored as uint8 per word in ODDC v1).
FLAG_COLLOQUIAL_ACCEPT = 0x01  # Accepted when typed, never pushed over standard German
FLAG_TYPO_SHORTCUT = 0x02      # Auto-expands on Space to target word ID (e.g. nich -> nicht)
FLAG_CAPITAL_NOUN = 0x04       # Predominantly capitalized German noun
FLAG_STRICT_NOUN = 0x08        # Unambiguous German noun -> safe auto-capitalize on Space
FLAG_COMPOUND_STEM = 0x10      # Verified >= 4-char stem eligible for compound recognition
FLAG_RARE_NOISE = 0x20         # Rare short fragment/acronym that must not shield obvious typos

# Productive unambiguous German noun suffixes (singular + plural, excluding verb-infinitive "-en").
STRICT_NOUN_SUFFIXES: tuple[str, ...] = (
    "ung", "ungen", "heit", "heiten", "keit", "keiten", "schaft", "schaften",
    "tion", "tionen", "tät", "täten", "taet", "taeten",
    "fahrt", "kunft", "abend", "urlaub", "termin", "termine", "nachricht", "nachrichten",
    "tastatur", "wochenende", "bahnhof", "flughafen", "geburtstag",
    "frühstück", "fruehstueck", "vertrag", "rechnung", "problem", "probleme",
    "bericht", "antrag", "ausweis", "schlüssel", "krankenhaus",
    "träger", "literatur", "bestand", "angaben", "marke", "jagd", "kernen",
    "geschenk", "verbindung", "karte", "karten", "plätze", "tätigkeit",
    "meisterschaft", "meisterschaften", "wachstum", "gebiete", "richtungen",
)

# Words in `dach-alltag.txt` that are actually genuine standard/accepted everyday German or
# established Denglisch/greetings (should stay STANDARD rather than COLLOQUIAL_ACCEPT).
STANDARD_EVERYDAY_ALLOWLIST: frozenset[str] = frozenset(
    {
        "okay", "ok", "hallo", "hi", "hey", "moin", "servus", "grüezi", "tschüss", "ciao", "och", "ach",
        "danke", "bitte", "gerne", "super", "klasse", "prima", "toll", "perfekt", "genau", "also", "live",
        "community",
        "stimmt", "klar", "alles", "halt", "eben", "echt", "voll", "total", "ziemlich",
        "irgendwie", "irgendwann", "irgendwo", "irgendwas", "sowieso", "ehrlich", "übrigens",
        "bescheid", "feierabend", "wochenende", "urlaub", "abfahrt", "ankunft",
        "whatsapp", "iphone", "android", "online", "offline", "update", "upgrade", "download",
        "link", "chat", "mail", "email", "team", "meeting", "call", "feedback", "support",
        "app", "apps", "bug", "feature", "release", "server", "cloud", "account", "login",
        "passwort", "wlan", "bluetooth", "streaming", "podcast", "video", "foto", "fotos",
        "selfie", "sticker", "emoji", "emojis", "screenshot", "screenshots", "laptop",
        "handy", "smartphone", "tablet", "browser", "website", "homepage",
    }
)

# Canonical mixed-case brand spellings preserved verbatim.
CANONICAL_BRANDS: dict[str, str] = {
    "whatsapp": "WhatsApp",
    "iphone": "iPhone",
    "ipad": "iPad",
    "macos": "macOS",
    "ios": "iOS",
    "youtube": "YouTube",
    "github": "GitHub",
    "gitlab": "GitLab",
    "openai": "OpenAI",
    "chatgpt": "ChatGPT",
    "opendictate": "OpenDictate",
    "paypal": "PayPal",
    "linkedin": "LinkedIn",
    "tiktok": "TikTok",
    "airpods": "AirPods",
    "macbook": "MacBook",
    "playstore": "PlayStore",
    "wlan": "WLAN",
}

# Explicit typo & apostrophe-contraction shortcuts (Basti's A2 decision: nich/is/ma -> nicht/ist/mal).
TYPO_AND_CONTRACTION_SHORTCUTS: dict[str, str] = {
    "nich": "nicht",
    "is": "ist",
    "ma": "mal",
    "gehts": "geht's",
    "gibts": "gibt's",
    "habs": "hab's",
    "machs": "mach's",
    "kanns": "kann's",
    "wirds": "wird's",
    "wars": "war's",
    "wärs": "wär's",
    "ists": "ist's",
    "wies": "wie's",
    "wasn": "was'n",
    "fürn": "für'n",
    "fürs": "für's",
    "aufm": "auf'm",
    "aufs": "auf's",
    "ins": "",  # keep standard German "ins" untouched!
    "mitm": "mit'm",
    "ausm": "aus'm",
    "vorm": "vor'm",
    "nachm": "nach'm",
    "siehts": "sieht's",
    "läufts": "läuft's",
    "stimmts": "stimmt's",
    "klappts": "klappt's",
    "reichts": "reicht's",
    "passts": "passt's",
    "lohnts": "lohnt's",
    "hats": "hat's",
    "tuts": "tut's",
    "bleibts": "bleibt's",
    "kommts": "kommt's",
    "ichs": "ich's",
    "mirs": "mir's",
    "dirs": "dir's",
    "ihms": "ihm's",
    "sone": "so'ne",
    "sonem": "so'nem",
    "sonen": "so'nen",
    "soner": "so'ner",
    "halts": "halt's",
    "dont": "don't",
    "cant": "can't",
    "wont": "won't",
    "didnt": "didn't",
    "doesnt": "doesn't",
    "isnt": "isn't",
    "arent": "aren't",
    "wasnt": "wasn't",
    "werent": "weren't",
    "havent": "haven't",
    "hasnt": "hasn't",
    "hadnt": "hadn't",
    "wouldnt": "wouldn't",
    "couldnt": "couldn't",
    "shouldnt": "shouldn't",
    "thats": "that's",
    "whats": "what's",
    "whos": "who's",
    "theres": "there's",
    "heres": "here's",
    "youre": "you're",
    "theyre": "they're",
    "youve": "you've",
    "weve": "we've",
    "theyve": "they've",
    "youll": "you'll",
    "youd": "you'd",
    "yall": "y'all",
}
TYPO_AND_CONTRACTION_SHORTCUTS = {k: v for k, v in TYPO_AND_CONTRACTION_SHORTCUTS.items() if v}

# Common non-Denglisch English function/prose words that must NEVER enter the German lexicon
# (checked BEFORE Wortschatz so quoted English titles in Wortschatz cannot smuggle them in!).
ENGLISH_PROSE_FILTER: frozenset[str] = frozenset(
    {
        "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his", "from",
        "they", "she", "which", "their", "would", "there", "what", "about", "when", "make",
        "like", "time", "just", "know", "take", "people", "into", "year", "your", "some", "could",
        "them", "other", "than", "then", "look", "only", "come", "its", "over", "think",
        "back", "after", "use", "two", "how", "our", "work", "first", "well", "way", "even",
        "want", "because", "any", "these", "give", "most", "were", "been", "has", "had", "said",
        "each", "does", "three", "state", "never", "become", "between", "really", "something",
        "another", "much", "family", "own", "leave", "put", "old", "while", "mean", "keep",
        "student", "why", "let", "great", "same", "big", "group", "begin", "seem", "country",
        "help", "talk", "where", "turn", "every", "start_en_dummy", "might", "american", "show", "part",
        "against", "place", "such", "again", "few", "case", "week", "company", "system_en_dummy",
        "right", "program", "hear", "question", "during", "play", "government", "run", "small",
        "number", "off", "always", "move", "night", "point", "believe", "hold", "today",
        "bring", "happen", "next", "without", "before", "large", "all_en_dummy", "million", "must", "home",
        "under", "water", "room", "write", "mother", "area", "national", "money", "story", "young",
        "fact", "month", "different", "lot", "study", "book", "eye", "word", "though",
        "business", "issue", "side", "head", "house", "friend", "father",
        "power", "hour", "game", "line", "end", "member", "law", "car", "city",
        "of", "to", "are", "on", "as", "be", "we", "by", "or", "it", "at", "go", "do", "no",
        "up", "us", "me", "my", "he", "may", "many", "new", "more", "free", "past", "school",
        "morning", "through", "space", "unit", "annual", "good", "world", "life", "woman",
        "diga",
    }
)
# Note: preserve genuine German words ("mode", "all", "system", "start", "service", "job", "kind", "hand", "tag", "bad", "gut")!

# Parliamentary / bureaucratic speech outliers down-weighted so everyday chat words always win.
PARLIAMENT_DOWNWEIGHT_WORDS: frozenset[str] = frozenset(
    {
        "kommission", "mitgliedstaaten", "grossrätinnen", "grossräte", "kantonsrat",
        "regierungsrat", "abgeordneten", "abgeordnete", "berichterstatter", "änderungsantrag",
        "verordnung", "richtlinie", "parlament", "ratsmitglied", "tagesordnung", "kolleginnen",
    }
)

# German function words, pronouns, determiners, prepositions, conjunctions, and auxiliaries
# that must NEVER be marked FLAG_COMPOUND_STEM (prevents glued "eucheinen" from looking like a compound!).
FUNCTION_WORDS_NON_COMPOUND: frozenset[str] = frozenset(
    {
        "aber", "alle", "allem", "allen", "aller", "alles", "also", "andere", "anderem", "anderen",
        "anderer", "anderes", "auch", "beide", "beiden", "beim", "bereits", "besser", "bitte",
        "dabei", "dadurch", "dafür", "dagegen", "daher", "damals", "damit", "danach", "dann",
        "darauf", "darin", "darüber", "darum", "darunter", "dass", "davon", "dazu", "dein", "deine",
        "deinem", "deinen", "deiner", "deines", "denen", "denn", "deren", "dessen", "dich", "diese",
        "diesem", "diesen", "dieser", "dieses", "doch", "dort", "durch", "dürfen", "eben", "eher",
        "eigene", "eigenen", "eigentlich", "eine", "einem", "einen", "einer", "eines", "einfach",
        "einige", "einigen", "einmal", "erst", "erste", "ersten", "etwa", "etwas", "euch", "euer",
        "eure", "eurem", "euren", "eurer", "fast", "ganz", "ganze", "ganzen", "genau",
        "gerade", "gern", "gerne", "gewesen", "gibt", "gleich", "habe", "haben", "habt", "halt",
        "hast", "hatte", "hatten", "hätte", "hätten", "heute", "hier", "ihnen", "ihre",
        "ihrem", "ihren", "ihrer", "ihres", "immer", "indem", "inzwischen", "irgendwie", "jede",
        "jedem", "jeden", "jeder", "jedes", "jedoch", "jemand", "jetzt", "kann", "kannst", "kaum",
        "kein", "keine", "keinem", "keinen", "keiner", "keines", "können", "könnte", "könnten",
        "könnt", "kurz", "lange", "lassen", "lässt", "leider", "letzte", "letzten", "lieber",
        "machen", "macht", "machst", "mache", "mehr", "mehrere", "mein", "meine", "meinem",
        "meinen", "meiner", "meines", "meist", "meisten", "mich", "muss", "musst", "müssen",
        "müsste", "müssten", "müsst", "nach", "nachdem", "nächste", "nächsten", "natürlich",
        "nicht", "nichts", "noch", "nochmal", "obwohl", "oder", "ohne", "schon", "sehr",
        "sein", "seine", "seinem", "seinen", "seiner", "seines", "seit", "seid", "selbst", "sich",
        "sind", "sobald", "sogar", "solche", "solchen", "soll", "sollen", "sollte", "sollten",
        "sollt", "sondern", "sonst", "sowie", "später", "statt", "trotz", "trotzdem",
        "überhaupt", "übrigens", "unser", "unsere", "unserem", "unseren", "unserer",
        "viel", "viele", "vielem", "vielen", "vieler", "vielleicht", "während", "wann", "warum",
        "waren", "wäre", "wären", "weil", "weitere", "weiteren", "welche", "welchem",
        "welchen", "welcher", "welches", "wenig", "wenige", "wenn", "werden", "werde", "werdet",
        "will", "willst", "wird", "wirklich", "wirst", "wohin", "wollen", "wollte",
        "wollten", "wollt", "worden", "wurde", "wurden", "würde", "würden", "zwar",
    }
)

# Common noun/verb/adverb homographs that must depend on context rather than blind FLAG_STRICT_NOUN.
AMBIGUOUS_NOUN_HOMOGRAPHS: frozenset[str] = frozenset(
    {
        "fahrt", "essen", "leben", "laufen", "spielen", "arbeiten", "schlafen", "trinken",
        "lesen", "schreiben", "fahren", "gehen", "kommen", "nehmen", "geben", "sehen",
        "berichte", "liebe", "recht", "gut", "ernst", "morgen", "abend", "dank", "schuld",
        "angst", "wert", "teil", "teile", "ruf", "rufe", "paar", "mal", "bisschen",
        "früh", "spät", "weit", "hoch",
        "weise", "folge", "folgen", "sorgen", "fragen", "antworten", "wünsche", "grüße",
        "kosten", "daten", "seiten", "stellen", "formen", "regeln", "runden", "stunden_dummy",
    }
)

# Historical Nazi surnames: accepted if explicitly typed in historical text, NEVER suggested or autocorrected into ("Hummler" != "Himmler")!
NEVER_SUGGEST_PROPER_SURNAMES: frozenset[str] = frozenset(
    {"himmler", "hitler", "goebbels", "göring", "eichmann", "heydrich", "bormann", "mengelee_dummy"}
)

# Obsolete pre-1996 Alte-Rechtschreibung "ß"-after-short-vowel stems purged so modern "-ss" is never mangled into "-ß"!
OBSOLETE_PRE1996_SZ_EXACT: frozenset[str] = frozenset(
    {
        "daß", "muß", "mußt", "müßte", "müßten", "müßt", "wußte", "wußten", "gewußt", "bewußt", "unbewußt",
        "faß", "paß", "haß", "naß", "blaß", "laß", "läßt", "ißt", "frißt", "vergißt", "biß", "riß", "gewiß",
        "kuß", "nuß", "genuß", "schloß", "geschoß", "fluß", "schluß", "prozeß", "kongreß", "expreß", "streß",
    }
)
OBSOLETE_PRE1996_SZ_SUFFIXES: tuple[str, ...] = (
    "fluß", "schluß", "prozeß", "kongreß", "expreß", "streß", "kompromiß",
    "schloß", "geschoß", "genuß", "kuß", "nuß", "paß", "bewußt", "bewußtsein",
)

# Clipped colloquial apocopes, article contractions, and chat abbreviations that collide with
# standard German full forms ("nehm" vs "nehme", "hab" vs "habe") -> accepted when typed, never suggested!
# Note: "könnt", "müsst", "sollt" are standard 2nd-person plural ("ihr könnt/müsst/sollt") and stay STANDARD!
CLIPPED_APOCOPE_COLLOQUIALS: frozenset[str] = frozenset(
    {
        "nehm", "hab", "mach", "geh", "komm", "glaub", "denk", "brauch", "schreib",
        "schlaf", "fahr", "bleib", "geb", "ess", "les", "hol", "frag", "find", "sag",
        "kuck", "kucken", "hätt", "würd", "wär",
        "ne", "nen", "nem", "ner", "nix", "vllt", "bissl", "wat", "dat", "ick", "jut", "net", "ned",
    }
)

# Everyday 2-3 char German core words that must NEVER be flagged as rare noise.
CORE_SHORT_GERMAN: frozenset[str] = frozenset(
    {
        "ab", "am", "an", "da", "du", "eh", "ei", "er", "es", "im", "in", "ja", "je", "ob",
        "oh", "ok", "so", "um", "wo", "zu", "ach", "all", "als", "alt", "amt", "arm", "art",
        "auf", "aus", "bad", "bau", "bei", "bin", "bis", "bus", "das", "dem", "den", "der",
        "des", "die", "dir", "ehe", "ein", "eis", "elf", "eng", "erst", "euch", "fast", "fix",
        "für", "gab", "gar", "gas", "geh", "gib", "gut", "hab", "hat", "her", "hin", "hof",
        "hol", "hör", "ich", "ihm", "ihn", "ihr", "ins", "ist", "job", "kam", "lag", "las",
        "los", "lust", "mach", "mag", "mai", "mal", "man", "meer", "mehr", "mein", "mich",
        "mir", "mit", "mut", "nah", "neu", "nie", "nix", "not", "nun", "nur", "oft", "ohr",
        "oma", "opa", "ort", "ost", "paar", "rad", "rat", "rot", "ruf", "sag", "sah", "sei",
        "seit", "sie", "sitz", "sohn", "tag", "tat", "tee", "teil", "tod", "ton", "tor", "tot",
        "tun", "tur", "tür", "uhr", "ums", "und", "uns", "vom", "von", "vor", "war", "was",
        "weg", "weh", "wem", "wen", "wer", "wie", "wir", "wird", "wo", "zahl", "zeit", "ziel",
        "zug", "zum", "zur",
    }
)

# High-value conversational DACH WhatsApp/Mail collocations (MIT, authored for OpenDictate)
# ensuring 1st/2nd-person everyday phrases always have strong bigram & trigram backing.
CURATED_CHAT_SENTENCES: tuple[tuple[str, int], ...] = (
    ("Das trifft sich gut ich nehme mir auch frei", 900),
    ("Ich nehme mir heute frei", 800),
    ("Ich nehme mir morgen Urlaub", 700),
    ("Ich nehme mir kurz Zeit", 650),
    ("Ich nehme das gerne mit", 550),
    ("Passt dir das morgen", 1200),
    ("Passt dir um Uhr Abfahrt", 950),
    ("Passt euch das heute Abend", 750),
    ("Passt es dir am Wochenende", 800),
    ("Passt mir super danke dir", 700),
    ("Wie geht es dir heute", 1400),
    ("Mir geht es gut und dir", 1100),
    ("Hast du heute schon Zeit", 950),
    ("Hast du kurz Lust zu telefonieren", 650),
    ("Kannst du mir kurz Bescheid sagen", 1200),
    ("Kannst du mir bitte schreiben", 950),
    ("Schickst du mir noch den Link", 850),
    ("Ich schicke dir gleich eine Nachricht", 900),
    ("Ich melde mich später bei dir", 1100),
    ("Ich komme gleich nach Hause", 950),
    ("Ich bin in zehn Minuten da", 900),
    ("Ich fahre jetzt mit dem Auto los", 800),
    ("Treffen wir uns am Bahnhof", 750),
    ("Um Uhr Abfahrt am Hauptbahnhof", 700),
    ("Um Uhr Ankunft am Flughafen", 650),
    ("Ich wünsche dir einen schönen Feierabend", 950),
    ("Schönes Wochenende euch allen", 950),
    ("Vielen Dank für deine schnelle Antwort", 1200),
    ("Liebe Grüße und bis morgen", 1300),
    ("Viele Grüße und bis bald", 1100),
    ("Bis gleich ich freue mich schon", 950),
    ("Bis später mach es gut", 900),
    ("Kein Problem machen wir so", 1050),
    ("Auf jeden Fall bin ich dabei", 900),
    ("Ich weiß dass du recht hast", 850),
    ("Seit gestern läuft alles wieder", 750),
    ("Gehen wir heute Abend was essen", 750),
    ("Ich hole schnell was zum Essen", 750),
    ("Recherchiere deinen Ansatz nochmal", 500),
)


def is_german_plausible(lower: str, in_wortschatz: bool, in_alltag: bool) -> bool:
    if len(lower) < 2 or len(lower) > 28:
        return False
    # Check English prose filter FIRST so Wortschatz cannot smuggle "the/of/and/to/for/be/more/new"!
    if lower in ENGLISH_PROSE_FILTER and lower not in STANDARD_EVERYDAY_ALLOWLIST and lower not in CANONICAL_BRANDS:
        return False
    # Reject malformed code/crawl fragments like "liblzma-v" or "--foo"
    if "--" in lower or lower.startswith("-") or lower.endswith("-"):
        return False
    if "-" in lower:
        parts = lower.split("-")
        if any(len(p) < 2 for p in parts) and lower not in ("e-mail", "e-mails", "u-bahn", "s-bahn", "t-shirt", "x-mal"):
            return False
    if in_wortschatz or in_alltag or lower in STANDARD_EVERYDAY_ALLOWLIST or lower in CANONICAL_BRANDS:
        return True
    return all(c.isalpha() or c in "-'" for c in lower)


def build_tsv_bundle(
    perword_json: Path,
    wortschatz_words: Path,
    wortschatz_pairs: Path,
    dach_alltag: Path,
    out_tsv_gz: Path,
    max_words: int = 210_000,
) -> dict:
    raw = json.loads(perword_json.read_text(encoding="utf-8"))

    # 1. Load Wortschatz Leipzig (CC-BY)
    ws_upper: dict[str, tuple[str, int]] = {}
    ws_lower: dict[str, int] = {}
    for line in wortschatz_words.read_text(encoding="utf-8").splitlines():
        if not line or "\t" not in line:
            continue
        w, c_str = line.split("\t", 1)
        c = int(c_str.strip())
        low = w.replace("\u2019", "'").lower()
        if w.isupper() and len(w) >= 2:
            continue
        if w[0].isupper():
            prev = ws_upper.get(low)
            if prev is None or c > prev[1]:
                ws_upper[low] = (w, c)
        else:
            ws_lower[low] = max(ws_lower.get(low, 0), c)
    ws_known = set(ws_upper.keys()) | set(ws_lower.keys())

    # 2. Load `dach-alltag.txt` (MIT)
    alltag_forms: dict[str, str] = {}
    for line in dach_alltag.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "\t" not in line:
            continue
        w, _ = line.split("\t", 1)
        w = w.replace("\u2019", "'").strip()
        low = w.lower()
        alltag_forms[low] = w

    # 3. Merge clean spoken + chat + modern web German counts from `perword.json`
    # Scale: raw total in perword.json has `und ~ 1,793,000`; divide by 3 so top word `und ~ 600,000`
    # aligns smoothly with Wortschatz scale while preserving 20x richer 1st/2nd-person everyday words!
    merged_freq: dict[str, int] = {}
    mid_low_counts: dict[str, int] = {}
    mid_cap_best: dict[str, tuple[str, int]] = {}

    # Track sentence-initial (<BOS>) occurrences (`tot - ml - cap_cnt`) from clean spoken/chat corpus!
    bos_counts: dict[str, int] = {}

    for low, tot, ml, best_cap, cap_cnt in raw["words"]:
        low = low.replace("\u2019", "'")
        if not is_german_plausible(low, low in ws_known, low in alltag_forms):
            continue
        scaled = max(1, int(tot))
        if low in PARLIAMENT_DOWNWEIGHT_WORDS:
            scaled = max(5, scaled // 20)
        merged_freq[low] = scaled
        mid_low_counts[low] = max(0, int(ml))
        init_est = max(0, int(tot) - int(ml) - int(cap_cnt))
        if init_est >= 15 and low not in PARLIAMENT_DOWNWEIGHT_WORDS:
            bos_counts[low] = init_est
        if cap_cnt > 0 and best_cap and best_cap[0].isupper():
            clean_cap = best_cap
            if (
                low not in CANONICAL_BRANDS
                and low != "gmbh"
                and "-" not in clean_cap
                and any(ch.isupper() for ch in clean_cap[1:])
            ):
                clean_cap = clean_cap[0].upper() + clean_cap[1:].lower()
            c_scaled = max(1, int(cap_cnt))
            if low in PARLIAMENT_DOWNWEIGHT_WORDS:
                c_scaled = max(2, c_scaled // 20)
            mid_cap_best[low] = (clean_cap, c_scaled)

    # Blend Wortschatz words (adding missing German inflections/compounds without letting 3rd-person
    # newspaper dominance crush 1st/2nd-person chat frequencies!).
    for low in ws_known:
        if not is_german_plausible(low, True, low in alltag_forms):
            continue
        ws_tot = ws_lower.get(low, 0) + (ws_upper[low][1] if low in ws_upper else 0)
        scaled_ws = int(round(ws_tot * 0.55))
        if low in PARLIAMENT_DOWNWEIGHT_WORDS:
            scaled_ws = max(5, scaled_ws // 20)
        cur = merged_freq.get(low, 0)
        merged_freq[low] = max(cur, scaled_ws)
        if low in ws_lower:
            mid_low_counts[low] = max(mid_low_counts.get(low, 0), int(round(ws_lower[low] * 0.55)))
        if low in ws_upper:
            w_cap, c_cap = ws_upper[low]
            prev_cap = mid_cap_best.get(low)
            scaled_cap = int(round(c_cap * 0.55))
            if low in PARLIAMENT_DOWNWEIGHT_WORDS:
                scaled_cap = max(2, scaled_cap // 20)
            if prev_cap is None or scaled_cap > prev_cap[1]:
                mid_cap_best[low] = (w_cap, scaled_cap)

    # Ensure every shortcut source AND shortcut target exists in `merged_freq`
    # (keep apostrophe contractions moderately weighted so base verb "passt" beats "passt's" on prefix "pas"!).
    for src, dst in TYPO_AND_CONTRACTION_SHORTCUTS.items():
        dst_low = dst.lower()
        floor_f = 950 if "'" in dst_low else 3_500
        merged_freq[dst_low] = max(merged_freq.get(dst_low, 0), floor_f)
        if dst[0].isupper():
            mid_cap_best[dst_low] = (dst, max(mid_cap_best.get(dst_low, (dst, 0))[1], floor_f))
        else:
            alltag_forms[dst_low] = dst
        merged_freq[src] = max(merged_freq.get(src, 0), 50)

    # Inject `dach-alltag.txt` entries WITHOUT clamping down existing real German corpus frequencies!
    for low, disp in alltag_forms.items():
        if not is_german_plausible(low, low in ws_known, True):
            continue
        if low in TYPO_AND_CONTRACTION_SHORTCUTS:
            continue
        existing = merged_freq.get(low, 0)
        if low in STANDARD_EVERYDAY_ALLOWLIST or low in CANONICAL_BRANDS:
            merged_freq[low] = max(existing, 3_200)
        elif "'" in disp:
            merged_freq[low] = max(existing, 950)
        elif low in CLIPPED_APOCOPE_COLLOQUIALS:
            merged_freq[low] = min(max(existing, 650), 1_800)
        elif low in ws_known or existing >= 3_600:
            # Already a real standard/corpus German word ("nicht", "wieder", "schnell") -> NEVER clamp it down!
            merged_freq[low] = max(existing, 1_800)
        else:
            # Pure `dach-alltag.txt`-only slang/regional/profanity ("digga", "leiwand"):
            merged_freq[low] = min(max(existing, 1_800), 3_600)

    for low, brand in CANONICAL_BRANDS.items():
        merged_freq[low] = max(merged_freq.get(low, 0), 2_800)

    # Boost curated everyday chat words slightly so core conversational vocabulary is rock-solid.
    for sent, w in CURATED_CHAT_SENTENCES:
        for tok in sent.split():
            low = tok.lower()
            merged_freq[low] = merged_freq.get(low, 0) + w // 3
            if tok[0].isupper() and sent.find(tok) > 0:
                prev = mid_cap_best.get(low)
                c_add = w // 2
                mid_cap_best[low] = (tok, (prev[1] if prev else 0) + c_add)

    # Select top `max_words` unique words, always retaining shortcuts, alltag, and Wortschatz core.
    must_keep = (
        set(TYPO_AND_CONTRACTION_SHORTCUTS.keys())
        | {v.lower() for v in TYPO_AND_CONTRACTION_SHORTCUTS.values()}
        | {k for k in alltag_forms.keys() if is_german_plausible(k, k in ws_known, True)}
        | set(CANONICAL_BRANDS.keys())
    )
    # Index internal 1-char deletions of strong words (freq >= 250) to reject rare web typos
    # (e.g. "philosphie" freq=3 vs "philosophie" freq=803, or internal transpositions like "wahrschienlich").
    strong_del_max: dict[str, int] = {}
    for w_strong, f_strong in merged_freq.items():
        if f_strong >= 250 and len(w_strong) >= 7:
            for pos in range(1, len(w_strong) - 2):
                d_key = w_strong[:pos] + w_strong[pos + 1 :]
                if f_strong > strong_del_max.get(d_key, 0):
                    strong_del_max[d_key] = f_strong

    def has_triple_repeat(w: str) -> bool:
        for idx in range(len(w) - 2):
            if w[idx] == w[idx + 1] == w[idx + 2]:
                return True
        return False

    def is_ascii_umlaut_shadow(w: str, f: int) -> bool:
        for asc, uml in (("ae", "ä"), ("oe", "ö"), ("ue", "ü")):
            if asc in w:
                u_form = w.replace(asc, uml)
                if merged_freq.get(u_form, 0) >= max(80, f * 8):
                    return True
        return False

    def is_obsolete_pre1996_sz(w: str) -> bool:
        if "ß" not in w:
            return False
        if w in OBSOLETE_PRE1996_SZ_EXACT or w.startswith("miß"):
            return True
        return any(w.endswith(suf) for suf in OBSOLETE_PRE1996_SZ_SUFFIXES)

    def is_likely_rare_web_typo(w: str, f: int) -> bool:
        if has_triple_repeat(w) or is_obsolete_pre1996_sz(w):
            return True
        if w in alltag_forms or w in must_keep or w in CORE_SHORT_GERMAN:
            return False
        # Reject rare 2-3 char crawl/acronym fragments ("mor", "hon", "sch", "wel", "err", "bic")
        # so they never hijack short prefixes or shield real words!
        if len(w) in (2, 3) and f < 900:
            return True
        # Filter rare ASCII umlaut spellings ("koennt", "natuerlich", "moeglichkeit", "oestlichen")
        # even if Wortschatz had a few occurrences, whenever true umlaut dominates!
        if f <= 60 and len(w) >= 4 and is_ascii_umlaut_shadow(w, f):
            return True
        # Filter rare doubled-letter web typos ("boock" vs "bock", "dannn" vs "dann")
        if f <= 12 and len(w) >= 4:
            for pos in range(1, len(w)):
                if w[pos] == w[pos - 1]:
                    dedup = w[:pos] + w[pos + 1 :]
                    if merged_freq.get(dedup, 0) >= max(500, f * 120):
                        return True
        if f > 6 or len(w) < 7 or w in ws_known:
            return False
        dom_missing = strong_del_max.get(w, 0)
        if dom_missing >= max(300, f * 80):
            return True
        for pos in range(1, len(w) - 2):
            if w[pos] != w[pos + 1]:
                swapped = w[:pos] + w[pos + 1] + w[pos] + w[pos + 2 :]
                if merged_freq.get(swapped, 0) >= max(300, f * 80):
                    return True
        return False

    BOS_TOKEN = "^bos"
    merged_freq[BOS_TOKEN] = 1
    must_keep.add(BOS_TOKEN)

    ranked = sorted(merged_freq.items(), key=lambda kv: (-kv[1], kv[0]))
    kept_lows: set[str] = set(must_keep)
    for low, freq in ranked:
        if len(kept_lows) >= max_words:
            break
        if (
            freq >= 3
            and is_german_plausible(low, low in ws_known, low in alltag_forms)
            and not is_likely_rare_web_typo(low, freq)
        ):
            kept_lows.add(low)

    # Sort lexicographically by UTF-8 byte order so binary search works identically in Kotlin & Swift!
    sorted_lows = sorted(kept_lows, key=lambda s: s.encode("utf-8"))
    word_to_id = {w: idx for idx, w in enumerate(sorted_lows)}

    # Determine canonical display spelling & bitmask flags for every kept word.
    word_rows: list[tuple[str, str, int, int]] = []
    for low in sorted_lows:
        if low == BOS_TOKEN:
            word_rows.append((BOS_TOKEN, BOS_TOKEN, 1, FLAG_COLLOQUIAL_ACCEPT | FLAG_RARE_NOISE))
            continue
        freq = max(1, merged_freq.get(low, 1))
        ml = mid_low_counts.get(low, 0)
        cap_entry = mid_cap_best.get(low)
        cap_word = cap_entry[0] if cap_entry else ""
        cap_cnt = cap_entry[1] if cap_entry else 0

        flags = 0
        is_shortcut = low in TYPO_AND_CONTRACTION_SHORTCUTS
        # Mark ALL non-allowlisted slang/profanity/apocopes from `dach-alltag.txt` as COLLOQUIAL_ACCEPT
        # so they are 100% accepted & uncensored when typed, while NEVER polluting prefix completions ("Spa" != "Spacko")!
        is_alltag_slang = (
            low in alltag_forms
            and low not in ws_known
            and low not in STANDARD_EVERYDAY_ALLOWLIST
            and low not in CANONICAL_BRANDS
            and "'" not in alltag_forms[low]
        )
        is_colloquial_only = not is_shortcut and (
            low in CLIPPED_APOCOPE_COLLOQUIALS
            or is_alltag_slang
            or low in NEVER_SUGGEST_PROPER_SURNAMES
        )

        if is_shortcut:
            flags |= FLAG_TYPO_SHORTCUT
        elif is_colloquial_only:
            flags |= FLAG_COLLOQUIAL_ACCEPT
            if low in CLIPPED_APOCOPE_COLLOQUIALS:
                freq = min(freq, 1_800)

        # Canonical display form & noun detection:
        if low in CANONICAL_BRANDS:
            display = CANONICAL_BRANDS[low]
            if display[0].isupper() and not display.isupper():
                flags |= FLAG_CAPITAL_NOUN | FLAG_STRICT_NOUN
        elif low in alltag_forms and ("'" in alltag_forms[low] or is_colloquial_only or low not in ws_known):
            display = alltag_forms[low]
            if display[0].isupper() and not display.isupper():
                flags |= FLAG_CAPITAL_NOUN
                if not is_colloquial_only and low not in AMBIGUOUS_NOUN_HOMOGRAPHS:
                    flags |= FLAG_STRICT_NOUN
        elif cap_cnt > 0 and (ml == 0 or cap_cnt >= ml * 4):
            display = cap_word
            flags |= FLAG_CAPITAL_NOUN
            has_strict_suffix = any(
                low.endswith(suf) and len(low) > len(suf) + 1
                for suf in STRICT_NOUN_SUFFIXES
            )
            is_high_purity_noun = (ml == 0 and cap_cnt >= 12) or (cap_cnt >= max(20, ml * 8))
            if (
                (has_strict_suffix or is_high_purity_noun)
                and len(low) >= 3
                and not is_colloquial_only
                and low not in AMBIGUOUS_NOUN_HOMOGRAPHS
            ):
                flags |= FLAG_STRICT_NOUN
        else:
            display = low

        # Compound stem eligibility: ONLY genuine >= 4-char content/noun/prefix stems
        # (NEVER pronouns/determiners and NEVER ASCII-umlaut shadow words like "ueber"!).
        stem_min_freq = 25 if len(low) >= 5 else 70
        if (
            len(low) >= 4
            and freq >= stem_min_freq
            and not (flags & (FLAG_COLLOQUIAL_ACCEPT | FLAG_TYPO_SHORTCUT))
            and low not in FUNCTION_WORDS_NON_COMPOUND
            and not is_ascii_umlaut_shadow(low, freq)
            and "'" not in low
            and "-" not in low
        ):
            flags |= FLAG_COMPOUND_STEM

        # Rare 2-4 char noise guard (prevents obscure acronyms/fragments like "Mene" from shielding real typos "Menge"):
        if (
            ((len(low) in (2, 3) and freq < 550) or (len(low) == 4 and freq < 28))
            and low not in CORE_SHORT_GERMAN
            and not (flags & (FLAG_COLLOQUIAL_ACCEPT | FLAG_TYPO_SHORTCUT))
        ):
            flags |= FLAG_RARE_NOISE

        word_rows.append((low, display, freq, flags))

    # 4. Merge & balance per-word bigrams + conversational trigrams (zero self-repeats, zero parliamentary noise)!
    bi_map: dict[str, dict[str, int]] = defaultdict(dict)
    for a, b, cnt in raw["bigrams"]:
        if a != b and a in word_to_id and b in word_to_id and b not in PARLIAMENT_DOWNWEIGHT_WORDS:
            bi_map[a][b] = max(bi_map[a].get(b, 0), max(1, int(round(cnt / 1.6))))

    # Blend Wortschatz bigrams (excluding English/parliament targets & down-weighting formal "Sie").
    for line in wortschatz_pairs.read_text(encoding="utf-8").splitlines():
        if "\t" not in line:
            continue
        pair_str, c_str = line.split("\t", 1)
        if " " not in pair_str:
            continue
        a, b = pair_str.replace("\u2019", "'").lower().split(" ", 1)
        if a != b and a in word_to_id and b in word_to_id and b not in PARLIAMENT_DOWNWEIGHT_WORDS:
            scaled = max(1, int(round(int(c_str.strip()) * 0.40)))
            if b == "sie":
                scaled = max(1, scaled // 3)
            bi_map[a][b] = max(bi_map[a].get(b, 0), scaled)

    tri_map: dict[tuple[str, str], dict[str, int]] = defaultdict(dict)
    for a, b, c, cnt in raw["trigrams"]:
        if a != b and b != c and a in word_to_id and b in word_to_id and c in word_to_id and c not in PARLIAMENT_DOWNWEIGHT_WORDS:
            tri_map[(a, b)][c] = max(tri_map[(a, b)].get(c, 0), cnt)

    # Inject curated DACH WhatsApp/chat phrases + <BOS> sentence-openers into BOTH bigrams & trigrams!
    for w_bos, c_bos in bos_counts.items():
        if w_bos in word_to_id and w_bos != BOS_TOKEN:
            bi_map[BOS_TOKEN][w_bos] = max(bi_map[BOS_TOKEN].get(w_bos, 0), c_bos)

    for sent, w in CURATED_CHAT_SENTENCES:
        toks = [t.lower() for t in sent.split() if t.lower() in word_to_id]
        if toks:
            bi_map[BOS_TOKEN][toks[0]] = bi_map[BOS_TOKEN].get(toks[0], 0) + w
        if len(toks) >= 2 and toks[0] != toks[1]:
            tri_map[(BOS_TOKEN, toks[0])][toks[1]] = tri_map[(BOS_TOKEN, toks[0])].get(toks[1], 0) + w
        for i in range(len(toks) - 1):
            a, b = toks[i], toks[i + 1]
            if a != b:
                bi_map[a][b] = bi_map[a].get(b, 0) + w
        for i in range(len(toks) - 2):
            a, b, c = toks[i], toks[i + 1], toks[i + 2]
            if a != b and b != c:
                tri_map[(a, b)][c] = tri_map[(a, b)].get(c, 0) + w

    # Keep top-48 outgoing bigrams per normal word (top-120 for high-fanout function words, top-220 for ^bos!).
    bad_next_flags = FLAG_COLLOQUIAL_ACCEPT | FLAG_TYPO_SHORTCUT | FLAG_RARE_NOISE
    flags_by_low = {r[0]: r[3] for r in word_rows}
    high_fanout_sources = FUNCTION_WORDS_NON_COMPOUND | CORE_SHORT_GERMAN

    bigram_rows: list[tuple[str, str, int]] = []
    for a in sorted_lows:
        targets = bi_map.get(a)
        if not targets:
            continue
        filtered = [
            (b, cnt)
            for b, cnt in targets.items()
            if b != a and b != BOS_TOKEN and cnt >= 3 and not (flags_by_low.get(b, 0) & bad_next_flags)
        ]
        filtered.sort(key=lambda kv: (-kv[1], kv[0]))
        cap = 220 if a == BOS_TOKEN else (120 if a in high_fanout_sources else 48)
        for b, cnt in filtered[:cap]:
            bigram_rows.append((a, b, cnt))

    trigram_rows: list[tuple[str, str, str, int]] = []
    for (a, b), targets in sorted(tri_map.items()):
        filtered = [
            (c, cnt)
            for c, cnt in targets.items()
            if c != b and c != BOS_TOKEN and cnt >= 3 and not (flags_by_low.get(c, 0) & bad_next_flags)
        ]
        filtered.sort(key=lambda kv: (-kv[1], kv[0]))
        for c, cnt in filtered[:14]:
            trigram_rows.append((a, b, c, cnt))

    shortcut_rows: list[tuple[str, str]] = []
    for src, dst in sorted(TYPO_AND_CONTRACTION_SHORTCUTS.items()):
        if src in word_to_id and dst.lower() in word_to_id:
            shortcut_rows.append((src, dst.lower()))

    import io

    out_tsv_gz.parent.mkdir(parents=True, exist_ok=True)
    with out_tsv_gz.open("wb") as raw_fh:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_fh, compresslevel=9, mtime=0) as gz_raw:
            with io.TextIOWrapper(gz_raw, encoding="utf-8", newline="\n") as gz:
                gz.write("# OpenDictate DACH Everyday Lexicon v3\n")
                gz.write("# Sources: HPLT 2.0 DE (CC0-1.0), Common Voice/VoxPopuli/TUDA-De (CC0/CC-BY-4.0),\n")
                gz.write("#          FineWeb-2 DE (ODC-By-1.0), OASST2/Aya DE (Apache-2.0),\n")
                gz.write("#          Wortschatz Leipzig (Universität Leipzig, CC-BY-4.0), OpenDictate DACH-Alltag (MIT).\n")
                gz.write("@WORDS\n")
                for low, disp, freq, flags in word_rows:
                    disp_col = "" if disp == low else disp
                    gz.write(f"{low}\t{disp_col}\t{freq}\t{flags}\n")
                gz.write("@SHORTCUTS\n")
                for src, dst_low in shortcut_rows:
                    gz.write(f"{src}\t{dst_low}\n")
                gz.write("@BIGRAMS\n")
                for a, b, cnt in bigram_rows:
                    gz.write(f"{a}\t{b}\t{cnt}\n")
                gz.write("@TRIGRAMS\n")
                for a, b, c, cnt in trigram_rows:
                    gz.write(f"{a}\t{b}\t{c}\t{cnt}\n")

    return {
        "words": len(word_rows),
        "shortcuts": len(shortcut_rows),
        "bigrams": len(bigram_rows),
        "trigrams": len(trigram_rows),
        "tsv_gz_bytes": out_tsv_gz.stat().st_size,
    }


def align4(buf: bytearray) -> None:
    rem = len(buf) & 3
    if rem:
        buf.extend(b"\x00" * (4 - rem))


def compile_oddict(tsv_gz_path: Path, out_oddict_path: Path) -> dict:
    words: list[tuple[str, str, int, int]] = []
    shortcuts: list[tuple[str, str]] = []
    bigrams: list[tuple[str, str, int]] = []
    trigrams: list[tuple[str, str, str, int]] = []

    section = ""
    with gzip.open(tsv_gz_path, "rt", encoding="utf-8") as gz:
        for raw_line in gz:
            line = raw_line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            if line.startswith("@"):
                section = line
                continue
            if section == "@WORDS":
                low, disp_col, freq_s, flags_s = line.split("\t")
                words.append((low, disp_col if disp_col else low, int(freq_s), int(flags_s)))
            elif section == "@SHORTCUTS":
                src, dst = line.split("\t")
                shortcuts.append((src, dst))
            elif section == "@BIGRAMS":
                a, b, cnt_s = line.split("\t")
                bigrams.append((a, b, int(cnt_s)))
            elif section == "@TRIGRAMS":
                a, b, c, cnt_s = line.split("\t")
                trigrams.append((a, b, c, int(cnt_s)))

    # Guarantee strict UTF-8 byte order on lowercase keys.
    words.sort(key=lambda r: r[0].encode("utf-8"))
    n_words = len(words)
    word_to_id = {r[0]: idx for idx, r in enumerate(words)}

    lower_offsets = [0]
    lower_blob = bytearray()
    display_offsets = [0]
    display_blob = bytearray()
    freqs = []
    flags = bytearray()

    for low, disp, freq, fl in words:
        lb = low.encode("utf-8")
        lower_blob.extend(lb)
        lower_offsets.append(len(lower_blob))
        if disp != low:
            db = disp.encode("utf-8")
            display_blob.extend(db)
        display_offsets.append(len(display_blob))
        freqs.append(freq)
        flags.append(fl & 0xFF)

    # CSR Bigrams grouped by source word ID (0..N-1), sorted descending by count per row.
    bi_by_id: list[list[tuple[int, int]]] = [[] for _ in range(n_words)]
    for a, b, cnt in bigrams:
        aid = word_to_id.get(a)
        bid = word_to_id.get(b)
        if aid is not None and bid is not None:
            bi_by_id[aid].append((bid, cnt))
    bigram_row_starts = [0]
    bigram_targets: list[int] = []
    bigram_freqs: list[int] = []
    for row in bi_by_id:
        row.sort(key=lambda kv: -kv[1])
        for bid, cnt in row:
            bigram_targets.append(bid)
            bigram_freqs.append(cnt)
        bigram_row_starts.append(len(bigram_targets))
    n_bigrams = len(bigram_targets)

    # Shortcuts sorted by src_id.
    sc_pairs = sorted(
        (word_to_id[s], word_to_id[d])
        for s, d in shortcuts
        if s in word_to_id and d in word_to_id
    )
    n_shortcuts = len(sc_pairs)

    # CSR Trigrams keyed by sorted uint64 `((w1_id << 32) | w2_id)`.
    tri_grouped: dict[int, list[tuple[int, int]]] = defaultdict(list)
    for a, b, c, cnt in trigrams:
        aid = word_to_id.get(a)
        bid = word_to_id.get(b)
        cid = word_to_id.get(c)
        if aid is not None and bid is not None and cid is not None:
            key64 = (aid << 32) | bid
            tri_grouped[key64].append((cid, cnt))
    tri_keys = sorted(tri_grouped.keys())
    tri_row_starts = [0]
    tri_targets: list[int] = []
    tri_freqs: list[int] = []
    for k64 in tri_keys:
        edges = tri_grouped[k64]
        edges.sort(key=lambda kv: -kv[1])
        for cid, cnt in edges:
            tri_targets.append(cid)
            tri_freqs.append(cnt)
        tri_row_starts.append(len(tri_targets))
    n_tri_ctx = len(tri_keys)
    n_tri_edges = len(tri_targets)

    # Assemble 8-byte/4-byte aligned flat buffer (64-byte header).
    HEADER_SIZE = 64
    body = bytearray()

    def mark() -> int:
        align4(body)
        return HEADER_SIZE + len(body)

    off_lower_offsets = mark()
    body.extend(struct.pack(f"<{len(lower_offsets)}I", *lower_offsets))

    off_lower_blob = mark()
    body.extend(lower_blob)

    off_display_offsets = mark()
    body.extend(struct.pack(f"<{len(display_offsets)}I", *display_offsets))

    off_display_blob = mark()
    body.extend(display_blob)

    off_freqs = mark()
    body.extend(struct.pack(f"<{n_words}I", *freqs))

    off_flags = mark()
    body.extend(flags)

    off_bi_rows = mark()
    body.extend(struct.pack(f"<{len(bigram_row_starts)}I", *bigram_row_starts))

    off_bi_edges = mark()
    if n_bigrams:
        body.extend(struct.pack(f"<{n_bigrams}I", *bigram_targets))
        body.extend(struct.pack(f"<{n_bigrams}I", *bigram_freqs))

    # Align aux section to 8 bytes so uint64 trigram keys are naturally 8-byte aligned!
    while (HEADER_SIZE + len(body)) & 7:
        body.append(0)
    off_aux = HEADER_SIZE + len(body)
    # Aux sub-layout:
    #   uint64[n_tri_ctx] tri_keys
    #   uint32[n_tri_ctx + 1] tri_row_starts
    #   uint32[n_tri_edges] tri_targets
    #   uint32[n_tri_edges] tri_freqs
    #   uint32[n_shortcuts * 2] (src_id, dst_id)
    if n_tri_ctx:
        body.extend(struct.pack(f"<{n_tri_ctx}Q", *tri_keys))
    body.extend(struct.pack(f"<{len(tri_row_starts)}I", *tri_row_starts))
    if n_tri_edges:
        body.extend(struct.pack(f"<{n_tri_edges}I", *tri_targets))
        body.extend(struct.pack(f"<{n_tri_edges}I", *tri_freqs))
    if n_shortcuts:
        flat_sc = [x for pair in sc_pairs for x in pair]
        body.extend(struct.pack(f"<{len(flat_sc)}I", *flat_sc))

    header = struct.pack(
        "<4sIIIIIIIIIIIIIII",
        ODDC_MAGIC,
        ODDC_VERSION,
        n_words,
        n_bigrams,
        n_tri_ctx,
        n_tri_edges,
        n_shortcuts,
        off_lower_offsets,
        off_lower_blob,
        off_display_offsets,
        off_display_blob,
        off_freqs,
        off_flags,
        off_bi_rows,
        off_bi_edges,
        off_aux,
    )
    assert len(header) == HEADER_SIZE

    out_oddict_path.parent.mkdir(parents=True, exist_ok=True)
    out_oddict_path.write_bytes(header + body)
    return {
        "words": n_words,
        "bigrams": n_bigrams,
        "trigram_contexts": n_tri_ctx,
        "trigram_edges": n_tri_edges,
        "shortcuts": n_shortcuts,
        "oddict_bytes": out_oddict_path.stat().st_size,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--build-tsv", action="store_true", help="Build dach-lexicon-v3.tsv.gz from raw corpus counts")
    parser.add_argument("--perword-json", type=Path, help="Extracted perword.json from clean DACH shards")
    parser.add_argument("--wortschatz-words", type=Path, default=Path("ios/Keyboard/wortschatz-de.txt"))
    parser.add_argument("--wortschatz-pairs", type=Path, default=Path("ios/Keyboard/wortschatz-de-pairs.txt"))
    parser.add_argument("--dach-alltag", type=Path, default=Path("ios/Keyboard/dach-alltag.txt"))
    parser.add_argument("--tsv-gz", type=Path, default=Path("ios/Keyboard/dach-lexicon-v3.tsv.gz"))
    parser.add_argument("--max-words", type=int, default=210_000)
    parser.add_argument("--compile-oddict", type=Path, help="Compile --tsv-gz into target dach-v3.oddict binary")
    args = parser.parse_args(argv)

    if args.build_tsv:
        if not args.perword_json or not args.perword_json.is_file():
            print("error: --perword-json is required for --build-tsv", file=sys.stderr)
            return 2
        stats = build_tsv_bundle(
            perword_json=args.perword_json,
            wortschatz_words=args.wortschatz_words,
            wortschatz_pairs=args.wortschatz_pairs,
            dach_alltag=args.dach_alltag,
            out_tsv_gz=args.tsv_gz,
            max_words=args.max_words,
        )
        print(json.dumps({"built_tsv": stats}, indent=2))

    if args.compile_oddict:
        if not args.tsv_gz.is_file():
            print(f"error: missing input {args.tsv_gz}", file=sys.stderr)
            return 2
        stats = compile_oddict(args.tsv_gz, args.compile_oddict)
        print(json.dumps({"compiled_oddict": stats}, indent=2))

    if not args.build_tsv and not args.compile_oddict:
        parser.print_help()
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
