#!/usr/bin/env python3
"""Distributed 4-Spark DACH v2 Super-Mix Dataset Builder & 3-Teacher Jury Verifier.

Builds `/work/prepared_v2_supermix` (never overwriting existing directories) across ranks 0..3:
1. Carries over our verified `v1` DACH + Room-Mic + Swiss cuts (`584.7h`: Common Voice 22 DE incl. AT/CH,
   TUDA-De distant room mic, VoxPopuli DE, FLEURS DE, initial 125.6h Swiss Parliaments), strictly
   filtering out any clip overlapping with the frozen 300-clip `bench300_manifest.jsonl`.
2. Expands **Swiss German & Regional Dialects** (`MIT` + `CC-BY-4.0`):
   - Streams remaining `i4ds/spc_r_segmented` `train/shard_*.parquet` shards not yet on disk to reach
     the full ~293 hours of Swiss German, plus `UdS-LSV/Saar-Voice` (`train-00000..00003.parquet`, `CC-BY-4.0`).
3. Restores **Rich German Vocabulary (`MLS-DE`, `CC-BY-4.0`)** with a **100% Word-Exact Lock**:
   - Streams `facebook/multilingual_librispeech` `german/train-*.parquet` shards per rank, runs our
     large teacher ensemble (`Cohere Transcribe 2.0` + `Parakeet-DACH v2.1`) to restore German noun
     capitalization, `ß`, digits, and punctuation, and keeps ONLY 100% word-exact matches.
4. Curates **Modern Conversational German & Denglisch (`espnet/yodas2` `de`, `CC-BY-4.0`)** via **2-of-3 Teacher Jury**:
   - Streams `data/de000` & `data/de100` tarballs, groups adjacent subtitle spans into full 6–15 s sentences
     (prioritizing Denglisch / English-in-German / everyday speech), runs `Cohere 2.0 (2B)` + `Qwen3-ASR (1.7B)`
     + `Parakeet-DACH v2.1`, and accepts ONLY clips where >= 2 independent teachers agree (`pair_wer <= 0.08`).
"""

from __future__ import annotations

import argparse
import gzip
import io
import json
import os
import re
import tarfile
from collections import Counter
from pathlib import Path

from config import assert_corpus_allowed, is_word_exact_restoration, sanitize_for_tinyasr_vocab
from eval_bench300 import normalize_words
from prepare_dach_cuts import make_lhotse_supervision_cut
from teacher_jury_v2 import select_consensus_transcript

DENGLISCH_HINT_RE = re.compile(
    r"\b(app|apps|update|updates|online|team|software|hardware|server|cloud|ai|ki|chat|mail|email|"
    r"website|web|video|podcast|stream|streaming|gaming|gamer|account|login|backup|setup|feature|"
    r"bug|release|code|coding|developer|start-?up|business|marketing|management|manager|meeting|"
    r"call|remote|homeoffice|workflow|projekt|sprint|feedback|review|design|layout|smartphone|"
    r"iphone|android|pixel|google|apple|microsoft|linux|windows|open|source|github|docker)\b",
    re.IGNORECASE,
)


def load_bench300_blocklist(bench_manifest: Path) -> set[str]:
    blocked: set[str] = set()
    for line in bench_manifest.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        r = json.loads(line)
        key = " ".join(normalize_words(r["text"], swiss_ss=True))
        if key:
            blocked.add(key)
    return blocked


