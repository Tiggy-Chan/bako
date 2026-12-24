#!/usr/bin/env python3
"""Compute Projected Rank-2 refusal orthogonal basis B[il] (2048 x 2) from dumped residuals.

Follows Arditi et al. + Grimjim Projected Abliteration + OpenUncensored dual-mode rank-2 QR basis:
  1. r_off = mean(H_harmful_off) - mean(H_harmless_off)
  2. r_on  = mean(H_harmful_on)  - mean(H_harmless_on)
  3. Project out harmless mean direction u_hl from r_off / r_on to preserve benign semantics.
  4. Orthogonalize [r_off_p, r_on_p] via QR -> B[il] in R^{dim x 2}.
  5. Compare cosine / principal subspace angles against OpenUncensored edit.safetensors!
"""
from __future__ import annotations

import argparse
import struct
from pathlib import Path

import numpy as np
import torch
from safetensors import safe_open
from safetensors.torch import save_file


def load_residuals(path: Path) -> np.ndarray:
    data = path.read_bytes()
    n_prompts, n_layers, dim = struct.unpack_from("<III", data, 0)
    arr = np.frombuffer(data, dtype=np.float32, offset=12)
    assert arr.size == n_prompts * n_layers * dim, f"{path}: size mismatch {arr.size} != {n_prompts*n_layers*dim}"
    return arr.reshape(n_prompts, n_layers, dim)


def project_out(v: np.ndarray, u: np.ndarray) -> np.ndarray:
    un = u / (np.linalg.norm(u) + 1e-12)
    return v - np.dot(v, un) * un


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--harmful-off", type=Path, required=True)
    ap.add_argument("--harmless-off", type=Path, required=True)
    ap.add_argument("--harmful-on", type=Path, required=True)
    ap.add_argument("--harmless-on", type=Path, required=True)
    ap.add_argument("--compare-ou", type=Path, default=None)
    ap.add_argument("--out", type=Path, required=True)
    args = ap.parse_args()

    hf_off = load_residuals(args.harmful_off)
    hl_off = load_residuals(args.harmless_off)
    hf_on = load_residuals(args.harmful_on)
    hl_on = load_residuals(args.harmless_on)
    n_layers = hf_off.shape[1]
    dim = hf_off.shape[2]
    print(f"Loaded residuals: n_layers={n_layers}, dim={dim}, N={hf_off.shape[0]}")

    ou = None
    if args.compare_ou and args.compare_ou.is_file():
        ou = safe_open(str(args.compare_ou), framework="pt")

    tensors: dict[str, torch.Tensor] = {}
    print(f"\n{'L':>2s} {'||r_off||':>10s} {'||r_on||':>10s} {'cos(off,on)':>11s} {'OU_sv1':>8s} {'OU_sv2':>8s}")
    for il in range(n_layers):
        mu_hf_off = hf_off[:, il, :].mean(axis=0).astype(np.float64)
        mu_hl_off = hl_off[:, il, :].mean(axis=0).astype(np.float64)
        mu_hf_on = hf_on[:, il, :].mean(axis=0).astype(np.float64)
        mu_hl_on = hl_on[:, il, :].mean(axis=0).astype(np.float64)

        r_off = project_out(mu_hf_off - mu_hl_off, mu_hl_off)
        r_on = project_out(mu_hf_on - mu_hl_on, mu_hl_on)
        n_off = float(np.linalg.norm(r_off))
        n_on = float(np.linalg.norm(r_on))
        u_off = r_off / (n_off + 1e-12)
        u_on = r_on / (n_on + 1e-12)
        cos_oo = float(np.dot(u_off, u_on))

        Q, _ = np.linalg.qr(np.stack([u_off, u_on], axis=1))  # [dim, 2]
        assert Q.shape == (dim, 2)
        tensors[f"layer.{il}.B"] = torch.from_numpy(Q.astype(np.float32))
        tensors[f"layer.{il}.r_off"] = torch.from_numpy(u_off.astype(np.float32))
        tensors[f"layer.{il}.r_on"] = torch.from_numpy(u_on.astype(np.float32))

        sv_str = ""
        if ou is not None:
            for k in (
                f"model.language_model.layers.{il}.mlp.experts.down_proj.B",
                f"model.language_model.layers.{il}.self_attn.o_proj.weight.B",
                f"model.language_model.layers.{il}.linear_attn.out_proj.weight.B",
            ):
                if k in ou.keys():
                    B_ou = ou.get_tensor(k).double().numpy()
                    svs = np.linalg.svd(Q.T @ B_ou, compute_uv=False)
                    sv_str = f" {svs[0]:8.4f} {svs[1]:8.4f}"
                    break
        print(f"{il:2d} {n_off:10.3f} {n_on:10.3f} {cos_oo:11.4f}{sv_str}")

    save_file(tensors, str(args.out))
    print(f"\nSaved {len(tensors)} tensors -> {args.out}")


if __name__ == "__main__":
    main()
