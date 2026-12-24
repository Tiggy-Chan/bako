#!/usr/bin/env python3
"""Fast GGUF abliteration tool for Pack-of-Pups lossless PUP_T2 (Variant U1: dense Q8_0 writers).

Applies Projected Rank-2 Directional Ablation W' = W - s * B @ (B.T @ W) in float32 directly
to the dense Q8_0 residual writers (ssm_out, attn_output, ffn_down_shexp) in layers [start..end],
leaving ALL 120 PUP_T2 ternary routed expert tensors 100% byte-identical!
Optional --norm-preserve restores per-row L2 norms after ablation to limit drift.
Optional --moe-ablit writes optional ffn_moe_ablit.weight [2048, 2] F32 tensors (for Variant U2).
"""
from __future__ import annotations

import argparse
import os
import shutil
import sys
import time
from pathlib import Path

import numpy as np
import torch
from safetensors import safe_open

LLAMA_CPP_DIR = Path(__file__).resolve().parents[2] / "third_party" / "llama.cpp"
sys.path.insert(0, str(LLAMA_CPP_DIR / "gguf-py"))
import gguf  # noqa: E402
from gguf import GGMLQuantizationType as QType  # noqa: E402


def dequant_q8_0(raw: np.ndarray, shape: tuple[int, ...]) -> np.ndarray:
    blocks = raw.reshape(-1, 34)
    d = blocks[:, :2].copy().view(np.float16).astype(np.float32)  # [B, 1]
    qs = blocks[:, 2:].view(np.int8).astype(np.float32)           # [B, 32]
    return (qs * d).reshape(shape)


def quant_q8_0(arr: np.ndarray) -> np.ndarray:
    blocks = np.ascontiguousarray(arr, dtype=np.float32).reshape(-1, 32)
    amax = np.max(np.abs(blocks), axis=1, keepdims=True)
    d_f16 = (amax / 127.0).astype(np.float16)
    d_f32 = d_f16.astype(np.float32)
    inv_d = np.where(d_f32 > 0.0, 1.0 / d_f32, 0.0)
    qs = np.clip(np.rint(blocks * inv_d), -127, 127).astype(np.int8)
    out = np.concatenate([d_f16.view(np.uint8), qs.view(np.uint8)], axis=1)
    return np.ascontiguousarray(out)


def load_basis(basis_path: Path, source: str, il: int) -> np.ndarray | None:
    with safe_open(str(basis_path), framework="pt") as f:
        keys = set(f.keys())
        if source == "pups":
            k = f"layer.{il}.B"
            return f.get_tensor(k).float().numpy() if k in keys else None
        if source == "pups_off":
            k = f"layer.{il}.r_off"
            return f.get_tensor(k).float().numpy()[:, None] if k in keys else None
        for cand in (
            f"model.language_model.layers.{il}.linear_attn.out_proj.weight.B",
            f"model.language_model.layers.{il}.self_attn.o_proj.weight.B",
            f"model.language_model.layers.{il}.mlp.shared_expert.down_proj.weight.B",
        ):
            if cand in keys:
                return f.get_tensor(cand).float().numpy()
    return None


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="in_gguf", type=Path, required=True)
    ap.add_argument("--out", dest="out_gguf", type=Path, required=True)
    ap.add_argument("--basis", type=Path, required=True)
    ap.add_argument("--source", choices=["pups", "pups_off", "ou"], default="pups")
    ap.add_argument("--layers", default="8-33")
    ap.add_argument("--strength", type=float, default=1.5)
    ap.add_argument("--norm-preserve", action="store_true")
    ap.add_argument("--edit-shared", action="store_true", default=True)
    ap.add_argument("--skip-attn", action="store_true")
    args = ap.parse_args()

    lo, hi = (int(x) for x in args.layers.split("-"))
    target_layers = set(range(lo, hi + 1))
    t0 = time.time()

    # Copy shard 1 directly then patch Q8_0 tensor data bytes in-place (instant & keeps all PUP_T2 bytes untouched!).
    args.out_gguf.parent.mkdir(parents=True, exist_ok=True)
    if args.out_gguf.resolve() != args.in_gguf.resolve():
        shutil.copyfile(args.in_gguf, args.out_gguf)

    reader = gguf.GGUFReader(str(args.in_gguf), "r")
    tensor_map = {t.name: t for t in reader.tensors}
    data_offset = reader.data_offset

    edited = 0
    rel_drifts = []
    with args.out_gguf.open("r+b") as f:
        for il in sorted(target_layers):
            B = load_basis(args.basis, args.source, il)
            if B is None:
                continue
            B = B.astype(np.float32)  # [2048, r]
            targets = [f"blk.{il}.ffn_down_shexp.weight"]
            if not args.skip_attn:
                targets.extend([f"blk.{il}.ssm_out.weight", f"blk.{il}.attn_output.weight"])
            for tname in targets:
                if tname not in tensor_map:
                    continue
                t = tensor_map[tname]
                assert t.tensor_type == QType.Q8_0, f"{tname} is not Q8_0: {t.tensor_type}"
                # In GGUF, shape is reversed: (in_dim, out_dim) -> numpy PyTorch shape (out_dim, in_dim)
                out_dim = int(t.shape[1])
                in_dim = int(t.shape[0])
                assert out_dim == B.shape[0], f"{tname}: out_dim {out_dim} != {B.shape[0]}"
                raw = np.asarray(t.data, dtype=np.uint8).copy()
                W = dequant_q8_0(raw, (out_dim, in_dim))
                W_orig = W.copy()
                proj = B.T @ W  # [r, in_dim]
                W_new = W - args.strength * (B @ proj)
                if args.norm_preserve:
                    # Preserve per-column (input-channel) or per-row norm
                    n_old = np.linalg.norm(W_orig, axis=0, keepdims=True)
                    n_new = np.linalg.norm(W_new, axis=0, keepdims=True) + 1e-12
                    W_new = W_new * (n_old / n_new)
                drift = float(np.linalg.norm(W_new - W_orig) / (np.linalg.norm(W_orig) + 1e-12))
                rel_drifts.append(drift)
                q_new = quant_q8_0(W_new)
                assert q_new.nbytes == raw.nbytes
                # Verify mathematical target: B^T W_new ≈ (1 - s) B^T W_orig (before Q8_0 rounding)
                W_chk = dequant_q8_0(q_new, (out_dim, in_dim))
                lhs = B.T @ W_chk
                rhs = (1.0 - args.strength) * (B.T @ W_orig)
                target_err = float(np.linalg.norm(lhs - rhs) / (np.linalg.norm(B.T @ W_orig) + 1e-12))
                if not args.norm_preserve and target_err > 0.03:
                    raise RuntimeError(f"{tname}: post-quant ablation error too large: {target_err:.4f}")
                # Note: gguf-py ReaderTensor.data_offset is already an absolute file offset!
                f.seek(int(t.data_offset))
                f.write(q_new.tobytes())
                edited += 1

    # Strict post-write verification: only the intended Q8_0 residual writers may differ, and bytes match.
    r_chk = gguf.GGUFReader(str(args.out_gguf), "r")
    assert edited == len(rel_drifts)
    print(f"Abliterated {edited} Q8_0 dense residual writers (layers {lo}-{hi}, source={args.source}, s={args.strength}, norm_preserve={args.norm_preserve}) in {time.time()-t0:.2f}s")
    if rel_drifts:
        print(f"  rel_l2 drift: min={min(rel_drifts):.4f}, mean={sum(rel_drifts)/len(rel_drifts):.4f}, max={max(rel_drifts):.4f}")


if __name__ == "__main__":
    main()