def merge_yodas_utterance_spans(
    utt_dict: dict[str, str],
    min_dur: float = 5.5,
    max_dur: float = 15.0,
    max_gap: float = 1.1,
) -> list[tuple[float, float, str, bool]]:
    """Group short YODAS2 subtitle lines into natural 5.5..15.0 s speech windows."""
    parsed: list[tuple[float, float, str]] = []
    for key, raw_txt in utt_dict.items():
        parts = key.rsplit("-", 3)
        if len(parts) < 4:
            continue
        try:
            s_sec = int(parts[-2]) / 100.0
            e_sec = int(parts[-1]) / 100.0
        except ValueError:
            continue
        if e_sec > s_sec + 0.2 and raw_txt.strip():
            parsed.append((s_sec, e_sec, raw_txt.strip()))
    parsed.sort(key=lambda x: x[0])

    windows: list[tuple[float, float, str, bool]] = []
    cur_s, cur_e, cur_txts = -1.0, -1.0, []
    for s_sec, e_sec, txt in parsed:
        if cur_s < 0:
            cur_s, cur_e, cur_txts = s_sec, e_sec, [txt]
            continue
        if (s_sec - cur_e) <= max_gap and (e_sec - cur_s) <= max_dur:
            cur_e = e_sec
            cur_txts.append(txt)
        else:
            dur = cur_e - cur_s
            if min_dur <= dur <= max_dur:
                joined = " ".join(cur_txts)
                windows.append((cur_s, cur_e, joined, bool(DENGLISCH_HINT_RE.search(joined))))
            cur_s, cur_e, cur_txts = s_sec, e_sec, [txt]
    if cur_s >= 0 and min_dur <= (cur_e - cur_s) <= max_dur:
        joined = " ".join(cur_txts)
        windows.append((cur_s, cur_e, joined, bool(DENGLISCH_HINT_RE.search(joined))))
    return windows


