"""Drop-in pure-PyTorch + Numba-CUDA `k2` compatibility shim for ARM64 NVIDIA Blackwell (SM_121).

Prebuilt `k2` C++ wheels are unavailable for bleeding-edge ARM64 PyTorch / CUDA 13.x containers
on DGX Spark (`SM_121`). `Zapformer v10` (`use_transducer=1, use_ctc=0, use_attention_decoder=0`)
only touches five primitives from `k2`:
  1. `RaggedTensor` & `ragged.cat`
  2. `swoosh_l*` & `swoosh_r*` activations + analytical derivatives
  3. `mutual_information_recursion`, `get_rnnt_logprobs_smoothed`, & `rnnt_loss_smoothed`
     (matching upstream `k2-fsa/k2`, Apache-2.0: `return_grad=True` returns positive occupation
     probabilities `d(+tot_score)/d(px, py) >= 0`, while `loss = -tot_score` negates on backward)
  4. `get_rnnt_prune_ranges` & `_adjust_pruning_lower_bound` (exact upstream `k2-fsa/k2`
     Pruned RNN-T bound solver: `final_grad = blk_sum_grad - px_grad_pad`)
  5. `do_rnnt_pruning` & `rnnt_loss_pruned`

Portions adapted from `k2-fsa/k2/python/k2/rnnt_loss.py` and `mutual_information.py`
(Copyright 2021 Xiaomi Corp., Daniel Povey & Wei Kang, Apache License 2.0).
"""

from __future__ import annotations

import math
from types import SimpleNamespace
from typing import List, Optional, Sequence, Tuple, Union

import torch
from torch import Tensor
import torch.nn.functional as F

try:
    from numba import cuda as _numba_cuda

    _HAS_NUMBA_CUDA = True
except Exception:  # pragma: no cover - CPU offline unit tests
    _numba_cuda = None
    _HAS_NUMBA_CUDA = False

__version__ = "1.24.4.blackwell_compat"
with_cuda = torch.cuda.is_available()
version = SimpleNamespace(
    __version__=__version__,
    __build_type__="Release",
    __git_sha1__="blackwell-sm121-compat-v2",
    __git_date__="2026-12-30",
    with_cuda=with_cuda,
)


class RaggedShape:
    def __init__(self, row_splits_t: torch.Tensor):
        self._row_splits = row_splits_t.to(torch.int32)

    def row_splits(self, axis: int = 1) -> torch.Tensor:
        if axis != 1:
            raise ValueError(f"Only 2-axis RaggedShape supported, got axis={axis}")
        return self._row_splits

    def tot_size(self, axis: int) -> int:
        if axis == 0:
            return max(0, int(self._row_splits.numel()) - 1)
        if axis == 1:
            return int(self._row_splits[-1].item()) if self._row_splits.numel() > 0 else 0
        raise ValueError(f"Invalid axis {axis}")


class RaggedTensor:
    """2-axis `[utt][token]` ragged integer tensor compatible with `icefall` & `zapformer_v10`."""

    def __init__(
        self,
        data: Union[Sequence[Sequence[int]], RaggedShape],
        values: Optional[torch.Tensor] = None,
        device: Optional[Union[str, torch.device]] = None,
    ):
        if isinstance(data, RaggedShape):
            assert values is not None
            dev = torch.device(device) if device is not None else values.device
            self._values = values.to(device=dev, dtype=torch.int32).contiguous()
            self.shape = RaggedShape(data.row_splits(1).to(device=dev))
        else:
            rows = [list(r) for r in data]
            splits = [0]
            flat: list[int] = []
            for r in rows:
                flat.extend(int(x) for x in r)
                splits.append(len(flat))
            dev = torch.device(device) if device is not None else torch.device("cpu")
            self._values = torch.tensor(flat, dtype=torch.int32, device=dev)
            self.shape = RaggedShape(torch.tensor(splits, dtype=torch.int32, device=dev))

    @property
    def values(self) -> torch.Tensor:
        return self._values

    @property
    def device(self) -> torch.device:
        return self._values.device

    @property
    def dtype(self) -> torch.dtype:
        return self._values.dtype

    @property
    def dim0(self) -> int:
        return self.shape.tot_size(0)

    def tot_size(self, axis: int) -> int:
        return self.shape.tot_size(axis)

    @property
    def num_axes(self) -> int:
        return 2

    def to(self, device: Union[str, torch.device]) -> "RaggedTensor":
        dev = torch.device(device)
        if dev == self.device:
            return self
        return RaggedTensor(RaggedShape(self.shape.row_splits(1).to(dev)), self._values.to(dev))

    def tolist(self) -> List[List[int]]:
        splits = self.shape.row_splits(1).detach().cpu().tolist()
        vals = self._values.detach().cpu().tolist()
        return [vals[splits[i] : splits[i + 1]] for i in range(len(splits) - 1)]

    def pad(self, mode: str = "constant", padding_value: int = 0) -> torch.Tensor:
        if mode != "constant":
            raise ValueError(f"Unsupported pad mode: {mode}")
        rows = self.tolist()
        b = len(rows)
        max_len = max((len(r) for r in rows), default=0)
        out = torch.full((b, max_len), int(padding_value), dtype=torch.int32, device=self.device)
        for i, r in enumerate(rows):
            if r:
                out[i, : len(r)] = torch.tensor(r, dtype=torch.int32, device=self.device)
        return out


