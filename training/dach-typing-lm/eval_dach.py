#!/usr/bin/env python3
"""Evaluate causal typing LMs on the held-out DACH autocorrect benchmark.

Supports:
- Structural trap policy check (URLs, emails, paths, camelCase, snake_case, CLI flags, handles, acronyms)
- Exact log-likelihood margin scoring (log P(expected) - log P(distractor) in nats) for:
  - PyTorch OpenDictateTypingLM checkpoints (--checkpoint + --tokenizer)
  - ONNX Runtime exported models (--onnx + --tokenizer)
  - Offline dry-run / schema verification (--check-suite-only)

Never overwrites --output (uses exclusive 'x' creation).
"""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
from collections import defaultdict
from pathlib import Path
from typing import Callable

URL_OR_DOMAIN_RE = re.compile(r"^(?:https?://|\w+(?:\.\w+)+/\S*)", re.IGNORECASE)
EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
PATH_RE = re.compile(r"(?:^/|/|\\\w|\.[a-z0-9]{1,5}$)", re.IGNORECASE)
CAMEL_RE = re.compile(r"[a-z][A-Z]|[A-Z]{2,}[a-z]")
VERSION_RE = re.compile(r"^v?\d+\.\d+(?:\.\d+)?(?:-[a-z0-9.]+)?$", re.IGNORECASE)


def should_skip_autocorrect(token: str) -> bool:
    """Structural token policy (inspired by Hex H1): never autocorrect code, URLs, emails, handles, or acronyms."""
    if not token or not token.strip():
        return True
    if token.startswith(("@", "#", "--")):
        return True
    if "_" in token or "=" in token or "/" in token or "\\" in token:
        return True
    if URL_OR_DOMAIN_RE.match(token) or EMAIL_RE.match(token) or VERSION_RE.match(token):
        return True
    if PATH_RE.search(token) and "." in token:
        return True
    if CAMEL_RE.search(token):
        return True
    letters = [ch for ch in token if ch.isalpha()]
    if len(letters) >= 2 and all(ch.isupper() for ch in letters):
        return True
    return False


def load_suite(path: Path) -> dict:
    data = json.loads(
        path.read_text(encoding="utf-8"),
        parse_constant=lambda v: (_ for _ in ()).throw(ValueError(f"non-finite JSON constant: {v}")),
    )
    if not isinstance(data, dict) or not isinstance(data.get("cases"), list) or not isinstance(data.get("traps"), list):
        raise ValueError("eval suite must contain 'cases' and 'traps' lists")
    seen_ids: set[str] = set()
    for case in data["cases"]:
        cid = case.get("id")
        if not isinstance(cid, str) or not cid.strip() or cid in seen_ids:
            raise ValueError(f"duplicate or invalid case id: {cid!r}")
        seen_ids.add(cid)
        for key in ("category", "prefix", "expected", "distractor", "suffix"):
            if not isinstance(case.get(key), str):
                raise ValueError(f"{cid}: field {key!r} must be a string")
        if not case["expected"].strip() or not case["distractor"].strip():
            raise ValueError(f"{cid}: expected and distractor must be non-empty")
    for trap in data["traps"]:
        tid = trap.get("id")
        if not isinstance(tid, str) or not tid.strip() or tid in seen_ids:
            raise ValueError(f"duplicate or invalid trap id: {tid!r}")
        seen_ids.add(tid)
        if not isinstance(trap.get("token"), str) or not isinstance(trap.get("must_skip"), bool):
            raise ValueError(f"{tid}: trap needs string token and boolean must_skip")
    return data


def evaluate_traps(traps: list[dict]) -> dict:
    passed = 0
    failures = []
    for trap in traps:
        got = should_skip_autocorrect(trap["token"])
        if got == trap["must_skip"]:
            passed += 1
        else:
            failures.append({"id": trap["id"], "token": trap["token"], "expected_skip": trap["must_skip"], "got_skip": got})
    return {"passed": passed, "total": len(traps), "accuracy": passed / len(traps) if traps else 1.0, "failures": failures}


def evaluate_cases(cases: list[dict], score_text: Callable[[str], float]) -> dict:
    """Score minimal pairs by exact full-clause log-likelihood difference (nats)."""
    by_category: dict[str, list[dict]] = defaultdict(list)
    results = []
    for case in cases:
        good_clause = case["prefix"] + case["expected"] + case["suffix"]
        bad_clause = case["prefix"] + case["distractor"] + case["suffix"]
        good_ll = score_text(good_clause)
        bad_ll = score_text(bad_clause)
        if not (math.isfinite(good_ll) and math.isfinite(bad_ll)):
            raise ValueError(f"{case['id']}: scorer returned non-finite log-likelihood")
        margin = good_ll - bad_ll
        row = {
            "id": case["id"],
            "category": case["category"],
            "margin_nats": round(margin, 4),
            "correct": margin > 0.0,
        }
        results.append(row)
        by_category[case["category"]].append(row)

    summary = {}
    for cat, rows in sorted(by_category.items()):
        ok = sum(1 for r in rows if r["correct"])
        mean_margin = sum(r["margin_nats"] for r in rows) / len(rows)
        summary[cat] = {
            "correct": ok,
            "total": len(rows),
            "accuracy": round(ok / len(rows), 4),
            "mean_margin_nats": round(mean_margin, 4),
        }
    total_ok = sum(1 for r in results if r["correct"])
    return {
        "correct": total_ok,
        "total": len(results),
        "accuracy": round(total_ok / len(results), 4) if results else 0.0,
        "by_category": summary,
        "cases": results,
    }


