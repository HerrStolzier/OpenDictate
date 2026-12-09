#!/usr/bin/env python3
"""Generate leak-free DACH contrastive minimal pairs for OpenDictate-DE-38M v2.

Every generated (good_clause, bad_clause) pair targets real German/DACH mobile
typing pitfalls (das/dass, seid/seit, homophones, capitalization, umlauts,
retroactive t-1 context fixes, and DACH/Denglisch vocabulary) and is checked
against the held-out eval_suite_dach.json so benchmark sentences never leak
into training.
"""

from __future__ import annotations

import json
import re
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Iterable

WHITESPACE_RE = re.compile(r"\s+")


@dataclass(frozen=True)
class ContrastivePair:
    pair_id: str
    category: str
    good: str
    bad: str


def collapse_whitespace(text: str) -> str:
    """Trim and collapse runs of whitespace while preserving German capitalization."""
    return WHITESPACE_RE.sub(" ", text.strip())


def normalize_clause(text: str) -> str:
    """Canonical lowercase whitespace-collapsed key for strict anti-leakage checks."""
    return collapse_whitespace(text).casefold()


def load_eval_clauses(eval_suite_path: Path) -> set[str]:
    """Return normalized good and bad clauses from eval_suite_dach.json."""
    data = json.loads(eval_suite_path.read_text(encoding="utf-8"))
    clauses: set[str] = set()
    for case in data.get("cases", ()):
        prefix = case["prefix"]
        suffix = case["suffix"]
        clauses.add(normalize_clause(prefix + case["expected"] + suffix))
        clauses.add(normalize_clause(prefix + case["distractor"] + suffix))
    return clauses


def filter_against_eval_suite(
    pairs: Iterable[ContrastivePair],
    eval_clauses: set[str],
) -> tuple[list[ContrastivePair], int]:
    """Drop duplicates and any pair colliding with held-out evaluation clauses."""
    kept: list[ContrastivePair] = []
    dropped = 0
    seen: set[tuple[str, str]] = set()
    for pair in pairs:
        good_clean = collapse_whitespace(pair.good)
        bad_clean = collapse_whitespace(pair.bad)
        if not good_clean or not bad_clean or good_clean == bad_clean:
            dropped += 1
            continue
        if good_clean.casefold() in eval_clauses or bad_clean.casefold() in eval_clauses:
            dropped += 1
            continue
        key = (good_clean, bad_clean)
        if key in seen:
            dropped += 1
            continue
        seen.add(key)
        kept.append(pair)
    return kept, dropped


# Structured combinators yielding hundreds of diverse, realistic everyday DACH
# sentences (distinct from the held-out eval_suite_dach.json sentences).
_DAS_DASS_CONJUNCTION_LEADS = (
    "Ich finde es super,",
    "Wir hoffen sehr,",
    "Glaubst du wirklich,",
    "Mir ist aufgefallen,",
    "Er hat gesagt,",
    "Sie schreibt gerade,",
    "Sag mir bitte Bescheid,",
    "Es tut mir leid,",
    "Ich bin mir sicher,",
    "Hast du gemerkt,",
)
_DAS_DASS_CONJUNCTION_TAILS = (
    "du heute früher Zeit hast.",
    "wir morgen pünktlich starten.",
    "alles auf dem Handy lokal bleibt.",
    "der Termin auf Donnerstag rutscht.",
    "das Paket schon im Flur steht.",
    "wir das Update direkt testen können.",
)

_DAS_RELATIVE_LEADS = (
    "Das Buch,",
    "Das Update,",
    "Das Foto,",
    "Das Kabel,",
    "Das Zimmer,",
    "Das Projekt,",
)
_DAS_RELATIVE_TAILS = (
    "du mir geschickt hast, ist super.",
    "gestern noch fehlte, liegt jetzt da.",
    "wir heute getestet haben, läuft rund.",
    "auf dem Tisch liegt, gehört Lukas.",
)

_SEID_VERBS = (
    ("Seid", "Seit", "ihr schon am Bahnhof angekommen?"),
    ("Seid", "Seit", "ihr morgen beim Abendessen dabei?"),
    ("Wann seid", "Wann seit", "ihr ungefähr wieder zu Hause?"),
    ("Warum seid", "Warum seit", "ihr heute so früh losgefahren?"),
    ("Ihr seid", "Ihr seit", "wirklich schnell vorangekommen."),
    ("Hoffentlich seid", "Hoffentlich seit", "ihr gut durch den Verkehr gekommen."),
    ("Seid", "Seit", "bitte pünktlich um acht am Eingang."),
    ("Wie lange seid", "Wie lange seit", "ihr diesmal in Wien?"),
    ("Ihr seid", "Ihr seit", "die Ersten im Büro heute."),
    ("Seid", "Seit", "ihr mit dem neuen Entwurf zufrieden?"),
)