def create_ragged2(vecs: Sequence[Sequence[int]]) -> RaggedTensor:
    return RaggedTensor(vecs)


def _ragged_cat(srcs: Sequence[RaggedTensor], axis: int = 0) -> RaggedTensor:
    if not srcs:
        return RaggedTensor([])
    dev = next((s.device for s in srcs if s.device.type == "cuda"), srcs[0].device)
    lists = [s.tolist() for s in srcs]
    if axis == 0:
        merged: list[list[int]] = []
        for l in lists:
            merged.extend(l)
        return RaggedTensor(merged, device=dev)
    if axis == 1:
        n_rows = len(lists[0])
        merged = []
        for i in range(n_rows):
            row: list[int] = []
            for l in lists:
                row.extend(l[i])
            merged.append(row)
        return RaggedTensor(merged, device=dev)
    raise ValueError(f"Unsupported axis {axis}")


ragged = SimpleNamespace(cat=_ragged_cat, create_ragged2=create_ragged2)

# Placeholders so type annotations in unused `icefall.utils` functions never fail on import.
Fsa = object
SymbolTable = object


# ---------------------------------------------------------------------------
# SwooshL / SwooshR activations & exact analytical derivatives
# ---------------------------------------------------------------------------

def swoosh_l_forward(x: torch.Tensor) -> torch.Tensor:
    xf = x.float()
    y = F.softplus(xf - 4.0) - 0.08 * xf - 0.035
    return y.to(x.dtype)


