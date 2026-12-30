"""Configuration and commercial-safe audio license firewall for OpenDictate Parakeet-DACH.

Enforces two layers of protection before any speech corpus enters fine-tuning:
1. Known non-commercial or misleadingly tagged audio corpora (e.g. STT4SG-350,
   SDS-200, Emilia main set, GigaSpeech, TED-LIUM) are blocked by corpus ID even
   if a mirror carries a permissive Hugging Face tag.
2. Only verified commercial-safe licenses (CC0-1.0, CC-BY-4.0, MIT, Apache-2.0)
   are admitted; share-alike (CC-BY-SA), non-commercial (CC-BY-NC), no-deriv
   (CC-BY-ND), and unlabelled corpora are rejected.
"""

from __future__ import annotations

import re
import unicodedata
from dataclasses import dataclass

# Known speech corpora with non-commercial or restricted access terms, including
# repos whose Hugging Face card tag can appear permissive at first glance.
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

_SPACE_RE = re.compile(r"\s+")
_SPACE_BEFORE_PUNCT_RE = re.compile(r"\s+([,.;:!?])")
_SPACE_AFTER_OPEN_PAREN_RE = re.compile(r"([(\[{])\s+")
_SPACE_BEFORE_CLOSE_PAREN_RE = re.compile(r"\s+([)\]}])")
_NOISE_MARKER_RE = re.compile(
    r"(<[^>]+>|\[(?:noise|laughter|music|applause|inaudible|unk|sil)\]|"
    r"\((?:unverständlich|unverstaendlich|lachen|applaus|musik|noise)\)|\*{2,})",
    re.IGNORECASE,
)
_LEAK_PUNCT_RE = re.compile(r"[^\w\säöüÄÖÜß-]", re.UNICODE)

# Audited directly from nvidia/parakeet-tdt-0.6b-v3's 8,192-token SentencePiece vocab.
# Characters outside alnum + this set encode to <unk> ('⁇'), teaching the model to emit '⁇'.
PARAKEET_SUPPORTED_NON_ALNUM: frozenset[str] = frozenset(" !$%',-./:?¡£¿€")
_PARAKEET_CHAR_REPLACEMENTS: dict[int, str] = str.maketrans(
    {
        "\u2019": "'",  # right single quotation mark / curly apostrophe (don't, geht's)
        "\u2018": " ",  # left single quotation mark (German closing ‚…‘ / English opening ‘…’)
        "\u02bc": "'",  # modifier letter apostrophe
        "`": " ",
        "\u2013": "-",  # en dash
        "\u2014": "-",  # em dash
        "\u2212": "-",  # minus sign
        "\u2010": "-",  # hyphen
        "\u2011": "-",  # non-breaking hyphen
        "\u2026": "...",  # horizontal ellipsis
        ";": ",",
        '"': " ",
        "\u201e": " ",  # German opening quote „
        "\u201c": " ",  # opening double quote “
        "\u201d": " ",  # closing double quote ”
        "\u00ab": " ",  # «
        "\u00bb": " ",  # »
        "\u201a": " ",  # ‚
        "\u2039": " ",  # ‹
        "\u203a": " ",  # ›
        "(": " ",
        ")": " ",
        "[": " ",
        "]": " ",
        "{": " ",
        "}": " ",
    }
)
_REPEATED_PUNCT_RE = re.compile(r"([,;:])\s*([,;:])+")
_OUTER_SINGLE_QUOTE_RE = re.compile(r"(?:(?<=\s)|^)'+|'+(?=\s|$|[,.:!?])")


