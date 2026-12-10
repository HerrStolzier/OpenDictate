"""Configuration, WSD schedule, license firewall, shard IO, and thermal guard.

Pure Python standard library only so all invariants can be verified offline in CI
without PyTorch or GPU drivers.
"""

from __future__ import annotations

from array import array
import math
import struct
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Iterable

SHARD_MAGIC = b"ODTM"
SHARD_VERSION = 1
SHARD_HEADER_STRUCT = struct.Struct("<4sIIQ")  # magic, version, vocab_size, token_count

# Strict license firewall: only permissive, commercial-safe licenses without
# Share-Alike (SA), Non-Commercial (NC), or copyleft obligations.
ALLOWED_LICENSES = frozenset(
    {
        "odc-by-1.0",
        "odc-by",
        "cc0-1.0",
        "cc0",
        "cc-pdm-1.0",
        "cc-pdm",
        "pdm-1.0",
        "cc-by-4.0",
        "cc-by-4.0-de",
        "cc-by-3.0",
        "cc-by-3.0-de",
        "cc-by-2.5",
        "cc-by-2.0",
        "apache-2.0",
        "mit",
        "bsd-2-clause",
        "bsd-3-clause",
        "public-domain",
    }
)

BLOCKED_LICENSE_MARKERS = (
    "sa",
    "share-alike",
    "sharealike",
    "nc",
    "non-commercial",
    "noncommercial",
    "nd",
    "noderivs",
    "gpl",
    "agpl",
    "lgpl",
    "proprietary",
    "all rights reserved",
    "unknown",
)


@dataclass(frozen=True)
class ModelConfig:
    """OpenDictate-DE-38M: pure Llama-GQA architecture (~37.9M params)."""

    vocab_size: int = 32_768
    d_model: int = 512
    n_layers: int = 7
    n_heads: int = 8
    n_kv_heads: int = 2
    d_ff: int = 1_536
    max_seq_len: int = 64
    rope_theta: float = 10_000.0
    rms_norm_eps: float = 1e-5
    tie_word_embeddings: bool = True

    def validate(self) -> None:
        if self.vocab_size <= 0 or self.vocab_size > 65_535:
            raise ValueError("vocab_size must fit in uint16 (1..65535)")
        if self.d_model % self.n_heads != 0:
            raise ValueError("d_model must be divisible by n_heads")
        if self.n_heads % self.n_kv_heads != 0:
            raise ValueError("n_heads must be divisible by n_kv_heads")
        if self.n_layers <= 0 or self.d_ff <= 0 or self.max_seq_len <= 1:
            raise ValueError("n_layers, d_ff, and max_seq_len must be positive")

    @property
    def head_dim(self) -> int:
        return self.d_model // self.n_heads

    @property
    def kv_dim(self) -> int:
        return self.n_kv_heads * self.head_dim

    def parameter_count(self) -> int:
        """Exact trainable parameter count (bias-free Llama-GQA)."""
        self.validate()
        embed = self.vocab_size * self.d_model
        lm_head = 0 if self.tie_word_embeddings else embed
        attn = self.d_model * self.d_model * 2 + 2 * self.d_model * self.kv_dim
        mlp = 3 * self.d_model * self.d_ff
        norms = 2 * self.d_model
        final_norm = self.d_model
        return embed + lm_head + self.n_layers * (attn + mlp + norms) + final_norm

    def to_dict(self) -> dict:
        data = asdict(self)
        data["parameter_count"] = self.parameter_count()
        return data


@dataclass(frozen=True)
class WSDConfig:
    """Warmup -> Stable -> 1-sqrt Cooldown learning rate schedule."""

    max_lr: float = 1.2e-3
    min_lr: float = 3.0e-5
    total_steps: int = 40_000
    warmup_steps: int = 1_000
    cooldown_steps: int = 6_000

    def validate(self) -> None:
        if self.max_lr <= 0 or self.min_lr < 0 or self.min_lr > self.max_lr:
            raise ValueError("invalid learning-rate bounds")
        if self.total_steps <= 0 or self.warmup_steps < 0 or self.cooldown_steps < 0:
            raise ValueError("steps must be non-negative and total_steps > 0")
        if self.warmup_steps + self.cooldown_steps > self.total_steps:
            raise ValueError("warmup_steps + cooldown_steps cannot exceed total_steps")

    @property
    def cooldown_start_step(self) -> int:
        return self.total_steps - self.cooldown_steps

    def lr_at(self, step: int) -> float:
        """Return learning rate at 0-based optimizer step."""
        self.validate()
        if step < 0:
            raise ValueError("step must be non-negative")
        if self.warmup_steps > 0 and step < self.warmup_steps:
            return self.max_lr * (step + 1) / self.warmup_steps
        if step < self.cooldown_start_step or self.cooldown_steps == 0:
            return self.max_lr
        if step >= self.total_steps:
            return self.min_lr
        # 1 - sqrt decay (matches modern WSD recipes used for small LMs).
        progress = (step - self.cooldown_start_step) / self.cooldown_steps
        decay = 1.0 - math.sqrt(min(max(progress, 0.0), 1.0))
        return self.min_lr + (self.max_lr - self.min_lr) * decay

    def is_cooldown(self, step: int) -> bool:
        return self.cooldown_steps > 0 and step >= self.cooldown_start_step