def swoosh_l_forward_and_deriv(x: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
    xf = x.float()
    y = F.softplus(xf - 4.0) - 0.08 * xf - 0.035
    dy = torch.sigmoid(xf - 4.0) - 0.08
    return y.to(x.dtype), dy.to(x.dtype)


def swoosh_l(x: torch.Tensor) -> torch.Tensor:
    xf = x.float()
    y = F.softplus(xf - 4.0) - 0.08 * xf - 0.035
    return y.to(x.dtype)


def swoosh_r_forward(x: torch.Tensor) -> torch.Tensor:
    xf = x.float()
    y = F.softplus(xf - 1.0) - 0.08 * xf - 0.313261687
    return y.to(x.dtype)


def swoosh_r_forward_and_deriv(x: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
    xf = x.float()
    y = F.softplus(xf - 1.0) - 0.08 * xf - 0.313261687
    dy = torch.sigmoid(xf - 1.0) - 0.08
    return y.to(x.dtype), dy.to(x.dtype)


def swoosh_r(x: torch.Tensor) -> torch.Tensor:
    xf = x.float()
    y = F.softplus(xf - 1.0) - 0.08 * xf - 0.313261687
    return y.to(x.dtype)


# ---------------------------------------------------------------------------
# Exact Mutual Information Recursion (GPU Numba CUDA + CPU float64 fallback)
# ---------------------------------------------------------------------------

if _HAS_NUMBA_CUDA:
    @_numba_cuda.jit
    def _mutual_info_regular_fwd_bwd_kernel(
        px, py, bounds, alpha, beta, px_grad, py_grad, tot_scores
    ):
        """One thread-block per utterance `b`; sweeps anti-diagonals `d = ds + dt` in parallel!

        Matches `k2.mutual_information_recursion` (`T1 == T + 1`, non-modified):
          p[b, s_begin, t_begin] = 0.0
          p[b, s, t] = logaddexp(p[b, s-1, t] + px[b, s-1, t], p[b, s, t-1] + py[b, s, t-1])
        Returns `tot_scores[b] = p[b, s_end, t_end]` (<= 0 for log-probs) and POSITIVE occupation
        probabilities `px_grad = d(tot_scores)/d(px) >= 0`, `py_grad = d(tot_scores)/d(py) >= 0`.
        """
        b = _numba_cuda.blockIdx.x
        tid = _numba_cuda.threadIdx.x
        nthreads = _numba_cuda.blockDim.x
        B = px.shape[0]
        if b >= B:
            return
        s_begin = int(bounds[b, 0])
        t_begin = int(bounds[b, 1])
        s_end = int(bounds[b, 2])
        t_end = int(bounds[b, 3])
        Ns = s_end - s_begin
        Nt = t_end - t_begin
        NEG = -1.0e30

        if Ns == 0 and Nt == 0:
            if tid == 0:
                tot_scores[b] = 0.0
            return

        for ds in range(tid, Ns + 1, nthreads):
            s = s_begin + ds
            for dt in range(Nt + 1):
                t = t_begin + dt
                alpha[b, s, t] = 0.0 if (ds == 0 and dt == 0) else NEG
                beta[b, s, t] = NEG
        _numba_cuda.syncthreads()

        max_d = Ns + Nt
        for d in range(1, max_d + 1):
            ds_min = max(0, d - Nt)
            ds_max = min(Ns, d)
            for ds in range(ds_min + tid, ds_max + 1, nthreads):
                dt = d - ds
                s = s_begin + ds
                t = t_begin + dt
                v = NEG
                if ds > 0:
                    a_h = alpha[b, s - 1, t]
                    p_h = px[b, s - 1, t]
                    if a_h > -1.0e29 and p_h > -1.0e29:
                        v = a_h + p_h
                if dt > 0:
                    a_v = alpha[b, s, t - 1]
                    p_v = py[b, s, t - 1]
                    if a_v > -1.0e29 and p_v > -1.0e29:
                        cand = a_v + p_v
                        if cand > v:
                            v = cand + math.log1p(math.exp(v - cand)) if v > -1.0e29 else cand
                        elif v > -1.0e29:
                            v = v + math.log1p(math.exp(cand - v))
                alpha[b, s, t] = v
            _numba_cuda.syncthreads()

        if tid == 0:
            tot_scores[b] = alpha[b, s_end, t_end]
            beta[b, s_end, t_end] = 0.0
        _numba_cuda.syncthreads()

        ll = tot_scores[b]
        if ll <= -1.0e29:
            return

        for d in range(max_d - 1, -1, -1):
            ds_min = max(0, d - Nt)
            ds_max = min(Ns, d)
            for ds in range(ds_min + tid, ds_max + 1, nthreads):
                dt = d - ds
                s = s_begin + ds
                t = t_begin + dt
                v = NEG
                if ds < Ns:
                    b_h = beta[b, s + 1, t]
                    p_h = px[b, s, t]
                    if b_h > -1.0e29 and p_h > -1.0e29:
                        v = b_h + p_h
                if dt < Nt:
                    b_v = beta[b, s, t + 1]
                    p_v = py[b, s, t]
                    if b_v > -1.0e29 and p_v > -1.0e29:
                        cand = b_v + p_v
                        if cand > v:
                            v = cand + math.log1p(math.exp(v - cand)) if v > -1.0e29 else cand
                        elif v > -1.0e29:
                            v = v + math.log1p(math.exp(cand - v))
                beta[b, s, t] = v
            _numba_cuda.syncthreads()

        # Positive occupation probabilities d(+tot_scores[b]) / d(px, py) >= 0
        for ds in range(tid, Ns + 1, nthreads):
            s = s_begin + ds
            for dt in range(Nt + 1):
                t = t_begin + dt
                a_st = alpha[b, s, t]
                if a_st > -1.0e29:
                    if ds < Ns:
                        p_h = px[b, s, t]
                        b_h = beta[b, s + 1, t]
                        if p_h > -1.0e29 and b_h > -1.0e29:
                            px_grad[b, s, t] = math.exp(a_st + p_h + b_h - ll)
                    if dt < Nt:
                        p_v = py[b, s, t]
                        b_v = beta[b, s, t + 1]
                        if p_v > -1.0e29 and b_v > -1.0e29:
                            py_grad[b, s, t] = math.exp(a_st + p_v + b_v - ll)


def _mutual_info_dp_cpu(
    px: torch.Tensor, py: torch.Tensor, bounds: torch.Tensor
) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
    """Exact float64 reference DP on CPU (supports both regular `T1 == T+1` and modified `T1 == T`)."""
    B, S, T1 = px.shape
    T = py.shape[2]
    is_modified = T1 == T
    NEG = -1.0e30
    px_d = px.detach().double().cpu()
    py_d = py.detach().double().cpu()
    bounds_l = bounds.detach().cpu().tolist()
    px_grad = torch.zeros_like(px_d)
    py_grad = torch.zeros_like(py_d)
    tot_scores = torch.zeros((B,), dtype=torch.float64)

    for b in range(B):
        s_begin, t_begin, s_end, t_end = (int(x) for x in bounds_l[b])
        if s_begin == s_end and t_begin == t_end:
            tot_scores[b] = 0.0
            continue
        alpha = torch.full((S + 1, T + 1), NEG, dtype=torch.float64)
        alpha[s_begin, t_begin] = 0.0
        for t in range(t_begin, t_end + 1):
            for s in range(s_begin, s_end + 1):
                if s == s_begin and t == t_begin:
                    continue
                v = torch.tensor(NEG, dtype=torch.float64)
                if not is_modified:
                    if s > s_begin and px_d[b, s - 1, t] > -1.0e29 and alpha[s - 1, t] > -1.0e29:
                        v = alpha[s - 1, t] + px_d[b, s - 1, t]
                else:
                    if (
                        s > s_begin
                        and t > t_begin
                        and px_d[b, s - 1, t - 1] > -1.0e29
                        and alpha[s - 1, t - 1] > -1.0e29
                    ):
                        v = alpha[s - 1, t - 1] + px_d[b, s - 1, t - 1]
                if t > t_begin and py_d[b, s, t - 1] > -1.0e29 and alpha[s, t - 1] > -1.0e29:
                    cand = alpha[s, t - 1] + py_d[b, s, t - 1]
                    v = torch.logaddexp(v, cand) if v > -1.0e29 else cand
                alpha[s, t] = v

        ll = alpha[s_end, t_end]
        tot_scores[b] = ll
        if ll <= -1.0e29:
            continue

        beta = torch.full((S + 1, T + 1), NEG, dtype=torch.float64)
        beta[s_end, t_end] = 0.0
        for t in range(t_end, t_begin - 1, -1):
            for s in range(s_end, s_begin - 1, -1):
                if s == s_end and t == t_end:
                    continue
                v = torch.tensor(NEG, dtype=torch.float64)
                if not is_modified:
                    if s < s_end and px_d[b, s, t] > -1.0e29 and beta[s + 1, t] > -1.0e29:
                        v = beta[s + 1, t] + px_d[b, s, t]
                else:
                    if (
                        s < s_end
                        and t < t_end
                        and px_d[b, s, t] > -1.0e29
                        and beta[s + 1, t + 1] > -1.0e29
                    ):
                        v = beta[s + 1, t + 1] + px_d[b, s, t]
                if t < t_end and py_d[b, s, t] > -1.0e29 and beta[s, t + 1] > -1.0e29:
                    cand = beta[s, t + 1] + py_d[b, s, t]
                    v = torch.logaddexp(v, cand) if v > -1.0e29 else cand
                beta[s, t] = v

        for t in range(t_begin, t_end + 1):
            for s in range(s_begin, s_end + 1):
                a_st = alpha[s, t]
                if a_st <= -1.0e29:
                    continue
                if not is_modified:
                    if s < s_end and px_d[b, s, t] > -1.0e29 and beta[s + 1, t] > -1.0e29:
                        px_grad[b, s, t] = torch.exp(a_st + px_d[b, s, t] + beta[s + 1, t] - ll)
                else:
                    if (
                        s < s_end
                        and t < t_end
                        and px_d[b, s, t] > -1.0e29
                        and beta[s + 1, t + 1] > -1.0e29
                    ):
                        px_grad[b, s, t] = torch.exp(a_st + px_d[b, s, t] + beta[s + 1, t + 1] - ll)
                if t < t_end and py_d[b, s, t] > -1.0e29 and beta[s, t + 1] > -1.0e29:
                    py_grad[b, s, t] = torch.exp(a_st + py_d[b, s, t] + beta[s, t + 1] - ll)

    return (
        tot_scores.to(px.device, dtype=px.dtype),
        px_grad.to(px.device, dtype=px.dtype),
        py_grad.to(py.device, dtype=py.dtype),
    )


class _MutualInformationRecursionFunction(torch.autograd.Function):
    @staticmethod
    def forward(
        ctx,
        px: torch.Tensor,
        py: torch.Tensor,
        pxy_grads: list,
        bounds: torch.Tensor,
        return_grad: bool = False,
    ) -> torch.Tensor:
        B, S, T1 = px.shape
        T = py.shape[2]
        if px.is_cuda and _HAS_NUMBA_CUDA and T1 == T + 1:
            dev = px.device
            _numba_cuda.select_device(dev.index or 0)
            stream = _numba_cuda.external_stream(torch.cuda.current_stream(dev).cuda_stream)
            px64 = px.detach().double().contiguous()
            py64 = py.detach().double().contiguous()
            alpha = torch.empty((B, S + 1, T + 1), dtype=torch.float64, device=dev)
            beta = torch.empty((B, S + 1, T + 1), dtype=torch.float64, device=dev)
            px_grad64 = torch.zeros_like(px64)
            py_grad64 = torch.zeros_like(py64)
            tot_scores64 = torch.zeros((B,), dtype=torch.float64, device=dev)
            threads = min(256, max(32, ((S + 32) // 32) * 32))
            _mutual_info_regular_fwd_bwd_kernel[B, threads, stream](
                px64,
                py64,
                bounds.to(device=dev, dtype=torch.int32).contiguous(),
                alpha,
                beta,
                px_grad64,
                py_grad64,
                tot_scores64,
            )
            scores = tot_scores64.to(px.dtype)
            px_grad = px_grad64.to(px.dtype)
            py_grad = py_grad64.to(py.dtype)
        else:
            scores, px_grad, py_grad = _mutual_info_dp_cpu(px, py, bounds)

        if return_grad or px.requires_grad or py.requires_grad:
            ctx.save_for_backward(px_grad, py_grad)
        pxy_grads[0] = px_grad if return_grad else None
        pxy_grads[1] = py_grad if return_grad else None
        return scores

    @staticmethod
    def backward(ctx, ans_grad: torch.Tensor):
        px_grad, py_grad = ctx.saved_tensors
        g = ans_grad.reshape(-1, 1, 1)
        return px_grad * g, py_grad * g, None, None, None


def mutual_information_recursion(
    px: Tensor,
    py: Tensor,
    boundary: Optional[Tensor] = None,
    return_grad: bool = False,
) -> Union[Tuple[Tensor, Tuple[Tensor, Tensor]], Tensor]:
    """Exact `k2.mutual_information_recursion` drop-in replacement."""
    assert px.ndim == 3, px.shape
    B, S, T1 = px.shape
    T = py.shape[-1]
    assert T1 in (T, T + 1), (px.shape, T)
    assert py.shape == (B, S + 1, T), (py.shape, B, S, T)
    assert px.dtype == py.dtype, (px.dtype, py.dtype)
    if boundary is not None:
        bounds = boundary.to(device=px.device, dtype=torch.int64)
        assert bounds.shape == (B, 4), (bounds.shape, B)
    else:
        bounds = torch.tensor([[0, 0, S, T]] * B, dtype=torch.int64, device=px.device)

    px_c, py_c = px.contiguous(), py.contiguous()
    pxy_grads: list[Optional[Tensor]] = [None, None]
    scores = _MutualInformationRecursionFunction.apply(px_c, py_c, pxy_grads, bounds, return_grad)
    if return_grad:
        assert pxy_grads[0] is not None and pxy_grads[1] is not None
        return scores, (pxy_grads[0], pxy_grads[1])
    return scores


# ---------------------------------------------------------------------------
# Upstream k2 RNN-T loss & Pruned RNN-T range solver (Apache-2.0, Xiaomi Corp.)
# ---------------------------------------------------------------------------

def fix_for_boundary(px: Tensor, boundary: Optional[Tensor] = None) -> Tensor:
    if boundary is None:
        return px
    B, S, T1 = px.shape
    if S == 0:
        return px
    b_idx = boundary[:, 3].to(device=px.device, dtype=torch.int64).reshape(B, 1, 1).expand(B, S, 1)
    return px.scatter_(dim=2, index=b_idx, value=float("-inf"))


def _validate_st_lengths(
    S: int,
    T: int,
    is_rnnt_type_regular: bool,
    boundary: Optional[Tensor] = None,
) -> None:
    assert S >= 0, S
    if boundary is None:
        assert is_rnnt_type_regular or T >= S, (
            f"Modified transducer requires T >= S, but got T={T} and S={S}"
        )
    else:
        Ss = boundary[:, 2]
        Ts = boundary[:, 3]
        assert is_rnnt_type_regular or bool((Ts >= Ss).all()), (
            f"Modified transducer requires T >= S, but got T={Ts} and S={Ss}"
        )


def get_rnnt_logprobs(
    lm: Tensor,
    am: Tensor,
    symbols: Tensor,
    termination_symbol: int,
    rnnt_type: str = "regular",
    boundary: Optional[Tensor] = None,
) -> Tuple[Tensor, Tensor]:
    assert lm.ndim == 3 and am.ndim == 3
    (B, T, C) = am.shape
    S = lm.shape[1] - 1
    assert symbols.shape == (B, S), (symbols.shape, B, S)
    assert rnnt_type in ("regular", "modified", "constrained"), rnnt_type
    _validate_st_lengths(S, T, rnnt_type == "regular", boundary)

    am_max, _ = torch.max(am, dim=2, keepdim=True)
    lm_max, _ = torch.max(lm, dim=2, keepdim=True)
    am_probs = (am - am_max).exp()
    lm_probs = (lm - lm_max).exp()
    normalizers = (
        torch.matmul(lm_probs, am_probs.transpose(1, 2)) + torch.finfo(am_probs.dtype).tiny
    ).log()
    normalizers = normalizers + lm_max + am_max.transpose(1, 2)

    sym = symbols.long()
    px_am = torch.gather(am.transpose(1, 2), dim=1, index=sym.unsqueeze(2).expand(B, S, T))
    if rnnt_type == "regular":
        px_am = torch.cat(
            (px_am, torch.full((B, S, 1), float("-inf"), device=px_am.device, dtype=px_am.dtype)),
            dim=2,
        )
    px_lm = torch.gather(lm[:, :S], dim=2, index=sym.unsqueeze(-1))
    px = px_am + px_lm
    px[:, :, :T] -= normalizers[:, :S, :]

    py_am = am[:, :, termination_symbol].unsqueeze(1)
    py_lm = lm[:, :, termination_symbol].unsqueeze(2)
    py = py_am + py_lm - normalizers

    if rnnt_type == "regular":
        px = fix_for_boundary(px, boundary)
    elif rnnt_type == "constrained":
        px += py[:, 1:, :]
    return px, py


def get_rnnt_logprobs_smoothed(
    lm: Tensor,
    am: Tensor,
    symbols: Tensor,
    termination_symbol: int,
    lm_only_scale: float = 0.1,
    am_only_scale: float = 0.1,
    boundary: Optional[Tensor] = None,
    rnnt_type: str = "regular",
) -> Tuple[Tensor, Tensor]:
    """Exact `k2.get_rnnt_logprobs_smoothed` with unigram LM prior & boundary `-inf`."""
    assert lm.ndim == 3 and am.ndim == 3
    assert lm.shape[0] == am.shape[0] and lm.shape[2] == am.shape[2]
    (B, T, C) = am.shape
    S = lm.shape[1] - 1
    assert symbols.shape == (B, S), (symbols.shape, B, S)
    assert rnnt_type in ("regular", "modified", "constrained"), rnnt_type
    _validate_st_lengths(S, T, rnnt_type == "regular", boundary)

    am_max, _ = torch.max(am, dim=2, keepdim=True)  # [B, T, 1]
    lm_max, _ = torch.max(lm, dim=2, keepdim=True)  # [B, S+1, 1]
    am_probs = (am - am_max).exp()  # [B, T, C]
    lm_probs = (lm - lm_max).exp()  # [B, S+1, C]
    tiny = torch.finfo(lm_probs.dtype).tiny

    normalizers = (torch.matmul(lm_probs, am_probs.transpose(1, 2)) + tiny).log()

    lmonly_normalizers = lm_probs.sum(dim=2, keepdim=True)  # [B, S+1, 1]
    unigram_lm = torch.mean(lm_probs / lmonly_normalizers, dim=(0, 1), keepdim=True) + tiny  # [1, 1, C]
    amonly_normalizers = (
        torch.mv(am_probs.reshape(-1, C), unigram_lm.reshape(C)).reshape(B, T, 1).log() + am_max
    ).transpose(1, 2)  # [B, 1, T]
    unigram_lm = unigram_lm.log()
    lmonly_normalizers = lmonly_normalizers.log() + lm_max  # [B, S+1, 1]
    normalizers = normalizers + lm_max + am_max.transpose(1, 2)  # [B, S+1, T]

    sym = symbols.clamp(min=0, max=C - 1).long()
    px_am = torch.gather(am.transpose(1, 2), dim=1, index=sym.unsqueeze(2).expand(B, S, T))
    if rnnt_type == "regular":
        px_am = torch.cat(
            (px_am, torch.full((B, S, 1), float("-inf"), device=px_am.device, dtype=px_am.dtype)),
            dim=2,
        )

    px_lm = torch.gather(lm[:, :S], dim=2, index=sym.unsqueeze(-1))
    px_lm_unigram = torch.gather(unigram_lm.expand(B, S, C), dim=2, index=sym.unsqueeze(-1))

    px = px_am + px_lm
    px[:, :, :T] -= normalizers[:, :S, :]

    px_amonly = px_am + px_lm_unigram
    px_amonly[:, :, :T] -= amonly_normalizers
    px_lmonly = px_lm - lmonly_normalizers[:, :S, :]

    py_am = am[:, :, termination_symbol].unsqueeze(1)
    py_lm = lm[:, :, termination_symbol].unsqueeze(2)
    py = py_am + py_lm - normalizers

    py_lm_unigram = unigram_lm[0][0][termination_symbol]
    py_amonly = py_am + py_lm_unigram - amonly_normalizers
    py_lmonly = py_lm - lmonly_normalizers

    combined_scale = 1.0 - float(lm_only_scale) - float(am_only_scale)
    lm_s = 1.0e-20 if lm_only_scale == 0.0 else float(lm_only_scale)
    am_s = 1.0e-20 if am_only_scale == 0.0 else float(am_only_scale)

    px_interp = px * combined_scale + px_lmonly * lm_s + px_amonly * am_s
    py_interp = py * combined_scale + py_lmonly * lm_s + py_amonly * am_s

    if rnnt_type == "regular":
        px_interp = fix_for_boundary(px_interp, boundary)
    elif rnnt_type == "constrained":
        px_interp += py_interp[:, 1:, :]

    return px_interp, py_interp


def _apply_delay_penalty(
    px: Tensor, delay_penalty: float, rnnt_type: str, boundary: Optional[Tensor]
) -> Tensor:
    if delay_penalty > 0.0 and px.shape[1] > 0:
        B, _S, T0 = px.shape
        T = T0 if rnnt_type != "regular" else T0 - 1
        if boundary is None:
            offset = torch.tensor((T - 1) / 2.0, dtype=px.dtype, device=px.device).expand(B, 1, 1)
        else:
            offset = ((boundary[:, 3].to(px.device, dtype=px.dtype) - 1.0) / 2.0).reshape(B, 1, 1)
        penalty = (offset - torch.arange(T0, device=px.device, dtype=px.dtype).reshape(1, 1, T0)) * float(
            delay_penalty
        )
        px = px + penalty.to(px.dtype)
    return px


def _reduce_negated_loss(negated_loss: Tensor, reduction: Optional[str]) -> Tensor:
    if reduction == "none":
        return -negated_loss
    if reduction == "mean":
        return -torch.mean(negated_loss)
    if reduction == "sum":
        return -torch.sum(negated_loss)
    raise ValueError(f"reduction should be ('none' | 'mean' | 'sum'), given {reduction}")


def rnnt_loss_simple(
    lm: Tensor,
    am: Tensor,
    symbols: Tensor,
    termination_symbol: int,
    boundary: Optional[Tensor] = None,
    rnnt_type: str = "regular",
    delay_penalty: float = 0.0,
    reduction: Optional[str] = "mean",
    return_grad: bool = False,
) -> Union[Tensor, Tuple[Tensor, Tuple[Tensor, Tensor]]]:
    px, py = get_rnnt_logprobs(
        lm=lm,
        am=am,
        symbols=symbols,
        termination_symbol=termination_symbol,
        boundary=boundary,
        rnnt_type=rnnt_type,
    )
    px = _apply_delay_penalty(px, delay_penalty, rnnt_type, boundary)
    scores_and_grads = mutual_information_recursion(
        px=px, py=py, boundary=boundary, return_grad=return_grad
    )
    negated_loss = scores_and_grads[0] if return_grad else scores_and_grads
    loss = _reduce_negated_loss(negated_loss, reduction)
    return (loss, scores_and_grads[1]) if return_grad else loss


def rnnt_loss_smoothed(
    lm: Tensor,
    am: Tensor,
    symbols: Tensor,
    termination_symbol: int,
    lm_only_scale: float = 0.1,
    am_only_scale: float = 0.1,
    boundary: Optional[Tensor] = None,
    rnnt_type: str = "regular",
    delay_penalty: float = 0.0,
    reduction: Optional[str] = "mean",
    return_grad: bool = False,
) -> Union[Tuple[Tensor, Tuple[Tensor, Tensor]], Tensor]:
    """Exact `k2.rnnt_loss_smoothed`.

    When `return_grad=True`, returns `(loss, (px_grad, py_grad))` where `px_grad >= 0` and
    `py_grad >= 0` are the POSITIVE transition occupation probabilities (`d(-loss)/d(px, py)`),
    matching upstream `k2` and `get_rnnt_prune_ranges`.
    """
    px, py = get_rnnt_logprobs_smoothed(
        lm=lm.float(),
        am=am.float(),
        symbols=symbols,
        termination_symbol=termination_symbol,
        lm_only_scale=lm_only_scale,
        am_only_scale=am_only_scale,
        boundary=boundary,
        rnnt_type=rnnt_type,
    )
    px = _apply_delay_penalty(px, delay_penalty, rnnt_type, boundary)
    scores_and_grads = mutual_information_recursion(
        px=px, py=py, boundary=boundary, return_grad=return_grad
    )
    negated_loss = scores_and_grads[0] if return_grad else scores_and_grads
    loss = _reduce_negated_loss(negated_loss, reduction)
    return (loss, scores_and_grads[1]) if return_grad else loss


def _monotonic_lower_bound(x: torch.Tensor) -> torch.Tensor:
    x = torch.flip(x, dims=(-1,))
    x, _ = torch.cummin(x, dim=-1)
    x = torch.flip(x, dims=(-1,))
    return x


def _adjust_pruning_lower_bound(s_begin: torch.Tensor, s_range: int) -> torch.Tensor:
    """Exact upstream `k2._adjust_pruning_lower_bound`:
    enforces `s_begin[0] == 0`, `s_begin[t] <= s_begin[t + 1]`, and `s_begin[t + 1] - s_begin[t] < s_range`.
    """
    (_B, T) = s_begin.shape
    t_idx = torch.arange(0, T, device=s_begin.device, dtype=s_begin.dtype)
    s_begin = _monotonic_lower_bound(s_begin)
    s_begin = -(s_begin - (s_range - 1) * t_idx)
    s_begin = _monotonic_lower_bound(s_begin)
    s_begin = torch.clamp(s_begin, min=0)
    s_begin = -(s_begin - (s_range - 1) * t_idx)
    return s_begin


def get_rnnt_prune_ranges(
    px_grad: torch.Tensor,
    py_grad: torch.Tensor,
    boundary: torch.Tensor,
    s_range: int,
) -> torch.Tensor:
    """Exact upstream `k2.get_rnnt_prune_ranges` (Kuang et al., Pruned RNN-T Section 3.2).

    Uses `final_grad = blk_sum_grad - px_grad_pad` so horizontal transitions crossing `s_begin - 1 -> s_begin`
    are properly penalized instead of causing premature `t = 0` pruning-window collapse.
    """
    (B, S, T1) = px_grad.shape
    T = py_grad.shape[-1]
    is_regular = T1 != T
    assert T1 in (T, T + 1), (T1, T)
    S1 = S + 1
    assert py_grad.shape == (B, S1, T), (py_grad.shape, B, S1, T)
    assert boundary.shape == (B, 4), (boundary.shape, B)

    boundary_dev = boundary.to(device=px_grad.device, dtype=torch.int64)
    _validate_st_lengths(S, T, is_regular, boundary_dev)

    s_range = int(s_range)
    if is_regular:
        Ss = boundary_dev[:, 2]
        Ts = boundary_dev[:, 3].clamp_min(1)
        s_range_min = int(Ss.sub(1).div(Ts, rounding_mode="trunc").add(2).max().item())
        if s_range < s_range_min:
            s_range = s_range_min

    if s_range > S:
        s_range = S + 1

    if is_regular and S >= 1:
        assert s_range >= 2, f"Pruning range for standard RNN-T must be >= 2, got {s_range}"
    else:
        assert s_range >= 1, f"Pruning range must be >= 1, got {s_range}"

    py_c = py_grad.contiguous()
    (B_stride, S_stride, T_stride) = py_c.stride()
    blk_grad = torch.as_strided(
        py_c,
        (B, S1 - s_range + 1, s_range, T),
        (B_stride, S_stride, S_stride, T_stride),
    )
    blk_sum_grad = torch.sum(blk_grad, dim=2)  # (B, S1 - s_range + 1, T)

    px_pad = torch.zeros((B, 1, T1), dtype=px_grad.dtype, device=px_grad.device)
    px_grad_pad = torch.cat((px_pad, px_grad), dim=1)

    final_grad = blk_sum_grad - px_grad_pad[:, : S1 - s_range + 1, :T]
    s_begin = torch.argmax(final_grad, dim=1)  # (B, T) int64

    mask = torch.arange(0, T, device=px_grad.device).reshape(1, T).expand(B, T)
    mask = mask < (boundary_dev[:, 3].reshape(B, 1) - 1)

    s_begin_padding = torch.clamp(boundary_dev[:, 2].reshape(B, 1) - s_range + 1, min=0)
    s_begin = torch.where(mask, s_begin, s_begin_padding)
    s_begin = _adjust_pruning_lower_bound(s_begin, 2 if T1 == T else s_range)

    ranges = s_begin.reshape((B, T, 1)).expand((B, T, s_range)) + torch.arange(
        s_range, device=px_grad.device, dtype=torch.int64
    )
    return ranges


def do_rnnt_pruning(
    am: torch.Tensor,
    lm: torch.Tensor,
    ranges: torch.Tensor,
) -> Tuple[torch.Tensor, torch.Tensor]:
    """Index `am (B, T, C)` and `lm (B, S+1, C)` over `ranges (B, T, Se)` -> `(B, T, Se, C)`."""
    B, T, Se = ranges.shape
    am_p = am.unsqueeze(2).expand(B, T, Se, am.shape[-1])
    dec_dim = lm.shape[-1]
    flat_idx = ranges.long().reshape(B, T * Se, 1).expand(B, T * Se, dec_dim)
    lm_p = torch.gather(lm, 1, flat_idx).reshape(B, T, Se, dec_dim)
    return am_p, lm_p


def _roll_by_shifts(src: torch.Tensor, shifts: torch.Tensor) -> torch.Tensor:
    assert src.dim() == 3, src.shape
    (B, T, S) = src.shape
    index = (
        torch.arange(S, device=src.device, dtype=torch.int64)
        .view(1, 1, S)
        .expand(B, T, S)
    )
    index = (index - shifts.long().reshape(B, T, 1)) % S
    return torch.gather(src, 2, index)


def get_rnnt_logprobs_pruned(
    logits: Tensor,
    symbols: Tensor,
    ranges: Tensor,
    termination_symbol: int,
    boundary: Optional[Tensor],
    rnnt_type: str = "regular",
) -> Tuple[Tensor, Tensor]:
    assert logits.ndim == 4, logits.shape
    (B, T, s_range, _C) = logits.shape
    assert ranges.shape == (B, T, s_range), (ranges.shape, B, T, s_range)
    (B_sym, S) = symbols.shape
    assert B_sym == B
    assert rnnt_type in ("regular", "modified", "constrained"), rnnt_type
    _validate_st_lengths(S, T, rnnt_type == "regular", boundary)

    normalizers = torch.logsumexp(logits, dim=3)
    symbols_with_terminal = torch.cat(
        (
            symbols.long(),
            torch.full((B, 1), int(termination_symbol), dtype=torch.int64, device=symbols.device),
        ),
        dim=1,
    )
    pruned_symbols = torch.gather(
        symbols_with_terminal.unsqueeze(1).expand(B, T, S + 1),
        dim=2,
        index=ranges.long(),
    )
    px = torch.gather(logits, dim=3, index=pruned_symbols.reshape(B, T, s_range, 1)).squeeze(-1)
    px = px - normalizers
    px = torch.cat(
        (
            px,
            torch.full((B, T, S + 1 - s_range), float("-inf"), device=px.device, dtype=px.dtype),
        ),
        dim=2,
    )
    px = _roll_by_shifts(px, ranges[:, :, 0])[:, :, :S].permute(0, 2, 1)
    if rnnt_type == "regular":
        px = torch.cat(
            (px, torch.full((B, S, 1), float("-inf"), device=px.device, dtype=px.dtype)),
            dim=2,
        )

    py = logits[:, :, :, termination_symbol].clone() - normalizers
    py = torch.cat(
        (
            py,
            torch.full((B, T, S + 1 - s_range), float("-inf"), device=py.device, dtype=py.dtype),
        ),
        dim=2,
    )
    py = _roll_by_shifts(py, ranges[:, :, 0]).permute(0, 2, 1)

    if rnnt_type == "regular":
        px = fix_for_boundary(px, boundary)
    elif rnnt_type == "constrained":
        px += py[:, 1:, :]
    return px, py


def rnnt_loss_pruned(
    logits: Tensor,
    symbols: Tensor,
    ranges: Tensor,
    termination_symbol: int,
    boundary: Optional[Tensor] = None,
    rnnt_type: str = "regular",
    delay_penalty: float = 0.0,
    reduction: Optional[str] = "sum",
) -> Tensor:
    """Exact GPU/CPU `k2.rnnt_loss_pruned` fallback (used when `tdt_durations` is disabled)."""
    px, py = get_rnnt_logprobs_pruned(
        logits=logits.float(),
        symbols=symbols,
        ranges=ranges,
        termination_symbol=termination_symbol,
        boundary=boundary,
        rnnt_type=rnnt_type,
    )
    px = _apply_delay_penalty(px, delay_penalty, rnnt_type, boundary)
    negated_loss = mutual_information_recursion(px=px, py=py, boundary=boundary, return_grad=False)
    assert isinstance(negated_loss, Tensor)
    return _reduce_negated_loss(negated_loss, reduction)