def sanitize_for_parakeet_vocab(text: str, language: str = "de") -> str:
    """Normalize or strip punctuation absent from Parakeet-TDT-0.6B-v3 so zero <unk> ('⁇') enter training."""
    cleaned = clean_transcript(text)
    amp_word = " und " if language.lower().startswith("de") else " and "
    cleaned = cleaned.replace("&", amp_word)
    cleaned = cleaned.translate(_PARAKEET_CHAR_REPLACEMENTS)
    cleaned = _OUTER_SINGLE_QUOTE_RE.sub(" ", cleaned)
    cleaned = _SPACE_RE.sub(" ", cleaned).strip()
    cleaned = _SPACE_BEFORE_PUNCT_RE.sub(r"\1", cleaned)
    cleaned = _REPEATED_PUNCT_RE.sub(r"\1", cleaned)
    cleaned = cleaned.strip(" -")
    return _SPACE_RE.sub(" ", cleaned).strip()


def has_unsupported_parakeet_chars(text: str) -> bool:
    """Return True if text contains any character outside Parakeet-TDT-0.6B-v3's supported set."""
    if not text or "⁇" in text or "<unk>" in text.lower():
        return True
    for ch in text:
        if ch.isalnum() or ch in PARAKEET_SUPPORTED_NON_ALNUM:
            continue
        return True
    return False


def _normalize(value: str) -> str:
    cleaned = value.strip().lower().replace("_", "-").replace(" ", "-")
    for prefix in ("https://spdx.org/licenses/", "http://spdx.org/licenses/"):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix) :]
    if cleaned.endswith(".html"):
        cleaned = cleaned[:-5]
    return cleaned


def is_audio_corpus_allowed(corpus_id: str | None, raw_license: str | None) -> tuple[bool, str]:
    """Return (allowed, reason) under OpenDictate's strict commercial-safe audio firewall."""
    if not corpus_id or not corpus_id.strip():
        return False, "missing corpus id"
    cid = _normalize(corpus_id)
    for blocked_id in BLOCKED_AUDIO_CORPUS_MARKERS:
        if blocked_id in cid:
            return False, f"blocked non-commercial/restricted corpus {blocked_id!r}"

    if not raw_license or not raw_license.strip():
        return False, "missing or empty license"
    lic = _normalize(raw_license)
    for marker in BLOCKED_LICENSE_MARKERS:
        if marker in lic or marker.replace(" ", "-") in lic:
            return False, f"blocked license marker {marker!r} in {raw_license!r}"
    if lic in ALLOWED_AUDIO_LICENSES:
        return True, lic
    return False, f"license {raw_license!r} not in verified commercial-safe audio allowlist"


def clean_transcript(text: str, source_id: str = "") -> str:
    """Clean ASR reference text while strictly preserving German ß, umlauts, casing, and punctuation.

    Fixes TUDA-De / tokenized punctuation artifacts (e.g. 'Kinder .' -> 'Kinder.',
    'Hallo , wie geht es ?' -> 'Hallo, wie geht es?') without touching decimals or times.
    """
    _ = source_id
    cleaned = unicodedata.normalize("NFC", text)
    cleaned = cleaned.replace("\u00a0", " ").replace("\u202f", " ").replace("\u2009", " ")
    cleaned = _SPACE_RE.sub(" ", cleaned).strip()
    cleaned = _SPACE_BEFORE_PUNCT_RE.sub(r"\1", cleaned)
    cleaned = _SPACE_AFTER_OPEN_PAREN_RE.sub(r"\1", cleaned)
    cleaned = _SPACE_BEFORE_CLOSE_PAREN_RE.sub(r"\1", cleaned)
    return _SPACE_RE.sub(" ", cleaned).strip()


def is_valid_training_transcript(
    text: str,
    *,
    require_casing: bool = True,
    min_chars: int = 2,
    max_chars: int = 280,
) -> bool:
    """Reject empty, noisy, overlong (OOM risk in TDT loss), or uncapitalized transcripts."""
    if not text or len(text) < min_chars or len(text) > max_chars:
        return False
    if _NOISE_MARKER_RE.search(text):
        return False
    if not any(ch.isalpha() for ch in text):
        return False
    if require_casing:
        words = text.split()
        if len(words) >= 6 and not any(ch.isupper() for ch in text):
            return False
    return True


def normalize_for_leakage(text: str) -> str:
    """Canonical text key used to block held-out eval utterances from entering train/val."""
    cleaned = _LEAK_PUNCT_RE.sub(" ", unicodedata.normalize("NFC", text).casefold())
    return _SPACE_RE.sub(" ", cleaned).strip()