def normalize_license(raw: str | None) -> str:
    if not raw or not isinstance(raw, str):
        return ""
    cleaned = raw.strip().lower()
    for prefix in ("https://spdx.org/licenses/", "http://spdx.org/licenses/"):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix) :]
            break
    if cleaned.endswith(".html"):
        cleaned = cleaned[:-5]
    cleaned = cleaned.strip("/").replace("_", "-").replace(" ", "-")
    while "--" in cleaned:
        cleaned = cleaned.replace("--", "-")
    return cleaned


def is_license_allowed(raw: str | list[str] | tuple[str, ...] | None) -> tuple[bool, str]:
    """Check whether a dataset or document license (string or SPDX list) passes the firewall."""
    if isinstance(raw, (list, tuple)):
        if not raw:
            return False, "missing license"
        normalized: list[str] = []
        for entry in raw:
            ok, detail = is_license_allowed(entry)
            if not ok:
                return False, detail
            normalized.append(detail)
        return True, ",".join(normalized)
    norm = normalize_license(raw)
    if not norm:
        return False, "missing license"
    tokens = set(norm.replace("/", "-").split("-"))
    for marker in BLOCKED_LICENSE_MARKERS:
        if "-" in marker or " " in marker:
            if marker.replace(" ", "-") in norm:
                return False, f"blocked license marker: {marker}"
        elif marker in tokens:
            return False, f"blocked license marker: {marker}"
    if norm in ALLOWED_LICENSES:
        return True, norm
    return False, f"license not on allowlist: {norm}"


def write_uint16_shard(path: Path, tokens: Iterable[int], vocab_size: int) -> int:
    """Write a binary uint16 token shard with header; refuses to overwrite existing files."""
    if vocab_size <= 0 or vocab_size > 65_535:
        raise ValueError("vocab_size must fit in uint16")
    if isinstance(tokens, array) and tokens.typecode == "H":
        buf = array("H", tokens) if sys.byteorder != "little" else tokens
        if buf and max(buf) >= vocab_size:
            raise ValueError(f"token out of range 0..{vocab_size - 1}")
    else:
        buf = array("H")
        for tok in tokens:
            if tok < 0 or tok >= vocab_size:
                raise ValueError(f"token {tok} out of range 0..{vocab_size - 1}")
            buf.append(tok)
    if sys.byteorder != "little":
        buf = array("H", buf)
        buf.byteswap()
    header = SHARD_HEADER_STRUCT.pack(SHARD_MAGIC, SHARD_VERSION, vocab_size, len(buf))
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("xb") as handle:
        handle.write(header)
        buf.tofile(handle)
    return len(buf)


def read_uint16_shard(path: Path) -> tuple[int, list[int]]:
    """Read and validate a binary uint16 token shard."""
    raw = path.read_bytes()
    if len(raw) < SHARD_HEADER_STRUCT.size:
        raise ValueError(f"{path}: truncated shard header")
    magic, version, vocab_size, count = SHARD_HEADER_STRUCT.unpack_from(raw, 0)
    if magic != SHARD_MAGIC or version != SHARD_VERSION:
        raise ValueError(f"{path}: unsupported shard header {magic!r} v{version}")
    expected_bytes = SHARD_HEADER_STRUCT.size + count * 2
    if len(raw) != expected_bytes:
        raise ValueError(f"{path}: size mismatch ({len(raw)} != {expected_bytes})")
    tokens = list(struct.unpack_from(f"<{count}H", raw, SHARD_HEADER_STRUCT.size)) if count else []
    return vocab_size, tokens


def shard_rank_owner(shard_index: int, world_size: int) -> int:
    """Deterministic round-robin shard assignment across cluster ranks."""
    if shard_index < 0 or world_size <= 0:
        raise ValueError("shard_index must be >= 0 and world_size > 0")
    return shard_index % world_size


@dataclass
class ThermalGuard:
    """Hysteresis thermal guard matching the 80 C DGX Spark cluster safety limit."""

    pause_temp_c: int = 80
    resume_temp_c: int = 72
    max_consecutive_pauses: int = 6
    paused: bool = False
    consecutive_pauses: int = 0

    def evaluate(self, max_cluster_temp_c: int) -> str:
        """Return 'continue', 'cooldown', or 'abort' given cluster-wide max GPU temp."""
        if max_cluster_temp_c >= self.pause_temp_c:
            self.paused = True
            self.consecutive_pauses += 1
            if self.consecutive_pauses >= self.max_consecutive_pauses:
                return "abort"
            return "cooldown"
        if self.paused:
            if max_cluster_temp_c <= self.resume_temp_c:
                self.paused = False
                self.consecutive_pauses = 0
                return "continue"
            return "cooldown"
        self.consecutive_pauses = 0
        return "continue"
