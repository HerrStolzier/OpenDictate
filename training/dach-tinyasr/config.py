"""Configuration, commercial-safe license firewall, and text hygiene for OpenDictate TinyASR-DACH.

Enforces strict commercial-safe audio provenance (CC0-1.0, CC-BY-4.0, MIT, Apache-2.0),
blocks known non-commercial / copyleft speech corpora, preserves German casing, 'ß',
digits, and sentence punctuation, and validates word-exact casing restoration on MLS-DE.
"""

from __future__ import annotations

import json
import re
import unicodedata
from dataclasses import asdict, dataclass

BLOCKED_AUDIO_CORPUS_MARKERS: tuple[str, ...] = (
    "stt4sg",
    "sds-200",
    "sds200",
    "emilia",
    "gigaspeech",
    "ted-lium",
    "tedlium",
    "switchboard",
    "fisher",
)

BLOCKED_LICENSE_MARKERS: tuple[str, ...] = (
    "cc-by-sa",
    "share-alike",
    "sharealike",
    "cc-by-nc",
    "non-commercial",
    "noncommercial",
    "meta-share",
    "cc-by-nd",
    "gpl",
    "lgpl",
    "agpl",
    "all rights reserved",
    "unknown",
    "research-only",
)

ALLOWED_AUDIO_LICENSES: frozenset[str] = frozenset(
    {
        "cc0-1.0",
        "cc0",
        "cc-by-4.0",
        "cc-by-3.0",
        "mit",
        "apache-2.0",
    }
)

TINYASR_SUPPORTED_PUNCT: frozenset[str] = frozenset(" ,.?!-'")
_SPACE_RE = re.compile(r"\s+")
_SPACE_BEFORE_PUNCT_RE = re.compile(r"\s+([,.?!])")
_NOISE_MARKER_RE = re.compile(
    r"(<[^>]+>|\[(?:noise|laughter|music|applause|inaudible|unk|sil)\]|"
    r"\((?:unverständlich|unverstaendlich|lachen|applaus|musik|noise)\)|\*{2,})",
    re.IGNORECASE,
)
_CHAR_MAP: dict[int, str] = str.maketrans(
    {
        "\u2019": "'",
        "\u2018": " ",
        "\u02bc": "'",
        "`": " ",
        "\u2013": "-",
        "\u2014": "-",
        "\u2212": "-",
        "\u2010": "-",
        "\u2011": "-",
        "\u2026": ".",
        ";": ",",
        ":": ",",
        '"': " ",
        "\u201e": " ",
        "\u201c": " ",
        "\u201d": " ",
        "\u00ab": " ",
        "\u00bb": " ",
        "(": " ",
        ")": " ",
        "[": " ",
        "]": " ",
    }
)
_OUTER_QUOTE_RE = re.compile(r"(?:(?<=\s)|^)'+|'+(?=\s|$|[,.?!])")
_NORM_WORDS_RE = re.compile(r"[^a-z0-9äöüß\s]")


def is_audio_corpus_allowed(corpus_id: str, license_tag: str) -> bool:
    cid = (corpus_id or "").strip().lower()
    lic = (license_tag or "").strip().lower()
    if not cid or not lic:
        return False
    if any(m in cid for m in BLOCKED_AUDIO_CORPUS_MARKERS):
        return False
    if any(m in lic for m in BLOCKED_LICENSE_MARKERS):
        return False
    return lic in ALLOWED_AUDIO_LICENSES


def assert_corpus_allowed(corpus_id: str, license_tag: str) -> None:
    if not is_audio_corpus_allowed(corpus_id, license_tag):
        raise ValueError(
            f"Blocked audio corpus {corpus_id!r} with license {license_tag!r}: "
            "only verified CC0 / CC-BY-4.0 / MIT / Apache-2.0 datasets are permitted."
        )


def sanitize_for_tinyasr_vocab(text: str, language: str = "de") -> str:
    """Clean transcript while preserving true German casing, 'ß', digits, and ',.?!-'."""
    s = unicodedata.normalize("NFC", text or "")
    s = _NOISE_MARKER_RE.sub(" ", s)
    s = s.replace("&", " und " if language.lower().startswith("de") else " and ")
    s = s.translate(_CHAR_MAP)
    s = _OUTER_QUOTE_RE.sub(" ", s)
    out_chars: list[str] = []
    for ch in s:
        if ch.isalnum() or ch in TINYASR_SUPPORTED_PUNCT:
            out_chars.append(ch)
        else:
            out_chars.append(" ")
    s = "".join(out_chars)
    s = _SPACE_RE.sub(" ", s).strip()
    s = _SPACE_BEFORE_PUNCT_RE.sub(r"\1", s)
    s = re.sub(r"([,.?!])\s*([,.?!])+", r"\1", s)
    s = re.sub(r"^[\s,.?!-]+", "", s).strip()
    return s


