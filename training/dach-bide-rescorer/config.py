"""Configuration and license firewall for OpenDictate-BiDE-48M (P-ELECTRA German ASR & Grammar Rescorer).

Pure Python standard library only so all invariants and parameter counts are offline-testable in CI.
"""

from __future__ import annotations

from dataclasses import asdict, dataclass

# Re-enforce OpenDictate's commercial-safe license firewall (blocks RAIL-M, CC-BY-SA, CC-BY-NC, GPL).
ALLOWED_LICENSES = frozenset(
    {
        "odc-by-1.0",
        "odc-by",
        "cc0-1.0",
        "cc0",
        "cc-pdm-1.0",
        "cc-by-4.0",
        "cc-by-3.0",
        "apache-2.0",
        "mit",
        "bsd-2-clause",
        "bsd-3-clause",
    }
)

BLOCKED_MARKERS = (
    "rail",
    "research-only",
    "sa",
    "share-alike",
    "nc",
    "non-commercial",
    "nd",
    "gpl",
    "agpl",
    "lgpl",
    "unknown",
)


@dataclass(frozen=True)
class BiDeConfig:
    """OpenDictate-BiDE-48M: Bidirectional RoPE-SwiGLU P-ELECTRA Discriminator (~47.6M params).

    Unlike BERT MLM (which requires L separate masked forward passes and a slow 32k output softmax),
    this bidirectional encoder ends in a 1-logit token plausibility head (`d_model -> 1`), scoring
    a batch of 4-6 full candidate sentences in ONE single pass (~6-10 ms in INT8 ONNX / FP16 Core ML).
    """

    vocab_size: int = 32_768
    d_model: int = 512
    n_layers: int = 9
    n_heads: int = 8
    n_kv_heads: int = 4
    d_ff: int = 1_536
    max_seq_len: int = 64
    rope_theta: float = 10_000.0
    rms_norm_eps: float = 1e-5

    def validate(self) -> None:
        if self.vocab_size <= 0 or self.vocab_size > 65_535:
            raise ValueError("vocab_size must fit in uint16")
        if self.d_model % self.n_heads != 0:
            raise ValueError("d_model must be divisible by n_heads")
        if self.n_heads % self.n_kv_heads != 0:
            raise ValueError("n_heads must be divisible by n_kv_heads")
        if self.n_layers <= 0 or self.d_ff <= 0 or self.max_seq_len < 16:
            raise ValueError("invalid layer/seq dimensions")

    @property
    def head_dim(self) -> int:
        return self.d_model // self.n_heads

    @property
    def kv_dim(self) -> int:
        return self.n_kv_heads * self.head_dim

    def parameter_count(self) -> int:
        self.validate()
        embed = self.vocab_size * self.d_model
        attn = self.d_model * self.d_model * 2 + 2 * self.d_model * self.kv_dim
        mlp = 3 * self.d_model * self.d_ff
        norms = 2 * self.d_model
        final_norm = self.d_model
        plausibility_head = self.d_model + 1  # Linear(d_model, 1, bias=True)
        return embed + self.n_layers * (attn + mlp + norms) + final_norm + plausibility_head

    def to_dict(self) -> dict:
        d = asdict(self)
        d["parameter_count"] = self.parameter_count()
        return d


def is_bide_source_allowed(raw_license: str | None) -> tuple[bool, str]:
    if not raw_license or not raw_license.strip():
        return False, "missing license"
    norm = raw_license.strip().lower().replace("_", "-").replace(" ", "-")
    tokens = set(norm.replace("/", "-").split("-"))
    for marker in BLOCKED_MARKERS:
        if "-" in marker:
            if marker in norm:
                return False, f"blocked license marker: {marker}"
        elif marker in tokens:
            return False, f"blocked license marker: {marker}"
    if norm in ALLOWED_LICENSES:
        return True, norm
    return False, f"license not on allowlist: {norm}"
