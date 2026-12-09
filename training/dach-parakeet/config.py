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


@dataclass(frozen=True)
class AudioCorpusSpec:
    corpus_id: str
    language: str
    license: str
    approx_hours: int
    target_share: float
    attribution: str


# Verified commercial-safe DACH + English-replay fine-tuning mix.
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
    ),
    AudioCorpusSpec(
        corpus_id="voxpopuli-de-cc0",
        language="de",
        license="CC0-1.0",
        approx_hours=280,
        target_share=0.12,
        attribution="VoxPopuli German transcribed subset (European Parliament), CC0-1.0",
    ),
    AudioCorpusSpec(
        corpus_id="uhhlt/Tuda-De",
        language="de",
        license="CC-BY-4.0",
        approx_hours=127,
        target_share=0.10,
        attribution="TUDA-De German Distant Speech Corpus (University of Hamburg), CC-BY-4.0",
    ),
    AudioCorpusSpec(
        corpus_id="swiss-parliaments-corpus",
        language="de-CH",
        license="MIT",
        approx_hours=176,
        target_share=0.08,
        attribution="Swiss Parliaments Corpus (SPC, Bernese Swiss German -> Standard German), MIT",
    ),
    AudioCorpusSpec(
        corpus_id="common-voice-en-replay",
        language="en",
        license="CC0-1.0",
        approx_hours=300,
        target_share=0.12,
        attribution="English replay subset (Common Voice EN, CC0-1.0) to preserve Denglisch & multilingual accuracy",
    ),
)


@dataclass(frozen=True)
class ParakeetFineTuneConfig:
    base_model: str = "nvidia/parakeet-tdt-0.6b-v3"
    base_license: str = "CC-BY-4.0"
    sample_rate_hz: int = 16_000
    precision: str = "bf16"
    max_lr: float = 1e-4
    min_lr: float = 1e-6
    epochs: int = 3
    pause_temp_c: int = 80
    keep_punctuation_and_casing: bool = True

    def validate(self) -> None:
        if self.sample_rate_hz != 16_000:
            raise ValueError("Parakeet FastConformer expects 16000 Hz mono audio")
        if self.max_lr <= self.min_lr or self.min_lr <= 0:
            raise ValueError("max_lr must be greater than min_lr > 0")
        if self.epochs <= 0:
            raise ValueError("epochs must be positive")
        if not (50 <= self.pause_temp_c <= 85):
            raise ValueError("pause_temp_c must be between 50 and 85 C")
