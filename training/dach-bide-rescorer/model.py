"""Pure PyTorch Bidirectional RoPE-SwiGLU P-ELECTRA Discriminator (`OpenDictate-BiDE-48M`).

Zero custom CUDA ops so the trained checkpoint exports cleanly to both dynamic-batch INT8 ONNX
(Android, Linux, Windows) and FP16 Core ML (iOS, macOS).
"""

from __future__ import annotations

import torch
import torch.nn as nn
import torch.nn.functional as F

from config import BiDeConfig


class RMSNorm(nn.Module):
    def __init__(self, dim: int, eps: float = 1e-5) -> None:
        super().__init__()
        self.eps = eps
        self.weight = nn.Parameter(torch.ones(dim))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        norm = torch.rsqrt(x.pow(2).mean(dim=-1, keepdim=True) + self.eps)
        return x * norm * self.weight


def precompute_rope_cos_sin(head_dim: int, max_seq_len: int, theta: float) -> tuple[torch.Tensor, torch.Tensor]:
    freqs = 1.0 / (theta ** (torch.arange(0, head_dim, 2, dtype=torch.float32) / head_dim))
    t = torch.arange(max_seq_len, dtype=torch.float32)
    angles = torch.outer(t, freqs)
    emb = torch.cat([angles, angles], dim=-1)
    return emb.cos()[None, None, :, :], emb.sin()[None, None, :, :]


def apply_rope(x: torch.Tensor, cos: torch.Tensor, sin: torch.Tensor) -> torch.Tensor:
    half = x.shape[-1] // 2
    x1, x2 = x[..., :half], x[..., half:]
    rotated = torch.cat([-x2, x1], dim=-1)
    seq_len = x.shape[2]
    return x * cos[:, :, :seq_len, :] + rotated * sin[:, :, :seq_len, :]


class BidirectionalGQA(nn.Module):
    def __init__(self, cfg: BiDeConfig) -> None:
        super().__init__()
        self.n_heads = cfg.n_heads
        self.n_kv_heads = cfg.n_kv_heads
        self.n_rep = cfg.n_heads // cfg.n_kv_heads
        self.head_dim = cfg.head_dim

        self.wq = nn.Linear(cfg.d_model, cfg.n_heads * self.head_dim, bias=False)
        self.wk = nn.Linear(cfg.d_model, cfg.n_kv_heads * self.head_dim, bias=False)
        self.wv = nn.Linear(cfg.d_model, cfg.n_kv_heads * self.head_dim, bias=False)
        self.wo = nn.Linear(cfg.n_heads * self.head_dim, cfg.d_model, bias=False)

    def forward(
        self,
        x: torch.Tensor,
        cos: torch.Tensor,
        sin: torch.Tensor,
        attn_bias: torch.Tensor | None,
    ) -> torch.Tensor:
        bsz, seqlen, _ = x.shape
        q = self.wq(x).view(bsz, seqlen, self.n_heads, self.head_dim).transpose(1, 2)
        k = self.wk(x).view(bsz, seqlen, self.n_kv_heads, self.head_dim).transpose(1, 2)
        v = self.wv(x).view(bsz, seqlen, self.n_kv_heads, self.head_dim).transpose(1, 2)

        q = apply_rope(q, cos, sin)
        k = apply_rope(k, cos, sin)

        if self.n_rep > 1:
            k = k.repeat_interleave(self.n_rep, dim=1)
            v = v.repeat_interleave(self.n_rep, dim=1)

        # Full BIDIRECTIONAL attention (is_causal=False) so token `t` sees both left AND right context!
        out = F.scaled_dot_product_attention(q, k, v, attn_mask=attn_bias, is_causal=False)
        out = out.transpose(1, 2).contiguous().view(bsz, seqlen, self.n_heads * self.head_dim)
        return self.wo(out)


class SwiGLU(nn.Module):
    def __init__(self, cfg: BiDeConfig) -> None:
        super().__init__()
        self.w1 = nn.Linear(cfg.d_model, cfg.d_ff, bias=False)
        self.w2 = nn.Linear(cfg.d_ff, cfg.d_model, bias=False)
        self.w3 = nn.Linear(cfg.d_model, cfg.d_ff, bias=False)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.w2(F.silu(self.w1(x)) * self.w3(x))


class BiDeBlock(nn.Module):
    def __init__(self, cfg: BiDeConfig) -> None:
        super().__init__()
        self.attn_norm = RMSNorm(cfg.d_model, cfg.rms_norm_eps)
        self.attn = BidirectionalGQA(cfg)
        self.ffn_norm = RMSNorm(cfg.d_model, cfg.rms_norm_eps)
        self.ffn = SwiGLU(cfg)

    def forward(
        self,
        x: torch.Tensor,
        cos: torch.Tensor,
        sin: torch.Tensor,
        attn_bias: torch.Tensor | None,
    ) -> torch.Tensor:
        x = x + self.attn(self.attn_norm(x), cos, sin, attn_bias)
        x = x + self.ffn(self.ffn_norm(x))
        return x


class OpenDictateBiDeDiscriminator(nn.Module):
    """Outputs per-token authenticity logits `[batch, seq_len]` (`> 0` = grammatically valid)."""

    def __init__(self, cfg: BiDeConfig) -> None:
        super().__init__()
        cfg.validate()
        self.cfg = cfg
        self.tok_embeddings = nn.Embedding(cfg.vocab_size, cfg.d_model)
        self.layers = nn.ModuleList([BiDeBlock(cfg) for _ in range(cfg.n_layers)])
        self.norm = RMSNorm(cfg.d_model, cfg.rms_norm_eps)
        self.plausibility_head = nn.Linear(cfg.d_model, 1, bias=True)

        cos, sin = precompute_rope_cos_sin(cfg.head_dim, cfg.max_seq_len, cfg.rope_theta)
        self.register_buffer("rope_cos", cos, persistent=False)
        self.register_buffer("rope_sin", sin, persistent=False)

    def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor | None = None) -> torch.Tensor:
        h = self.tok_embeddings(input_ids)
        cos = self.rope_cos.to(dtype=h.dtype, device=h.device)
        sin = self.rope_sin.to(dtype=h.dtype, device=h.device)

        attn_bias: torch.Tensor | None = None
        if attention_mask is not None:
            # Mask out `<|pad|>` positions (`0` -> `-1e4`, `1` -> `0.0`).
            keep = attention_mask[:, None, None, :].to(dtype=h.dtype)
            attn_bias = (1.0 - keep) * -1.0e4

        for layer in self.layers:
            h = layer(h, cos, sin, attn_bias)
        h = self.norm(h)
        return self.plausibility_head(h).squeeze(-1)