def make_pytorch_scorer(checkpoint_path: Path, tokenizer_path: Path) -> Callable[[str], float]:
    import torch
    import torch.nn.functional as F
    from tokenizers import Tokenizer

    from config import ModelConfig
    from model import OpenDictateTypingLM

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    ckpt = torch.load(checkpoint_path, map_location=device, weights_only=True)
    raw_cfg = dict(ckpt["model_config"])
    raw_cfg.pop("parameter_count", None)
    cfg = ModelConfig(**raw_cfg)
    model = OpenDictateTypingLM(cfg).to(device)
    model.load_state_dict(ckpt["model_state_dict"])
    model.eval()
    tokenizer = Tokenizer.from_file(str(tokenizer_path))

    @torch.no_grad()
    def score(text: str) -> float:
        ids = tokenizer.encode(text).ids[: cfg.max_seq_len]
        if len(ids) < 2:
            return 0.0
        inp = torch.tensor([ids[:-1]], dtype=torch.long, device=device)
        tgt = torch.tensor([ids[1:]], dtype=torch.long, device=device)
        logits = model(inp)
        log_probs = F.log_softmax(logits.float(), dim=-1)
        token_ll = log_probs.gather(-1, tgt.unsqueeze(-1)).squeeze(-1)
        return float(token_ll.sum().item())

    return score


def make_onnx_scorer(onnx_path: Path, tokenizer_path: Path, max_seq_len: int = 64) -> Callable[[str], float]:
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer

    session = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    input_name = session.get_inputs()[0].name
    tokenizer = Tokenizer.from_file(str(tokenizer_path))
    pad_id = tokenizer.token_to_id("<|pad|>") or 0

    def score(text: str) -> float:
        ids = tokenizer.encode(text).ids[:max_seq_len]
        if len(ids) < 2:
            return 0.0
        padded = ids + [pad_id] * (max_seq_len - len(ids))
        arr = np.asarray([padded], dtype=np.int64)
        logits = session.run(None, {input_name: arr})[0][0]  # [T, V]
        total = 0.0
        for pos in range(len(ids) - 1):
            row = logits[pos].astype(np.float64)
            row = row - np.max(row)
            lse = float(np.log(np.sum(np.exp(row))))
            total += float(row[ids[pos + 1]]) - lse
        return total

    return score


def format_markdown(report: dict) -> str:
    lines = [
        "# DACH Autocorrect Evaluation Report",
        "",
        f"- **Structural traps:** {report['traps']['passed']}/{report['traps']['total']} ({report['traps']['accuracy']:.1%})",
    ]
    if report.get("lm") is not None:
        lm = report["lm"]
        lines.append(f"- **LM minimal pairs:** {lm['correct']}/{lm['total']} ({lm['accuracy']:.1%})")
        lines.extend(["", "| Kategorie | Korrekt | Gesamt | Genauigkeit | Ø Margin (nats) |", "| --- | ---: | ---: | ---: | ---: |"])
        for cat, stats in lm["by_category"].items():
            lines.append(
                f"| {cat} | {stats['correct']} | {stats['total']} | {stats['accuracy']:.1%} | {stats['mean_margin_nats']:+.2f} |"
            )
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", type=Path, default=Path(__file__).with_name("eval_suite_dach.json"))
    parser.add_argument("--checkpoint", type=Path, help="PyTorch checkpoint (.pt)")
    parser.add_argument("--onnx", type=Path, help="ONNX model (.onnx)")
    parser.add_argument("--tokenizer", type=Path, help="BPE tokenizer.json")
    parser.add_argument("--check-suite-only", action="store_true", help="validate suite schema and structural traps offline")
    parser.add_argument("--output", type=Path, help="write JSON report to a new file (never overwrites)")
    args = parser.parse_args()

    try:
        suite = load_suite(args.suite)
        trap_report = evaluate_traps(suite["traps"])
        lm_report = None
        if not args.check_suite_only:
            if args.checkpoint and args.tokenizer:
                scorer = make_pytorch_scorer(args.checkpoint, args.tokenizer)
                lm_report = evaluate_cases(suite["cases"], scorer)
            elif args.onnx and args.tokenizer:
                scorer = make_onnx_scorer(args.onnx, args.tokenizer)
                lm_report = evaluate_cases(suite["cases"], scorer)
            else:
                raise ValueError("pass --check-suite-only, or (--checkpoint|--onnx) with --tokenizer")

        report = {
            "provenance": "Offline evaluation on held-out DACH benchmark suite; does not prove live keyboard ergonomics.",
            "suite_version": suite.get("version"),
            "traps": trap_report,
            "lm": lm_report,
        }
        rendered_json = json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
        rendered_md = format_markdown(report)
        if args.output:
            with args.output.open("x", encoding="utf-8") as handle:
                handle.write(rendered_json)
        sys.stdout.write(rendered_md)
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