@dataclass(frozen=True)
class AudioCorpusSpec:
    corpus_id: str
    language: str
    license: str
    approx_hours: int
    target_share: float
    attribution: str
    hf_repo: str | None = None
    hf_config: str | None = None
    hf_split: str = "train"
    text_fields: tuple[str, ...] = ("raw_text", "raw_transcription", "sentence", "text", "transcription")
    audio_field: str = "audio"
    has_true_casing_and_punct: bool = True


# Broad commercial-safe DACH + English-replay reference catalog (for attribution & planning).
DACH_AUDIO_SOURCES: tuple[AudioCorpusSpec, ...] = (
    AudioCorpusSpec(
        corpus_id="mozilla-common-voice-de",
        language="de",
        license="CC0-1.0",
        approx_hours=1300,
        target_share=0.35,
        attribution="Mozilla Common Voice German, CC0-1.0 (no speaker identification or re-hosting)",
    ),
    AudioCorpusSpec(
        corpus_id="multilingual-librispeech-de",
        language="de",
        license="CC-BY-4.0",
        approx_hours=1960,
        target_share=0.23,
        attribution="Multilingual LibriSpeech German (Pratap et al.), CC-BY-4.0",
        hf_repo="facebook/multilingual_librispeech",
        hf_config="german",
        has_true_casing_and_punct=False,
    ),
    AudioCorpusSpec(
        corpus_id="voxpopuli-de-cc0",
        language="de",
        license="CC0-1.0",
        approx_hours=280,
        target_share=0.12,
        attribution="VoxPopuli German transcribed subset (European Parliament), CC0-1.0",
        hf_repo="facebook/voxpopuli",
        hf_config="de",
        text_fields=("raw_text",),
    ),
    AudioCorpusSpec(
        corpus_id="uhhlt/Tuda-De",
        language="de",
        license="CC-BY-4.0",
        approx_hours=127,
        target_share=0.10,
        attribution="TUDA-De German Distant Speech Corpus (University of Hamburg), CC-BY-4.0",
        hf_repo="uhhlt/Tuda-De",
        hf_config=None,
        text_fields=("text", "sentence"),
    ),
    AudioCorpusSpec(
        corpus_id="swiss-parliaments-corpus",
        language="de-CH",
        license="MIT",
        approx_hours=176,
        target_share=0.08,
        attribution="Swiss Parliaments Corpus (SPC, Bernese Swiss German -> Standard German), MIT",
        hf_repo="i4ds/SPC",
        hf_config=None,
        text_fields=("sentence", "text"),
    ),
    AudioCorpusSpec(
        corpus_id="common-voice-en-replay",
        language="en",
        license="CC0-1.0",
        approx_hours=300,
        target_share=0.12,
        attribution="English replay subset (Common Voice / VoxPopuli EN, CC0-1.0) to preserve Denglisch & multilingual accuracy",
        hf_repo="facebook/voxpopuli",
        hf_config="en",
        text_fields=("raw_text",),
    ),
)