def _canonical_word_tokens(text: str) -> list[str]:
    low = unicodedata.normalize("NFC", text or "").lower().replace("ß", "ss")
    low = _NORM_WORDS_RE.sub(" ", low)
    return [w for w in low.split() if w]


def is_word_exact_restoration(raw_lowercase_ref: str, restored_cased_punct: str) -> bool:
    """Accept Parakeet/BiDE-restored MLS-DE transcripts ONLY when every word matches 1:1.

    Allows 'ss' <-> 'ß' orthography restoration and added capitalization/punctuation,
    while rejecting any insertion, deletion, substitution, or number rewrite.
    """
    if not raw_lowercase_ref or not restored_cased_punct:
        return False
    clean_restored = sanitize_for_tinyasr_vocab(restored_cased_punct, language="de")
    if not clean_restored or not any(ch.isupper() for ch in clean_restored):
        return False
    ref_toks = _canonical_word_tokens(raw_lowercase_ref)
    hyp_toks = _canonical_word_tokens(clean_restored)
    return len(ref_toks) >= 2 and ref_toks == hyp_toks


@dataclass(frozen=True)
class ZapformerDachConfig:
    recipe: str = "zapformer_v10"
    langs: tuple[str, ...] = ("de", "en")
    tokenizer_size_per_lang: int = 1024
    sample_rate_hz: int = 16000
    max_duration_sec: float = 30.5
    ab_compare_steps: int = 3000
    full_steps: int = 24000
    cooldown_steps: int = 3500
    qat_steps: int = 1500
    qat_scheme: str = "all=4g64,join=8,dec=8,embed=8"
    pause_temp_c: int = 80
    resume_temp_c: int = 72

    def to_recipe_json(self) -> str:
        payload = {
            "recipe": self.recipe,
            "tokenizer_size": self.tokenizer_size_per_lang,
            "env": {
                "V5_MIXED_SPLIT": "1",
                "V5_MAX_CUTS": "320",
            },
            "args": {
                "causal": 1,
                "use-ctc": 0,
                "am-scale": 0.25,
                "lm-scale": 0.0,
                "use-transducer": 1,
                "use-attention-decoder": 0,
                "on-the-fly-feats": 1,
                "enable-musan": 0,
                "num-workers": 8,
                "use-bf16": 1,
                "base-lr": 0.03,
                "lr-batches": 3000,
                "lr-epochs": 1.0,
                "keep-last-k": 12,
                "average-period": 100,
                "v5-max-dur": self.max_duration_sec,
                "v5-strip-ellipsis": 1,
                "lang-dec": 1,
                "lang-lr-scale": 1.0,
                "tdt-durations": "0,1,2,3,4",
                "tdt-sigma": 0.05,
                "tdt-simple-scale": 0.2,
                "tdt-prune-range": 0,
                "tdt-lr-scale": 1.0,
                "tdt-joiner-lr-scale": 2.0,
                "chunk-size": "16,32,64,-1",
                "left-context-frames": "64,128,256,-1",
                "lab-muon": 0,
                "v9-rank-shard": 1,
                "v9-manual-gc": 50,
                "v9-ddp-static": 0,
                "use-zapformer": 1,
                "zap-aux-loss-scale": 0.05,
                "zap-feedforward-multiple": "4,4,3,4",
                "downsampling-factor": "1,2,4,2",
                "num-encoder-layers": "3,4,12,4",
                "encoder-dim": "256,384,512,384",
                "encoder-unmasked-dim": "256,384,512,384",
                "feedforward-dim": "1024,1536,1536,1536",
                "num-heads": "4,4,4,4",
                "query-head-dim": 48,
                "value-head-dim": 64,
                "pos-head-dim": 4,
                "cnn-module-kernel": "31,31,0,31",
                "context-size": 6,
                "dec-conv2-k": 4,
                "dec-conv2-lr-scale": 1.0,
                "lstm-hidden": 0,
                "zap-compile-enc": 0,
            },
            "opendictate_meta": asdict(self),
        }
        return json.dumps(payload, indent=2)