def extract_rank_raw_candidates(
    rank: int,
    world_size: int,
    work_dir: Path,
    bench_manifest: Path,
    target_spc_extra_hours: float = 42.0,
    target_mls_hours: float = 75.0,
    target_yodas_hours: float = 75.0,
) -> dict:
    """Phase 2A (runs concurrently on all 4 Sparks): extract new FLAC shards per rank."""
    import numpy as np
    import pyarrow.parquet as pq
    import soundfile as sf
    from huggingface_hub import HfApi, hf_hub_download

    assert_corpus_allowed("i4ds/spc_r_segmented", "MIT")
    assert_corpus_allowed("UdS-LSV/Saar-Voice", "CC-BY-4.0")
    assert_corpus_allowed("facebook/multilingual_librispeech", "CC-BY-4.0")
    assert_corpus_allowed("espnet/yodas2", "CC-BY-4.0")

    blocked = load_bench300_blocklist(bench_manifest)
    stage_dir = work_dir / "v2_raw_shards" / f"rank{rank}"
    audio_dir = stage_dir / "audio"
    dl_tmp = stage_dir / "tmp_dl"
    audio_dir.mkdir(parents=True, exist_ok=True)
    dl_tmp.mkdir(parents=True, exist_ok=True)

    summary_file = stage_dir / "extract_done.json"
    if summary_file.is_file():
        return json.loads(summary_file.read_text(encoding="utf-8"))

    stats = Counter()

    def save_16k_flac(raw_bytes: bytes, dst: Path) -> float | None:
        try:
            data, sr = sf.read(io.BytesIO(raw_bytes), dtype="float32", always_2d=False)
            if data.ndim > 1:
                data = data.mean(axis=1)
            if sr != 16000:
                n_out = int(round(len(data) * 16000.0 / sr))
                if n_out < 6400:
                    return None
                data = np.interp(
                    np.linspace(0.0, 1.0, n_out, endpoint=False),
                    np.linspace(0.0, 1.0, len(data), endpoint=False),
                    data,
                ).astype(np.float32)
            dur = len(data) / 16000.0
            if dur < 0.8 or dur > 28.0:
                return None
            sf.write(str(dst), data, 16000, subtype="PCM_16")
            return round(dur, 4)
        except Exception:
            return None

    # 1. Extra Swiss Parliaments (i4ds/spc_r_segmented, MIT) + Saar-Voice (CC-BY-4.0) -> direct human labels!
    direct_jsonl = stage_dir / "direct_dialect.jsonl"
    spc_hours = 0.0
    with direct_jsonl.open("w", encoding="utf-8") as f_dir:
        # Saar-Voice has 4 train parquet files: 1 per rank!
        sv_file = f"data/train-{rank:05d}-of-00004.parquet"
        try:
            p_sv = Path(hf_hub_download("UdS-LSV/Saar-Voice", repo_type="dataset", filename=sv_file, local_dir=str(dl_tmp)))
            tbl = pq.read_table(p_sv)
            cols = tbl.column_names
            txt_col = next((c for c in ("text", "sentence", "transcription", "transcript") if c in cols), None)
            aud_col = next((c for c in ("audio", "sound", "wav") if c in cols), None)
            if txt_col and aud_col:
                for i in range(tbl.num_rows):
                    txt = str(tbl[txt_col][i].as_py() or "").strip()
                    aud = tbl[aud_col][i].as_py()
                    b = aud.get("bytes") if isinstance(aud, dict) else None
                    if not b or len(txt) < 3:
                        continue
                    key = " ".join(normalize_words(txt, swiss_ss=True))
                    if not key or key in blocked:
                        continue
                    clean = sanitize_for_tinyasr_vocab(txt, language="de")
                    if len(clean) < 3:
                        continue
                    dst = audio_dir / f"saar_r{rank}_{i:06d}.flac"
                    dur = save_16k_flac(b, dst)
                    if dur:
                        f_dir.write(json.dumps({"id": dst.stem, "audio_filepath": str(dst), "duration": dur, "text": clean, "source": "UdS-LSV/Saar-Voice", "dialect": True}, ensure_ascii=False) + "\n")
                        stats["saar_hours"] += dur / 3600.0
            p_sv.unlink(missing_ok=True)
        except Exception as exc:
            print(f"[rank {rank}] Saar-Voice warn: {exc}", flush=True)

        # Remaining SPC shards (start from shard 56..129, striped by rank, since 0..55 were in v1's 125.6h)
        for s_idx in range(56 + rank, 130, world_size):
            if spc_hours >= target_spc_extra_hours:
                break
            s_name = f"train/shard_{s_idx:05d}.parquet"
            try:
                p_spc = Path(hf_hub_download("i4ds/spc_r_segmented", repo_type="dataset", filename=s_name, local_dir=str(dl_tmp)))
                tbl = pq.read_table(p_spc)
                cols = tbl.column_names
                txt_col = next((c for c in ("text", "sentence", "transcript") if c in cols), "text")
                aud_col = next((c for c in ("audio", "wav") if c in cols), "audio")
                for i in range(tbl.num_rows):
                    if spc_hours >= target_spc_extra_hours:
                        break
                    txt = str(tbl[txt_col][i].as_py() or "").strip()
                    aud = tbl[aud_col][i].as_py()
                    b = aud.get("bytes") if isinstance(aud, dict) else None
                    if not b or len(txt) < 3:
                        continue
                    key = " ".join(normalize_words(txt, swiss_ss=True))
                    if not key or key in blocked:
                        continue
                    clean = sanitize_for_tinyasr_vocab(txt, language="de")
                    if len(clean) < 3:
                        continue
                    dst = audio_dir / f"spc2_r{rank}_s{s_idx:03d}_{i:05d}.flac"
                    dur = save_16k_flac(b, dst)
                    if dur:
                        f_dir.write(json.dumps({"id": dst.stem, "audio_filepath": str(dst), "duration": dur, "text": clean, "source": "swiss-parliaments-corpus-v2", "dialect": True}, ensure_ascii=False) + "\n")
                        spc_hours += dur / 3600.0
                        stats["spc_extra_hours"] += dur / 3600.0
                p_spc.unlink(missing_ok=True)
            except Exception as exc:
                print(f"[rank {rank}] SPC {s_name} warn: {exc}", flush=True)

    # 2. MLS German raw candidates for 3-Teacher Word-Exact Casing/Punctuation Restoration
    mls_raw_jsonl = stage_dir / "mls_raw_candidates.jsonl"
    mls_hours = 0.0
    with mls_raw_jsonl.open("w", encoding="utf-8") as f_mls:
        for m_idx in range(rank, 63, world_size):
            if mls_hours >= target_mls_hours:
                break
            m_name = f"german/train-{m_idx:05d}-of-00063.parquet"
            try:
                p_mls = Path(hf_hub_download("facebook/multilingual_librispeech", repo_type="dataset", filename=m_name, local_dir=str(dl_tmp)))
                tbl = pq.read_table(p_mls)
                cols = tbl.column_names
                txt_col = next((c for c in ("transcript", "text", "original_text") if c in cols), "transcript")
                aud_col = "audio"
                for i in range(tbl.num_rows):
                    if mls_hours >= target_mls_hours:
                        break
                    txt = str(tbl[txt_col][i].as_py() or "").strip()
                    aud = tbl[aud_col][i].as_py()
                    b = aud.get("bytes") if isinstance(aud, dict) else None
                    if not b or len(txt) < 6:
                        continue
                    key = " ".join(normalize_words(txt, swiss_ss=True))
                    if not key or key in blocked:
                        continue
                    dst = audio_dir / f"mls_r{rank}_s{m_idx:02d}_{i:05d}.flac"
                    dur = save_16k_flac(b, dst)
                    if dur:
                        f_mls.write(json.dumps({"id": dst.stem, "wav": str(dst), "audio_filepath": str(dst), "duration": dur, "raw_mls_text": txt}, ensure_ascii=False) + "\n")
                        mls_hours += dur / 3600.0
                        stats["mls_candidate_hours"] += dur / 3600.0
                p_mls.unlink(missing_ok=True)
            except Exception as exc:
                print(f"[rank {rank}] MLS {m_name} warn: {exc}", flush=True)

    # 3. YODAS2 German conversational & Denglisch candidates for 2-of-3 Teacher Jury Consensus
    yodas_raw_jsonl = stage_dir / "yodas_raw_candidates.jsonl"
    yodas_hours = 0.0
    api = HfApi()
    y_files = api.list_repo_files("espnet/yodas2", repo_type="dataset")
    de_tars = sorted(f for f in y_files if f.startswith(("data/de000/audio/", "data/de100/audio/")) and f.endswith(".tar.gz"))
    rank_tars = de_tars[rank::world_size]
    with yodas_raw_jsonl.open("w", encoding="utf-8") as f_yod:
        for t_rel in rank_tars:
            if yodas_hours >= target_yodas_hours:
                break
            j_rel = t_rel.replace("/audio/", "/text/").replace(".tar.gz", ".json")
            if j_rel not in y_files:
                continue
            try:
                j_path = Path(hf_hub_download("espnet/yodas2", repo_type="dataset", filename=j_rel, local_dir=str(dl_tmp)))
                meta_list = json.loads(j_path.read_text(encoding="utf-8"))
                by_aid = {item["audio_id"]: item.get("text", {}) for item in meta_list if "audio_id" in item}
                t_path = Path(hf_hub_download("espnet/yodas2", repo_type="dataset", filename=t_rel, local_dir=str(dl_tmp)))
                with tarfile.open(t_path, "r:gz") as tf:
                    for member in tf:
                        if yodas_hours >= target_yodas_hours:
                            break
                        if not member.isfile() or not member.name.endswith(".wav"):
                            continue
                        aid = Path(member.name).stem
                        utt_dict = by_aid.get(aid)
                        if not utt_dict:
                            continue
                        windows = merge_yodas_utterance_spans(utt_dict)
                        if not windows:
                            continue
                        # Prioritize Denglisch-bearing windows + clean conversational windows (cap per video for speaker diversity!)
                        windows.sort(key=lambda w: (not w[3], w[0]))
                        selected = windows[:18]
                        fobj = tf.extractfile(member)
                        if not fobj:
                            continue
                        wav_bytes = fobj.read()
                        full_a, sr = sf.read(io.BytesIO(wav_bytes), dtype="float32", always_2d=False)
                        if full_a.ndim > 1:
                            full_a = full_a.mean(axis=1)
                        for w_i, (s_sec, e_sec, raw_sub, is_deng) in enumerate(selected):
                            if yodas_hours >= target_yodas_hours:
                                break
                            key = " ".join(normalize_words(raw_sub, swiss_ss=True))
                            if not key or key in blocked:
                                continue
                            i0 = max(0, int(round(s_sec * sr)))
                            i1 = min(len(full_a), int(round(e_sec * sr)))
                            seg = full_a[i0:i1]
                            if sr != 16000 and len(seg) > 8000:
                                n_out = int(round(len(seg) * 16000.0 / sr))
                                seg = np.interp(
                                    np.linspace(0.0, 1.0, n_out, endpoint=False),
                                    np.linspace(0.0, 1.0, len(seg), endpoint=False),
                                    seg,
                                ).astype(np.float32)
                            dur = round(len(seg) / 16000.0, 4)
                            if dur < 4.5 or dur > 16.0:
                                continue
                            dst = audio_dir / f"yodas_r{rank}_{aid}_{w_i:03d}.flac"
                            sf.write(str(dst), seg, 16000, subtype="PCM_16")
                            f_yod.write(
                                json.dumps(
                                    {
                                        "id": dst.stem,
                                        "wav": str(dst),
                                        "audio_filepath": str(dst),
                                        "duration": dur,
                                        "raw_yodas_hint": raw_sub,
                                        "is_denglisch": is_deng,
                                    },
                                    ensure_ascii=False,
                                )
                                + "\n"
                            )
                            yodas_hours += dur / 3600.0
                            stats["yodas_candidate_hours"] += dur / 3600.0
                            if is_deng:
                                stats["yodas_denglisch_hours"] += dur / 3600.0
                t_path.unlink(missing_ok=True)
                j_path.unlink(missing_ok=True)
            except Exception as exc:
                print(f"[rank {rank}] YODAS2 {t_rel} warn: {exc}", flush=True)

    result = {k: round(v, 2) for k, v in stats.items()}
    summary_file.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    os.system(f"chmod -R a+rwX {stage_dir.parent}")
    print(f"[rank {rank}] Phase 2A extraction complete: {result}", flush=True)
    return result