# Verified, unauthenticated Hugging Face Parquet sources WITH true orthographic casing & punctuation.
# Intentionally excludes MLS-DE (lowercase/unpunctuated) to preserve German capitalization, periods, and ß.
# Swiss German SPC is capped at 10% so Swiss 'ss' spelling does not override German 'ß'.
STREAMING_DACH_SOURCES: tuple[AudioCorpusSpec, ...] = (
    AudioCorpusSpec(
        corpus_id="voxpopuli-de-cc0",
        language="de",
        license="CC0-1.0",
        approx_hours=280,
        target_share=0.48,
        attribution="VoxPopuli German (European Parliament, raw_text), CC0-1.0",
        hf_repo="facebook/voxpopuli",
        hf_config="de",
        hf_split="train",
        text_fields=("raw_text",),
    ),
    AudioCorpusSpec(
        corpus_id="uhhlt/Tuda-De",
        language="de",
        license="CC-BY-4.0",
        approx_hours=127,
        target_share=0.24,
        attribution="TUDA-De German Distant Speech Corpus (University of Hamburg), CC-BY-4.0",
        hf_repo="uhhlt/Tuda-De",
        hf_config=None,
        hf_split="train",
        text_fields=("text", "sentence"),
    ),
    AudioCorpusSpec(
        corpus_id="swiss-parliaments-corpus",
        language="de-CH",
        license="CC-BY-4.0",
        approx_hours=176,
        target_share=0.10,
        attribution="Swiss Parliaments Corpus segmented (i4ds/spc_r_segmented, FHNW, 8-16s Swiss German -> Standard German), CC-BY-4.0",
        hf_repo="i4ds/spc_r_segmented",
        hf_config=None,
        hf_split="train",
        text_fields=("sentence", "text"),
    ),
    AudioCorpusSpec(
        corpus_id="fleurs-de-train",
        language="de",
        license="CC-BY-4.0",
        approx_hours=8,
        target_share=0.04,
        attribution="Google FLEURS German (train split only; test strictly held out), CC-BY-4.0",
        hf_repo="google/fleurs",
        hf_config="de_de",
        hf_split="train",
        text_fields=("raw_transcription", "transcription"),
    ),
    AudioCorpusSpec(
        corpus_id="voxpopuli-en-replay",
        language="en",
        license="CC0-1.0",
        approx_hours=540,
        target_share=0.12,
        attribution="VoxPopuli English replay (European Parliament, raw_text), CC0-1.0",
        hf_repo="facebook/voxpopuli",
        hf_config="en",
        hf_split="train",
        text_fields=("raw_text",),
    ),
    AudioCorpusSpec(
        corpus_id="fleurs-en-train-replay",
        language="en",
        license="CC-BY-4.0",
        approx_hours=7,
        target_share=0.02,
        attribution="Google FLEURS English replay (train split only; test strictly held out), CC-BY-4.0",
        hf_repo="google/fleurs",
        hf_config="en_us",
        hf_split="train",
        text_fields=("raw_transcription", "transcription"),
    ),
)

# v2 DACH everyday + dialect mix (~600-800h target, 100% CC0-1.0 / CC-BY-4.0, NO MLS-DE).
# Adds Mozilla Common Voice 22 DE (CC0-1.0, incl. Austrian & Swiss everyday German), scales
# i4ds/spc_r_segmented Swiss German ~6x, and shrinks stiff EU-parliament VoxPopuli DE to 8%.
V2_DACH_SOURCES: tuple[AudioCorpusSpec, ...] = (
    AudioCorpusSpec(
        corpus_id="common-voice-22-de",
        language="de",
        license="CC0-1.0",
        approx_hours=1395,
        target_share=0.45,
        attribution="Mozilla Common Voice 22.0 German (incl. Austrian & Swiss accents, via fsicoli/common_voice_22_0), CC0-1.0",
        hf_repo="fsicoli/common_voice_22_0",
        hf_config="de",
        hf_split="train",
        text_fields=("sentence",),
    ),
    AudioCorpusSpec(
        corpus_id="swiss-parliaments-corpus",
        language="de-CH",
        license="CC-BY-4.0",
        approx_hours=200,
        target_share=0.18,
        attribution="Swiss Parliaments Corpus segmented (i4ds/spc_r_segmented, FHNW, 8-16s Swiss German -> Standard German), CC-BY-4.0",
        hf_repo="i4ds/spc_r_segmented",
        hf_config=None,
        hf_split="train",
        text_fields=("sentence", "text"),
    ),
    AudioCorpusSpec(
        corpus_id="uhhlt/Tuda-De",
        language="de",
        license="CC-BY-4.0",
        approx_hours=127,
        target_share=0.16,
        attribution="TUDA-De German Distant Speech Corpus (University of Hamburg), CC-BY-4.0",
        hf_repo="uhhlt/Tuda-De",
        hf_config=None,
        hf_split="train",
        text_fields=("text", "sentence"),
    ),
    AudioCorpusSpec(
        corpus_id="voxpopuli-de-cc0",
        language="de",
        license="CC0-1.0",
        approx_hours=280,
        target_share=0.08,
        attribution="VoxPopuli German (European Parliament, raw_text), CC0-1.0",
        hf_repo="facebook/voxpopuli",
        hf_config="de",
        hf_split="train",
        text_fields=("raw_text",),
    ),
    AudioCorpusSpec(
        corpus_id="fleurs-de-train",
        language="de",
        license="CC-BY-4.0",
        approx_hours=8,
        target_share=0.015,
        attribution="Google FLEURS German (train split only; test strictly held out), CC-BY-4.0",
        hf_repo="google/fleurs",
        hf_config="de_de",
        hf_split="train",
        text_fields=("raw_transcription", "transcription"),
    ),
    AudioCorpusSpec(
        corpus_id="voxpopuli-en-replay",
        language="en",
        license="CC0-1.0",
        approx_hours=540,
        target_share=0.105,
        attribution="VoxPopuli English replay (European Parliament, raw_text), CC0-1.0",
        hf_repo="facebook/voxpopuli",
        hf_config="en",
        hf_split="train",
        text_fields=("raw_text",),
    ),
    AudioCorpusSpec(
        corpus_id="fleurs-en-train-replay",
        language="en",
        license="CC-BY-4.0",
        approx_hours=7,
        target_share=0.01,
        attribution="Google FLEURS English replay (train split only; test strictly held out), CC-BY-4.0",
        hf_repo="google/fleurs",
        hf_config="en_us",
        hf_split="train",
        text_fields=("raw_transcription", "transcription"),
    ),
)


