#!/usr/bin/env python3
"""3-Teacher Consensus Jury for OpenDictate-TinyASR-DACH v2 (Apache-2.0 / MIT / CC-BY-4.0).

Supports:
1. Running batched GPU transcription with:
   - `cohere2`: `CohereLabs/cohere-transcribe-2.0` (2.0B, Apache-2.0)
   - `qwen3`:   `Qwen/Qwen3-ASR-1.7B-hf` (1.7B, Apache-2.0)
   - `parakeet`: `OpenDictate Parakeet-DACH v2.1` (0.6B, CC-BY-4.0)
2. `select_consensus_transcript(...)`:
   - If `raw_human_text` is provided (e.g. MLS-DE lowercase audiobooks), enforces a strict
     100% word-exact restoration lock (zero word substitutions/hallucinations allowed; only
     casing, punctuation, and `ae/oe/ue/ss -> ä/ö/ü/ß` restoration).
   - Otherwise (e.g. YODAS2-DE conversational podcasts / Denglisch), requires at least 2 of
     the 3 independent teachers to agree within `max_pair_wer` (default 8% word difference),
     with valid sentence casing and zero degenerate token loops.

Never overwrites an existing output JSONL file.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from config import is_word_exact_restoration, sanitize_for_tinyasr_vocab
from eval_bench300 import edit_distance, normalize_words


def has_repetition_hallucination(text: str) -> bool:
    words = text.lower().split()
    if len(words) < 4:
        return False
    # Check 3x consecutive single-word or 2-gram repetition
    for i in range(len(words) - 2):
        if words[i] == words[i + 1] == words[i + 2]:
            return True
    for i in range(len(words) - 5):
        if words[i : i + 2] == words[i + 2 : i + 4] == words[i + 4 : i + 6]:
            return True
    return False


def pair_wer(a: str, b: str) -> float:
    wa = normalize_words(a, swiss_ss=True)
    wb = normalize_words(b, swiss_ss=True)
    if not wa or not wb:
        return 1.0
    return edit_distance(wa, wb) / max(len(wa), len(wb))


def select_consensus_transcript(
    t_cohere: str | None,
    t_qwen: str | None,
    t_parakeet: str | None,
    raw_human_text: str | None = None,
    max_pair_wer: float = 0.08,
) -> tuple[str | None, str]:
    """Return `(accepted_clean_text, reason)` or `(None, rejection_reason)`."""
    candidates: list[tuple[str, str]] = []
    for name, txt in (("cohere2", t_cohere), ("qwen3", t_qwen), ("parakeet", t_parakeet)):
        if not txt:
            continue
        clean = sanitize_for_tinyasr_vocab(txt.strip(), language="de")
        if len(clean) < 2 or has_repetition_hallucination(clean):
            continue
        candidates.append((name, clean))

    if not candidates:
        return None, "no_valid_teacher_output"

    # Mode A: Strict word-exact casing/punctuation restoration on human reference text
    if raw_human_text and raw_human_text.strip():
        for name, clean in candidates:
            if is_word_exact_restoration(raw_human_text, clean):
                return clean, f"word_exact_{name}"
        return None, "failed_word_exact_lock"

    # Mode B: 2-of-3 independent teacher consensus
    if len(candidates) < 2:
        return None, "fewer_than_2_teachers"

    by_name = dict(candidates)
    pairs = [
        ("cohere2", "qwen3"),
        ("cohere2", "parakeet"),
        ("qwen3", "parakeet"),
    ]
    best_pair = None
    best_d = 999.0
    for n1, n2 in pairs:
        if n1 in by_name and n2 in by_name:
            d = pair_wer(by_name[n1], by_name[n2])
            if d < best_d:
                best_d = d
                best_pair = (n1, n2)

    if best_pair is None or best_d > max_pair_wer:
        return None, f"disagreement_wer_{best_d:.3f}"

    # Prefer the higher-ranked teacher inside the agreeing pair (cohere2 > qwen3 > parakeet),
    # provided it has uppercase German orthography.
    n1, n2 = best_pair
    chosen = by_name[n1]
    if not any(ch.isupper() for ch in chosen) and any(ch.isupper() for ch in by_name[n2]):
        chosen = by_name[n2]
    if not any(ch.isalpha() for ch in chosen):
        return None, "no_alpha"
    # Ensure sentence starts capitalized
    if chosen[0].islower():
        chosen = chosen[0].upper() + chosen[1:]
    if chosen[-1] not in ".?!":
        chosen = chosen + "."
    return chosen, f"consensus_{n1}_{n2}_d{best_d:.3f}"


def run_teacher_inference(
    teacher: str,
    manifest_jsonl: Path,
    audio_base_dir: Path,
    out_jsonl: Path,
    batch_size: int = 8,
    parakeet_nemo_path: Path | None = None,
) -> None:
    if out_jsonl.exists():
        raise FileExistsError(f"Refusing to overwrite existing predictions: {out_jsonl}")

    with manifest_jsonl.open("r", encoding="utf-8") as fh:
        rows = [json.loads(line) for line in fh if line.strip()]
    # Sort by duration for 2x faster low-padding batched GPU decoding, then restore original order
    indexed = sorted(enumerate(rows), key=lambda item: float(item[1].get("duration", 0.0)))
    wav_paths = [
        str((audio_base_dir / r["wav"]).resolve()) if "wav" in r else r["audio_filepath"]
        for _, r in indexed
    ]
    ids = [r.get("id") or f"clip_{orig_i:06d}" for orig_i, r in indexed]

    hyps: list[str] = []
    import torch

    def move_to_cuda_gb10_safe(m):
        """Detach weights from read-only safetensors mmap before H2D copy to avoid GB10 UVM livelock."""
        torch.cuda.init()
        _ = torch.zeros(1, device="cuda")
        with torch.no_grad():
            for param in m.parameters():
                param.data = param.data.clone().to("cuda")
            for buf in m.buffers():
                buf.data = buf.data.clone().to("cuda")
        return m.eval()

    if teacher == "cohere2":
        from transformers import AutoModelForSpeechSeq2Seq, AutoProcessor

        model_id = "CohereLabs/cohere-transcribe-2.0"
        processor = AutoProcessor.from_pretrained(model_id)
        model = move_to_cuda_gb10_safe(
            AutoModelForSpeechSeq2Seq.from_pretrained(model_id, dtype=torch.bfloat16)
        )
        for off in range(0, len(wav_paths), batch_size):
            batch = wav_paths[off : off + batch_size]
            inputs = processor.apply_transcription_request(batch, language="de").to(
                "cuda", dtype=torch.bfloat16
            )
            with torch.inference_mode():
                outputs = model.generate(**inputs)
            decoded = processor.decode(
                outputs,
                skip_special_tokens=True,
                audio_chunk_index=inputs["audio_chunk_index"],
            )
            hyps.extend(t.strip() for t in decoded)

    elif teacher == "qwen3":
        from transformers import AutoModelForMultimodalLM, AutoProcessor

        model_id = "Qwen/Qwen3-ASR-1.7B-hf"
        processor = AutoProcessor.from_pretrained(model_id)
        model = move_to_cuda_gb10_safe(
            AutoModelForMultimodalLM.from_pretrained(model_id, dtype=torch.bfloat16)
        )
        for off in range(0, len(wav_paths), batch_size):
            batch = wav_paths[off : off + batch_size]
            inputs = processor.apply_transcription_request(audio=batch, language="German").to(
                "cuda", torch.bfloat16
            )
            with torch.inference_mode():
                output_ids = model.generate(**inputs, max_new_tokens=256, do_sample=False)
            gen_ids = output_ids[:, inputs["input_ids"].shape[1] :]
            decoded = processor.decode(gen_ids, return_format="transcription_only")
            hyps.extend(t.strip() for t in decoded)

    elif teacher == "parakeet":
        import nemo.collections.asr as nemo_asr

        if not parakeet_nemo_path or not parakeet_nemo_path.is_file():
            raise FileNotFoundError(f"Missing Parakeet .nemo checkpoint: {parakeet_nemo_path}")
        asr_model = nemo_asr.models.ASRModel.restore_from(
            restore_path=str(parakeet_nemo_path), map_location="cuda"
        )
        asr_model.eval()
        # Keep tiny float32 featurizer STFT on CPU on cold Blackwell GB10 containers to avoid cuFFT JIT stall
        if hasattr(asr_model, "preprocessor") and hasattr(asr_model.preprocessor, "featurizer"):
            orig_fwd = asr_model.preprocessor.forward

            def _cpu_preproc(input_signal, length):
                asr_model.preprocessor.cpu()
                feats, flen = orig_fwd(input_signal=input_signal.cpu(), length=length.cpu())
                return feats.cuda(), flen.cuda()

            asr_model.preprocessor.forward = _cpu_preproc

        with torch.inference_mode():
            outs = asr_model.transcribe(wav_paths, batch_size=batch_size, verbose=False)
        if isinstance(outs, tuple):
            outs = outs[0]
        for item in outs:
            txt = item.text if hasattr(item, "text") else str(item)
            hyps.append(txt.strip())
    else:
        raise ValueError(f"Unknown teacher: {teacher}")

    out_jsonl.parent.mkdir(parents=True, exist_ok=True)
    with out_jsonl.open("x", encoding="utf-8") as fh:
        for cid, hyp in zip(ids, hyps):
            fh.write(json.dumps({"id": cid, "hyp": hyp}, ensure_ascii=False) + "\n")
    import os
    os.chmod(out_jsonl, 0o666)
    print(f"Wrote {len(hyps)} predictions for teacher={teacher} to {out_jsonl}", flush=True)


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    inf = sub.add_parser("infer", help="Run batched GPU teacher transcription")
    inf.add_argument("--teacher", choices=("cohere2", "qwen3", "parakeet"), required=True)
    inf.add_argument("--manifest", type=Path, required=True)
    inf.add_argument("--audio-base-dir", type=Path, required=True)
    inf.add_argument("--out-jsonl", type=Path, required=True)
    inf.add_argument("--batch-size", type=int, default=8)
    inf.add_argument(
        "--parakeet-nemo",
        type=Path,
        default=Path("/home/plusultra/opendictate-parakeet-eval/phase3_v2_1_soup/parakeet_dach_v2_1_clean.nemo"),
    )

    fuse = sub.add_parser("fuse-bench", help="Fuse 3 teacher JSONLs on bench300 for jury verification")
    fuse.add_argument("--cohere-jsonl", type=Path, required=True)
    fuse.add_argument("--qwen-jsonl", type=Path, required=True)
    fuse.add_argument("--parakeet-jsonl", type=Path, required=True)
    fuse.add_argument("--out-jsonl", type=Path, required=True)
    fuse.add_argument("--max-pair-wer", type=float, default=0.08)

    args = p.parse_args(argv)
    if args.cmd == "infer":
        run_teacher_inference(
            teacher=args.teacher,
            manifest_jsonl=args.manifest,
            audio_base_dir=args.audio_base_dir,
            out_jsonl=args.out_jsonl,
            batch_size=args.batch_size,
            parakeet_nemo_path=args.parakeet_nemo,
        )
    elif args.cmd == "fuse-bench":
        if args.out_jsonl.exists():
            raise FileExistsError(f"Refusing to overwrite {args.out_jsonl}")
        c_map = {r["id"]: r["hyp"] for r in map(json.loads, args.cohere_jsonl.read_text().splitlines()) if r}
        q_map = {r["id"]: r["hyp"] for r in map(json.loads, args.qwen_jsonl.read_text().splitlines()) if r}
        p_map = {r["id"]: r["hyp"] for r in map(json.loads, args.parakeet_jsonl.read_text().splitlines()) if r}
        all_ids = list(c_map.keys())
        accepted = 0
        args.out_jsonl.parent.mkdir(parents=True, exist_ok=True)
        with args.out_jsonl.open("x", encoding="utf-8") as fh:
            for cid in all_ids:
                chosen, reason = select_consensus_transcript(
                    c_map.get(cid),
                    q_map.get(cid),
                    p_map.get(cid),
                    max_pair_wer=args.max_pair_wer,
                )
                if chosen is not None:
                    accepted += 1
                    hyp = chosen
                else:
                    # For full 300-clip WER comparison, fallback to Cohere2 while flagging consensus=False
                    hyp = c_map.get(cid) or p_map.get(cid) or q_map.get(cid) or ""
                fh.write(
                    json.dumps(
                        {"id": cid, "hyp": hyp, "consensus_accepted": chosen is not None, "reason": reason},
                        ensure_ascii=False,
                    )
                    + "\n"
                )
        print(f"Jury consensus accepted {accepted}/{len(all_ids)} ({100.0*accepted/max(1,len(all_ids)):.1f}%) clips")
    return 0


if __name__ == "__main__":
    sys.exit(main())