_SEIT_TIME = (
    ("Seit", "Seid", "gestern Abend regnet es ohne Pause."),
    ("Seit", "Seid", "drei Wochen trainieren wir lokal."),
    ("Seit", "Seid", "Montag steht das neue Rad im Keller."),
    ("Ich wohne seit", "Ich wohne seid", "fünf Jahren in dieser Straße."),
    ("Das läuft seit", "Das läuft seid", "heute Morgen komplett stabil."),
    ("Seit", "Seid", "wann benutzt du das Pixel im Alltag?"),
    ("Er wartet seit", "Er wartet seid", "einer halben Stunde vor der Tür."),
    ("Seit", "Seid", "dem letzten Neustart ist alles leise."),
    ("Wir arbeiten seit", "Wir arbeiten seid", "Januar an der mobilen Tastatur."),
    ("Seit", "Seid", "dem Urlaub schlafe ich viel besser."),
)

_HOMOPHONE_PAIRS = (
    ("Wir sehen uns nächste Woche wieder am Büro.", "Wir sehen uns nächste Woche wider am Büro."),
    ("Er hat mir den Schlüssel wieder zurückgegeben.", "Er hat mir den Schlüssel wider zurückgegeben."),
    ("Das spiegelt die Realität gut wider.", "Das spiegelt die Realität gut wieder."),
    ("Die Entscheidung stieß auf starken Widerstand.", "Die Entscheidung stieß auf starken Wiederstand."),
    ("Ich habe heute viel zu erledigen.", "Ich habe heute fiel zu erledigen."),
    ("Der Schlüssel fiel mir direkt aus der Tasche.", "Der Schlüssel viel mir direkt aus der Tasche."),
    ("Das wäre für morgen eine gute Lösung.", "Das währe für morgen eine gute Lösung."),
    ("Die Prüfung war deutlich einfacher als gedacht.", "Die Prüfung wahr deutlich einfacher als gedacht."),
    ("Ist es wahr, dass ihr nach Zürich zieht?", "Ist es war, dass ihr nach Zürich zieht?"),
    ("Das ist inzwischen der normale Standard im Team.", "Das ist inzwischen der normale Standart im Team."),
    ("Die Regel gilt ab sofort endgültig für alle.", "Die Regel gilt ab sofort entgültig für alle."),
    ("Ich komme später, ich muss nämlich noch einkaufen.", "Ich komme später, ich muss nähmlich noch einkaufen."),
    ("Das habe ich heute gar nicht mitbekommen.", "Das habe ich heute garnicht mitbekommen."),
    ("Seitdem funktioniert die Verbindung ohne Abbruch.", "Seiddem funktioniert die Verbindung ohne Abbruch."),
    ("Im Moment gibt es dazu nichts Neues.", "Im Moment gibt es dazu nichts neues."),
    ("Wir haben gestern Abend im Park gegessen.", "Wir haben gestern abend im Park gegessen."),
)

_GROSS_KLEIN_PAIRS = (
    ("Beim Laufen höre ich am liebsten Podcasts.", "Beim laufen höre ich am liebsten Podcasts."),
    ("Das Schreiben auf dem Handy geht jetzt schneller.", "Das schreiben auf dem Handy geht jetzt schneller."),
    ("Zum Essen treffen wir uns um halb sieben.", "Zum essen treffen wir uns um halb sieben."),
    ("Ich wünsche dir etwas Gutes für die Woche.", "Ich wünsche dir etwas gutes für die Woche."),
    ("Nach dem Aufstehen trinke ich erst mal Kaffee.", "Nach dem aufstehen trinke ich erst mal Kaffee."),
    ("Das lange Warten hat sich am Ende gelohnt.", "Das lange warten hat sich am Ende gelohnt."),
    ("Ich gehe heute Abend noch kurz laufen.", "Ich gehe heute Abend noch kurz Laufen."),
    ("Kannst du mir die Adresse schnell schreiben?", "Kannst du mir die Adresse schnell Schreiben?"),
    ("Wir wollen gleich zusammen essen gehen.", "Wir wollen gleich zusammen Essen gehen."),
    ("Der kurze Anruf hat direkt alles geklärt.", "Der kurze anruf hat direkt alles geklärt."),
    ("Das Treffen morgen findet im kleinen Raum statt.", "Das treffen morgen findet im kleinen Raum statt."),
    ("Wir treffen uns morgen früh vor dem Café.", "Wir Treffen uns morgen früh vor dem Café."),
    ("Die Reise nach Graz war total entspannt.", "Die reise nach Graz war total entspannt."),
    ("Ich reise nächsten Monat geschäftlich nach Basel.", "Ich Reise nächsten Monat geschäftlich nach Basel."),
)