@dataclass(frozen=True)
class ParakeetFineTuneConfig:
    base_model: str = "nvidia/parakeet-tdt-0.6b-v3"
    base_license: str = "CC-BY-4.0"
    sample_rate_hz: int = 16_000
    min_duration_s: float = 1.0
    max_duration_s: float = 18.0
    precision: str = "bf16-mixed"
    max_lr: float = 1e-4
    min_lr: float = 1e-6
    warmup_ratio: float = 0.10
    weight_decay: float = 1e-3
    epochs: int = 2
    batch_size: int = 8
    accumulate_grad_batches: int = 2
    use_lhotse: bool = False
    batch_duration_s: float = 180.0
    val_check_interval: float = 0.5
    gradient_clip_val: float = 1.0
    pause_temp_c: int = 80
    resume_temp_c: int = 72
    keep_punctuation_and_casing: bool = True

    def validate(self) -> None:
        if self.sample_rate_hz != 16_000:
            raise ValueError("Parakeet FastConformer expects 16000 Hz mono audio")
        if not (0.2 <= self.min_duration_s < self.max_duration_s <= 25.0):
            raise ValueError("audio duration bounds must satisfy 0.2 <= min < max <= 25.0 seconds")
        if self.max_lr <= self.min_lr or self.min_lr <= 0:
            raise ValueError("max_lr must be greater than min_lr > 0")
        if not (0.0 <= self.warmup_ratio < 0.5):
            raise ValueError("warmup_ratio must be in [0.0, 0.5)")
        if self.epochs <= 0:
            raise ValueError("epochs must be positive")
        if self.batch_size <= 0 or self.accumulate_grad_batches <= 0:
            raise ValueError("batch_size and accumulate_grad_batches must be positive")
        if self.batch_duration_s < self.max_duration_s:
            raise ValueError("batch_duration_s must be at least max_duration_s")
        if not (0.0 < self.val_check_interval <= 1.0):
            raise ValueError("val_check_interval must be in (0.0, 1.0]")
        if not (50 <= self.pause_temp_c <= 85):
            raise ValueError("pause_temp_c must be between 50 and 85 C")
        if not (40 <= self.resume_temp_c < self.pause_temp_c):
            raise ValueError("resume_temp_c must be between 40 C and pause_temp_c")