def assemble_v2_cutsets(
    work_dir: Path,
    bench_manifest: Path,
    out_dir: Path,
) -> dict:
    """Phase 2C: Fuse multi-teacher labels + base v1 DACH cuts into Lhotse v2 CutSets."""
    if out_dir.exists() and any(out_dir.iterdir()):
        raise FileExistsError(f"Refusing to overwrite non-empty output directory: {out_dir}")
    out_dir.mkdir(parents=True, exist_ok=True)

    blocked = load_bench300_blocklist(bench_manifest)
    stats = Counter()

    f_core = gzip.open(out_dir / "train_de_core_room.jsonl.gz", "wt", encoding="utf-8")
    f_dial = gzip.open(out_dir / "train_de_swiss_dialect.jsonl.gz", "wt", encoding="utf-8")
    f_yod = gzip.open(out_dir / "train_de_yodas_denglisch.jsonl.gz", "wt", encoding="utf-8")
    f_mls = gzip.open(out_dir / "train_de_mls_restored.jsonl.gz", "wt", encoding="utf-8")

    # 1. Base v1 cuts (strictly checked against bench300 blocklist!)
    v1_de = work_dir / "prepared_full664h" / "train_de.jsonl.gz"
    with gzip.open(v1_de, "rt", encoding="utf-8") as fh:
        for line in fh:
            c = json.loads(line)
            sup = c["supervisions"][0]
            key = " ".join(normalize_words(sup["text"], swiss_ss=True))
            if not key or key in blocked:
                stats["v1_blocked_overlap"] += 1
                continue
            src = sup.get("custom", {}).get("source", "")
            dur_h = float(c["duration"]) / 3600.0
            if "swiss" in src:
                f_dial.write(line)
                stats["hours_swiss_dialect"] += dur_h
            else:
                f_core.write(line)
                stats["hours_core_room"] += dur_h

    # 2. Per-rank new shards (direct dialect + teacher-verified MLS + teacher-jury YODAS2)
    cut_idx = 0
    for rank in range(4):
        sdir = work_dir / "v2_raw_shards" / f"rank{rank}"
        direct_p = sdir / "direct_dialect.jsonl"
        if direct_p.is_file():
            with direct_p.open("r", encoding="utf-8") as f_dp:
                for line in f_dp:
                    if not line.strip():
                        continue
                    r = json.loads(line)
                    apath = r["audio_filepath"].replace(str(work_dir), "/work")
                    cut = make_lhotse_supervision_cut(
                        f"v2d_{cut_idx:07d}", apath, float(r["duration"]), r["text"], "de", r["source"]
                    )
                    cut_idx += 1
                    f_dial.write(json.dumps(cut, ensure_ascii=False) + "\n")
                    stats["hours_swiss_dialect"] += float(r["duration"]) / 3600.0

        # MLS word-exact restored
        mls_raw = sdir / "mls_raw_candidates.jsonl"
        mls_c = sdir / "mls_cohere2.jsonl"
        mls_p = sdir / "mls_parakeet.jsonl"
        if mls_raw.is_file() and (mls_c.is_file() or mls_p.is_file()):
            c_map = {json.loads(l)["id"]: json.loads(l)["hyp"] for l in mls_c.open(encoding="utf-8") if l.strip()} if mls_c.is_file() else {}
            p_map = {json.loads(l)["id"]: json.loads(l)["hyp"] for l in mls_p.open(encoding="utf-8") if l.strip()} if mls_p.is_file() else {}
            with mls_raw.open("r", encoding="utf-8") as f_mr:
                for line in f_mr:
                    if not line.strip():
                        continue
                    r = json.loads(line)
                    cid = r["id"]
                    chosen, _ = select_consensus_transcript(
                        c_map.get(cid), None, p_map.get(cid), raw_human_text=r["raw_mls_text"]
                    )
                    if chosen:
                        apath = r["audio_filepath"].replace(str(work_dir), "/work")
                        cut = make_lhotse_supervision_cut(
                            f"v2m_{cut_idx:07d}", apath, float(r["duration"]), chosen, "de", "mls-de-jury-word-exact"
                        )
                        cut_idx += 1
                        f_mls.write(json.dumps(cut, ensure_ascii=False) + "\n")
                        stats["hours_mls_restored"] += float(r["duration"]) / 3600.0
                        stats["mls_accepted"] += 1
                    else:
                        stats["mls_rejected"] += 1

        # YODAS2 2-of-3 teacher jury consensus
        y_raw = sdir / "yodas_raw_candidates.jsonl"
        y_c = sdir / "yodas_cohere2.jsonl"
        y_q = sdir / "yodas_qwen3.jsonl"
        y_p = sdir / "yodas_parakeet.jsonl"
        if y_raw.is_file():
            c_map = {json.loads(l)["id"]: json.loads(l)["hyp"] for l in y_c.open(encoding="utf-8") if l.strip()} if y_c.is_file() else {}
            q_map = {json.loads(l)["id"]: json.loads(l)["hyp"] for l in y_q.open(encoding="utf-8") if l.strip()} if y_q.is_file() else {}
            p_map = {json.loads(l)["id"]: json.loads(l)["hyp"] for l in y_p.open(encoding="utf-8") if l.strip()} if y_p.is_file() else {}
            with y_raw.open("r", encoding="utf-8") as f_yr:
                for line in f_yr:
                    if not line.strip():
                        continue
                    r = json.loads(line)
                    cid = r["id"]
                    chosen, _ = select_consensus_transcript(
                        c_map.get(cid), q_map.get(cid), p_map.get(cid), max_pair_wer=0.08
                    )
                    if chosen:
                        apath = r["audio_filepath"].replace(str(work_dir), "/work")
                        cut = make_lhotse_supervision_cut(
                            f"v2y_{cut_idx:07d}", apath, float(r["duration"]), chosen, "de", "yodas2-de-jury-2of3"
                        )
                        cut_idx += 1
                        f_yod.write(json.dumps(cut, ensure_ascii=False) + "\n")
                        stats["hours_yodas_jury"] += float(r["duration"]) / 3600.0
                        stats["yodas_accepted"] += 1
                    else:
                        stats["yodas_rejected"] += 1

    for fh in (f_core, f_dial, f_yod, f_mls):
        fh.close()

    # Build mix_de_v2.json across non-empty manifests
    mix_weights = {}
    candidates = [
        ("train_de_core_room.jsonl.gz", 0.34, stats["hours_core_room"]),
        ("train_de_swiss_dialect.jsonl.gz", 0.30, stats["hours_swiss_dialect"]),
        ("train_de_yodas_denglisch.jsonl.gz", 0.22, stats["hours_yodas_jury"]),
        ("train_de_mls_restored.jsonl.gz", 0.14, stats["hours_mls_restored"]),
    ]
    for fname, w, hrs in candidates:
        if hrs > 0.05:
            mix_weights[str(Path("/work") / out_dir.name / fname)] = w

    (out_dir / "mix_de_v2.json").write_text(json.dumps(mix_weights, indent=2) + "\n", encoding="utf-8")
    summary = {k: (round(v, 2) if isinstance(v, float) else v) for k, v in stats.items()}
    summary["total_hours"] = round(
        stats["hours_core_room"]
        + stats["hours_swiss_dialect"]
        + stats["hours_yodas_jury"]
        + stats["hours_mls_restored"],
        2,
    )
    (out_dir / "summary_v2.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print("Assembled v2 Super-Mix:", json.dumps(summary, indent=2), flush=True)
    return summary


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = p.add_subparsers(dest="cmd", required=True)

    ex = sub.add_parser("extract-rank")
    ex.add_argument("--rank", type=int, required=True)
    ex.add_argument("--world-size", type=int, default=4)
    ex.add_argument("--work-dir", type=Path, default=Path("/home/plusultra/opendictate-tinyasr-dach"))
    ex.add_argument("--bench-manifest", type=Path, required=True)
    ex.add_argument("--spc-hours", type=float, default=42.0)
    ex.add_argument("--mls-hours", type=float, default=75.0)
    ex.add_argument("--yodas-hours", type=float, default=75.0)

    asm = sub.add_parser("assemble")
    asm.add_argument("--work-dir", type=Path, default=Path("/home/plusultra/opendictate-tinyasr-dach"))
    asm.add_argument("--bench-manifest", type=Path, required=True)
    asm.add_argument("--out-dir", type=Path, required=True)

    args = p.parse_args(argv)
    if args.cmd == "extract-rank":
        extract_rank_raw_candidates(
            rank=args.rank,
            world_size=args.world_size,
            work_dir=args.work_dir,
            bench_manifest=args.bench_manifest,
            target_spc_extra_hours=args.spc_hours,
            target_mls_hours=args.mls_hours,
            target_yodas_hours=args.yodas_hours,
        )
    elif args.cmd == "assemble":
        assemble_v2_cutsets(
            work_dir=args.work_dir,
            bench_manifest=args.bench_manifest,
            out_dir=args.out_dir,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