_UMLAUT_AND_QWERTZ_PAIRS = (
    ("Ich möchte morgen gerne früher starten.", "Ich mochte morgen gerne früher starten."),
    ("Wir können das direkt nach dem Mittag klären.", "Wir konnen das direkt nach dem Mittag klären."),
    ("Das ist wirklich ein schönes Ergebnis geworden.", "Das ist wirklich ein schones Ergebnis geworden."),
    ("Wir müssen das Kabel noch kurz einstecken.", "Wir mussen das Kabel noch kurz einstecken."),
    ("Kannst du mich über das Mikrofon gut hören?", "Kannst du mich uber das Mikrofon gut horen?"),
    ("Vielen Dank für deine schnelle Rückmeldung.", "Vielen Dank fur deine schnelle Ruckmeldung."),
    ("Ich wünsche euch ein entspanntes Wochenende.", "Ich wunsche euch ein entspanntes Wochenende."),
    ("Das Fenster lässt sich gerade schwer öffnen.", "Das Fenster lasst sich gerade schwer offnen."),
    ("Heute früh war es draußen ziemlich kühl.", "Heute fruh war es draussen ziemlich kuhl."),
    ("Wir prüfen das Ergebnis noch einmal gründlich.", "Wir prufen das Ergebnis noch einmal grundlich."),
    ("Vielleicht klappt es schon am Nachmittag.", "Vielleihct klappt es schon am Nachmittag."),
    ("Ich melde mich später noch mal kurz bei dir.", "Ich melde mich spater noch mal kurz bei dir."),
)

_RETROACTIVE_T1_PAIRS = (
    ("Ich bin gleich auf dem Weg nach Hause.", "Ich bin gleich auf den Weg nach Hause."),
    ("Sie legt das Handy auf den Schreibtisch.", "Sie legt das Handy auf dem Schreibtisch."),
    ("Wir treffen uns in der kleinen Bäckerei.", "Wir treffen uns in die kleine Bäckerei."),
    ("Er wartet im neuen Büro im dritten Stock.", "Er wartet in neuen Büro im dritten Stock."),
    ("Ich schicke dir den Link in einer Minute.", "Ich schicke dir dem Link in einer Minute."),
    ("Wir fahren am Samstag mit dem Zug nach München.", "Wir fahren am Samstag mit den Zug nach München."),
    ("Das liegt sicher an der schwachen Verbindung.", "Das liegt sicher an die schwache Verbindung."),
    ("Kannst du das bitte in den Kalender eintragen?", "Kannst du das bitte in dem Kalender eintragen?"),
)

_DACH_COLLOQUIAL_DENGLISCH_PAIRS = (
    ("Im Jänner fahren wir eine Woche nach Tirol.", "Im Janner fahren wir eine Woche nach Tirol."),
    ("Hast du ein Sackerl für den Einkauf dabei?", "Hast du ein Sakerl für den Einkauf dabei?"),
    ("Ich fahre heute mit dem Velo in die Stadt.", "Ich fahre heute mit dem Felo in die Stadt."),
    ("Nach dem Znüni schauen wir uns den Plan an.", "Nach dem Znuni schauen wir uns den Plan an."),
    ("Ich mache gleich den Pull Request fertig.", "Ich mache gleich den Pul Request fertig."),
    ("Das Update läuft jetzt komplett offline im Hintergrund.", "Das Updat läuft jetzt komplett offline im Hintergrund."),
    ("Passt für mich, ich schicke dir gleich eine E-Mail.", "Past für mich, ich schicke dir gleich eine E-Mail."),
    ("Im Meeting um zehn besprechen wir das Release.", "Im Meting um zehn besprechen wir das Release."),
    ("Mein Akku hält seit dem Patch deutlich länger.", "Mein Aku hält seit dem Patch deutlich länger."),
    ("Ich habe dir den Screenshot gerade rübergeschickt.", "Ich habe dir den Sreenshot gerade rübergeschickt."),
)


def build_builtin_pairs() -> list[ContrastivePair]:
    """Generate the deterministic built-in DACH contrastive pair set."""
    pairs: list[ContrastivePair] = []
    idx = 0

    def add(category: str, good: str, bad: str) -> None:
        nonlocal idx
        idx += 1
        pairs.append(ContrastivePair(f"{category}_{idx:04d}", category, good, bad))

    for lead in _DAS_DASS_CONJUNCTION_LEADS:
        for tail in _DAS_DASS_CONJUNCTION_TAILS:
            add("das_dass", f"{lead} dass {tail}", f"{lead} das {tail}")

    for lead in _DAS_RELATIVE_LEADS:
        for tail in _DAS_RELATIVE_TAILS:
            add("das_dass", f"{lead} das {tail}", f"{lead} dass {tail}")

    for good_head, bad_head, tail in _SEID_VERBS:
        add("seid_seit", f"{good_head} {tail}", f"{bad_head} {tail}")
    for good_head, bad_head, tail in _SEIT_TIME:
        add("seid_seit", f"{good_head} {tail}", f"{bad_head} {tail}")

    for good, bad in _HOMOPHONE_PAIRS:
        add("homophones", good, bad)
    for good, bad in _GROSS_KLEIN_PAIRS:
        add("gross_klein", good, bad)
    for good, bad in _UMLAUT_AND_QWERTZ_PAIRS:
        add("qwertz_slips_umlauts", good, bad)
    for good, bad in _RETROACTIVE_T1_PAIRS:
        add("retroactive_t_minus_1", good, bad)
    for good, bad in _DACH_COLLOQUIAL_DENGLISCH_PAIRS:
        add("dach_colloquial_denglisch", good, bad)

    return pairs


# Corpus harvesting rules: create realistic contrastive pairs from any clean
# German text stream by flipping a single real confusable token in context.
_HARVEST_RULES: tuple[tuple[str, re.Pattern[str], str], ...] = (
    ("das_dass", re.compile(r"\bdass\b"), "das"),
    ("seid_seit", re.compile(r"\bSeit\b"), "Seid"),
    ("seid_seit", re.compile(r"\bSeid\b"), "Seit"),
    ("seid_seit", re.compile(r"\bseit\b"), "seid"),
    ("seid_seit", re.compile(r"\bseid\b"), "seit"),
    ("homophones", re.compile(r"\bwieder\b"), "wider"),
    ("homophones", re.compile(r"\bStandard\b"), "Standart"),
    ("homophones", re.compile(r"\bnämlich\b"), "nähmlich"),
    ("homophones", re.compile(r"\bendgültig\b"), "entgültig"),
    ("homophones", re.compile(r"\bgar nicht\b"), "garnicht"),
    ("qwertz_slips_umlauts", re.compile(r"\bmöchte\b"), "mochte"),
    ("qwertz_slips_umlauts", re.compile(r"\bkönnen\b"), "konnen"),
    ("qwertz_slips_umlauts", re.compile(r"\bmüssen\b"), "mussen"),
)


def harvest_pairs_from_lines(lines: Iterable[str], max_pairs: int = 10_000) -> list[ContrastivePair]:
    """Harvest contextual contrastive pairs from clean German sentences."""
    out: list[ContrastivePair] = []
    for raw in lines:
        if len(out) >= max_pairs:
            break
        sentence = WHITESPACE_RE.sub(" ", raw.strip())
        if len(sentence) < 24 or len(sentence) > 220:
            continue
        for category, pattern, replacement in _HARVEST_RULES:
            match = pattern.search(sentence)
            if not match:
                continue
            bad = sentence[: match.start()] + replacement + sentence[match.end() :]
            if bad != sentence:
                out.append(ContrastivePair(f"harvest_{category}_{len(out) + 1:06d}", category, sentence, bad))
                break
    return out


def export_pairs_jsonl(pairs: Iterable[ContrastivePair], out_path: Path) -> int:
    """Write contrastive pairs to a new JSONL file without overwriting."""
    if out_path.exists():
        raise FileExistsError(f"refusing to overwrite existing file: {out_path}")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    count = 0
    with out_path.open("x", encoding="utf-8") as handle:
        for pair in pairs:
            handle.write(json.dumps(asdict(pair), ensure_ascii=False) + "\n")
            count += 1
    return count
