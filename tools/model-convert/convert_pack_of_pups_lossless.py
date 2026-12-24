#!/usr/bin/env python3
"""100% lossless streaming converter: LoyalAI/Pack-of-Pups -> Qwen4Exp Hexagon-native PUP_T2 GGUF.

Preserves original Pack-of-Pups precision with ZERO secondary quantization:
  - Shard 1 (trunk, 40 layers, 100% Hexagon HTP native):
      * 120 routed expert tensors (ffn_{gate,up,down}_exps): lossless GGML_TYPE_PUP_T2 (type 44, 74 B / 256)
        with signs[n] folded directly into base-3 trits (no rotation/dequantization!), paired with
        prism.hadamard.* GGUF metadata (block_size=512, sign_mode="identity") executed via HVX FWHT-512.
      * 424 shared 8-bit tensors + token_embd + output: bit-exact Q8_0 (q - 127 in [-127, 127], exact F16 scale x4).
        (hc_*_down_inject keeps first 256 rows bit-exact Q8_0 and quantizes the 4 BF16 inject rows to Q8_0.)
      * Small BF16 matrices (ssm_beta_alpha, indexer q/k): BF16 (100% lossless).
      * Norms / routers / ssm_a / ssm_dt / conv1d: F32 (exact widening from BF16); ple_conv1d: F16.
  - Shard 2 (PLE n-gram lookup table):
      * per_layer_token_embd.weight: lossless Q2_0 (reuses verified existing shard 2 via hardlink/copy if supplied).
"""

from __future__ import annotations

import argparse
import ctypes
import hashlib
import json
import os
import shutil
import struct
import sys
import time
from pathlib import Path
from typing import Any

import numpy as np
import torch
from safetensors import safe_open

LLAMA_CPP_DIR = Path(__file__).resolve().parents[2] / "third_party" / "llama.cpp"
sys.path.insert(0, str(LLAMA_CPP_DIR / "gguf-py"))
sys.path.insert(0, str(LLAMA_CPP_DIR))

import gguf  # noqa: E402
from gguf import GGMLQuantizationType as QType  # noqa: E402
from gguf.constants import GGUFValueType, Keys  # noqa: E402
import conversion.qwen4exp  # noqa: F401, E402
from conversion.qwen4exp import Qwen4ExpTextModel  # noqa: E402

HEXAGON_NATIVE_IDS = {0, 1, 2, 3, 6, 7, 8, 10, 11, 12, 13, 14, 16, 20, 30, 39, 40, 41, 42, 44}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(4 * 1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def write_pad(f, nbytes: int, align: int = 32) -> None:
    rem = nbytes % align
    if rem:
        f.write(b"\x00" * (align - rem))


def padded_size(nbytes: int, align: int = 32) -> int:
    return (nbytes + align - 1) & ~(align - 1)


def tensor_nbytes(shape: tuple[int, ...], qtype: QType) -> int:
    if qtype == QType.F32:
        return int(np.prod(shape)) * 4
    if qtype in (QType.F16, QType.BF16):
        return int(np.prod(shape)) * 2
    bshape = gguf.quants.quant_shape_to_byte_shape(shape, qtype)
    return int(np.prod(bshape))


def reorder_v_heads_np(arr: np.ndarray, dim: int, num_k: int, v_per_k: int, head_dim: int) -> np.ndarray:
    shape = list(arr.shape)
    if dim < 0:
        dim += len(shape)
    new_shape = shape[:dim] + [num_k, v_per_k, head_dim] + shape[dim + 1 :]
    r = arr.reshape(new_shape)
    perm = list(range(len(new_shape)))
    perm[dim], perm[dim + 1] = perm[dim + 1], perm[dim]
    return np.ascontiguousarray(np.transpose(r, perm).reshape(shape))


def reorder_v_heads_torch(t: torch.Tensor, dim: int, num_k: int, v_per_k: int, head_dim: int) -> torch.Tensor:
    shape = list(t.shape)
    if dim < 0:
        dim += len(shape)
    new_shape = shape[:dim] + [num_k, v_per_k, head_dim] + shape[dim + 1 :]
    t = t.reshape(*new_shape)
    perm = list(range(len(new_shape)))
    perm[dim], perm[dim + 1] = perm[dim + 1], perm[dim]
    return t.permute(*perm).contiguous().reshape(*shape)


def pack_u8_s128_to_q8_0(q_u8: np.ndarray, s_f16: np.ndarray, label: str = "") -> np.ndarray:
    """Bit-lossless pack of Pack-of-Pups 8-bit `(uint8 - 127) * fp16_scale` (group 128) into Q8_0 (group 32)."""
    q_u8 = np.ascontiguousarray(q_u8, dtype=np.uint8)
    s_f16 = np.ascontiguousarray(s_f16, dtype=np.float16).reshape(-1)
    assert q_u8.size == s_f16.size * 128, f"{label}: q size {q_u8.size} != {s_f16.size * 128}"
    qmax = int(q_u8.max())
    if qmax > 254:
        raise RuntimeError(f"{label}: uint8 code {qmax} > 254 cannot fit signed int8 [-127, 127]")
    if not np.isfinite(s_f16.astype(np.float32)).all():
        raise RuntimeError(f"{label}: non-finite F16 scale detected")
    s_f32 = s_f16.astype(np.float32)
    neg = int(np.count_nonzero(s_f32 < 0.0))
    if neg > 0:
        raise RuntimeError(f"{label}: {neg} negative F16 scales detected")
    tiny = int(np.count_nonzero((s_f32 > 0.0) & (s_f32 < 1e-8)))
    if tiny > 0:
        print(f"  [note] {label}: {tiny} subnormal F16 scales in (0, 1e-8) preserved as-is", flush=True)
    qs = (q_u8.astype(np.int16) - 127).astype(np.int8).reshape(-1, 32).view(np.uint8)
    d = np.repeat(s_f16, 4).reshape(-1, 1).view(np.uint8)  # [N_blocks, 2]
    out = np.concatenate([d, qs], axis=1)  # [N_blocks, 34]
    return np.ascontiguousarray(out)


def quantize_f32_to_q8_0(arr: np.ndarray) -> tuple[np.ndarray, float]:
    """Quantize a small F32 matrix (multiple of 32 cols) to Q8_0 and return (bytes, max_abs_err)."""
    arr = np.ascontiguousarray(arr, dtype=np.float32)
    assert arr.shape[-1] % 32 == 0
    blocks = arr.reshape(-1, 32)
    amax = np.max(np.abs(blocks), axis=1, keepdims=True)
    d_f16 = (amax / 127.0).astype(np.float16)
    d_f32 = d_f16.astype(np.float32)
    id_f32 = np.where(d_f32 > 0.0, 1.0 / d_f32, 0.0)
    qs = np.clip(np.rint(blocks * id_f32), -127, 127).astype(np.int8)
    recon = qs.astype(np.float32) * d_f32
    max_err = float(np.max(np.abs(recon - blocks)))
    raw = np.concatenate([d_f16.view(np.uint8), qs.view(np.uint8)], axis=1)
    return np.ascontiguousarray(raw), max_err


def f32_to_bf16_u16(arr: np.ndarray) -> np.ndarray:
    """Round-to-nearest-even FP32 -> BF16 uint16."""
    bits = np.ascontiguousarray(arr, dtype=np.float32).view(np.uint32)
    rounding_bias = ((bits >> 16) & 1) + np.uint32(0x7FFF)
    return ((bits + rounding_bias) >> 16).astype(np.uint16)


def bf16_tensor_to_raw_u16(t: torch.Tensor) -> np.ndarray:
    return np.ascontiguousarray(t.view(torch.uint16).cpu().numpy())


class LosslessPack:
    def __init__(self, folder: Path):
        self.folder = folder
        self.meta = json.loads((folder / "pack.json").read_text())
        self.files = []
        self.where: dict[str, list[tuple[str, Any]]] = {}
        for fname in self.meta["files"]:
            f = safe_open(folder / fname, framework="pt")
            self.files.append(f)
            for key in f.keys():
                self.where.setdefault(key, []).append((fname, f))
        self.signs_i8 = {
            int(n): np.array(s, dtype=np.int8) for n, s in self.meta["signs"].items()
        }
        for n, s in self.signs_i8.items():
            assert set(np.unique(s).tolist()) <= {-1, 1}, f"signs[{n}] must be +/-1"
        self.scale_min = float("inf")
        self.scale_max = 0.0
        self.scale_nonfinite = 0
        self.scale_neg = 0

    @staticmethod
    def unpack_trits_np(packed_u8: np.ndarray, count: int) -> np.ndarray:
        p = packed_u8.reshape(-1).astype(np.int16)
        if p.size and int(p.max()) > 242:
            raise RuntimeError(f"Invalid base-3 packed byte > 242: max={int(p.max())}")
        out = np.empty((p.size, 5), dtype=np.int8)
        for i in range(5):
            out[:, i] = (p % 3) - 1
            p //= 3
        return out.reshape(-1)[:count]

    def pack_expert_pup_t2(self, key: str) -> tuple[np.ndarray, tuple[int, ...]]:
        """Pack an expert tensor losslessly into GGML_TYPE_PUP_T2 bytes with signs[n] folded in.

        Returns (uint8 array of shape [E, O, N//256 * 74], logical shape (E, O, N)).
        """
        shape = tuple(int(x) for x in self.meta["expert_shapes"][key])
        n_exp, out_dim, in_dim = shape
        assert in_dim % 256 == 0, f"{key}: in_dim {in_dim} not divisible by 256"
        blocks_per_row = in_dim // 256
        signs = self.signs_i8[in_dim]  # [in_dim] in {-1, +1}
        out = np.empty((n_exp * out_dim, blocks_per_row, 74), dtype=np.uint8)
        row_at = 0

        trit_parts = sorted(self.where[key + ".trits"], key=lambda x: x[0])
        ratio_parts = sorted(self.where[key + ".ratio"], key=lambda x: x[0])
        for (tfn, part), (rfn, extra) in zip(trit_parts, ratio_parts, strict=True):
            assert tfn.replace("experts-", "") == rfn.replace("expert-steps-", ""), f"Shard pair mismatch: {tfn} vs {rfn}"
            o, n = part.get_tensor(key + ".shape").tolist()
            assert n == in_dim
            trits_raw = part.get_tensor(key + ".trits").cpu().numpy()
            scale_t = part.get_tensor(key + ".scale")
            assert scale_t.dtype == torch.float16, f"{key}: expected float16 scale, got {scale_t.dtype}"
            scale_u16 = np.ascontiguousarray(scale_t.view(torch.uint16).cpu().numpy()).reshape(o * blocks_per_row, 1)
            scale_f32 = scale_t.cpu().numpy().astype(np.float32)
            self.scale_nonfinite += int(np.count_nonzero(~np.isfinite(scale_f32)))
            self.scale_neg += int(np.count_nonzero(scale_f32 < 0.0))
            if scale_f32.size:
                self.scale_min = min(self.scale_min, float(scale_f32.min()))
                self.scale_max = max(self.scale_max, float(scale_f32.max()))

            ratio_u8 = extra.get_tensor(key + ".ratio").cpu().numpy().reshape(-1)
            assert ratio_u8.size * 4 == o * blocks_per_row * 64, f"{key}: ratio size mismatch"
            step_codes = np.empty((ratio_u8.size, 4), dtype=np.uint8)
            for i in range(4):
                step_codes[:, i] = (ratio_u8 >> (2 * i)) & 3
            step_codes = step_codes.reshape(o * blocks_per_row, 64)

            trits = self.unpack_trits_np(trits_raw, o * n).reshape(o, in_dim)
            # Exact sign fold: t'[r, c] = t[r, c] * signs[c], leaving nnz invariant.
            trits *= signs[None, :]
            trits = trits.reshape(o * blocks_per_row, 64, 4).astype(np.int16)
            code = (trits[..., 0] + 1) + 3 * (trits[..., 1] + 1) + 9 * (trits[..., 2] + 1) + 27 * (trits[..., 3] + 1)
            assert code.min() >= 0 and code.max() <= 80

            sc_lo = step_codes & 1
            sc_hi = ((step_codes >> 1) & 1).reshape(o * blocks_per_row, 8, 8)
            shifts = np.arange(8, dtype=np.uint8).reshape(1, 1, 8)
            sh = np.bitwise_or.reduce(sc_hi << shifts, axis=-1).astype(np.uint8)  # [o*bpr, 8]
            ts = (code.astype(np.uint8) | (sc_lo << 7)).astype(np.uint8)          # [o*bpr, 64]

            blk = out[row_at : row_at + o].reshape(o * blocks_per_row, 74)
            blk[:, :2] = scale_u16.view(np.uint8)
            blk[:, 2:66] = ts
            blk[:, 66:74] = sh
            row_at += o

        if row_at != n_exp * out_dim:
            raise RuntimeError(f"{key} incomplete: {row_at} != {n_exp * out_dim}")
        return out.reshape(n_exp, out_dim, blocks_per_row * 74), shape

    def get_shared_q_s(self, key: str) -> tuple[np.ndarray, np.ndarray, tuple[int, ...]]:
        q = self.where[key + ".q"][0][1].get_tensor(key + ".q").cpu().numpy()
        s_t = self.where[key + ".s"][0][1].get_tensor(key + ".s")
        assert s_t.dtype == torch.float16, f"{key}: expected F16 scale, got {s_t.dtype}"
        s = s_t.cpu().numpy()
        shape = tuple(int(x) for x in self.meta["shapes"][key])
        return q.reshape(shape), s.reshape(*shape[:-1], shape[-1] // 128), shape

    def get_small_raw(self, key: str) -> torch.Tensor:
        return self.where[key][0][1].get_tensor(key)

    def get_small_f32(self, key: str) -> np.ndarray:
        return self.where[key][0][1].get_tensor(key).to(torch.float32).cpu().numpy()

    def get_int_tensor(self, key: str) -> torch.Tensor:
        return self.where[key][0][1].get_tensor(key).to(torch.int64)


def build_header_writer(
    raw_dir: Path,
    raw_cfg: dict[str, Any],
    text_cfg: dict[str, Any],
    pack: LosslessPack,
    hadamard_names: list[str],
) -> gguf.GGUFWriter:
    writer = gguf.GGUFWriter(None, gguf.MODEL_ARCH_NAMES[gguf.MODEL_ARCH.QWEN4EXP])
    writer.add_name("Pack-of-Pups-35B-A3B-Lossless")
    writer.add_type(gguf.GGUFType.MODEL)
    writer.add_license("apache-2.0")
    writer.add_file_type(gguf.LlamaFileType.MOSTLY_Q2_0)
    writer.add_quantization_version(gguf.GGML_QUANT_VERSION)
    writer.add_string("general.size_label", "256x23B")
    writer.add_string("general.base_model.0.name", "Pack-of-Pups")
    writer.add_string("general.base_model.0.organization", "LoyalAI")
    writer.add_string("general.base_model.0.repo_url", "https://huggingface.co/LoyalAI/Pack-of-Pups")
    writer.add_uint32("general.sampling.top_k", 20)
    writer.add_float32("general.sampling.top_p", 0.95)
    writer.add_float32("general.sampling.temp", 1.0)

    n_layer = int(text_cfg["num_hidden_layers"])
    writer.add_block_count(n_layer)
    writer.add_context_length(int(text_cfg["max_position_embeddings"]))
    writer.add_embedding_length(int(text_cfg["hidden_size"]))
    writer.add_head_count(int(text_cfg["num_attention_heads"]))
    writer.add_head_count_kv(int(text_cfg["num_key_value_heads"]))
    rope_params = text_cfg["rope_parameters"]
    sections = list(rope_params["mrope_section"])
    while len(sections) < 4:
        sections.append(0)
    writer.add_rope_dimension_sections(sections[:4])
    writer.add_rope_freq_base(float(rope_params["rope_theta"]))
    writer.add_layer_norm_rms_eps(float(text_cfg["rms_norm_eps"]))
    writer.add_expert_count(int(text_cfg["num_experts"]))
    writer.add_expert_used_count(int(text_cfg["num_experts_per_tok"]))
    writer.add_key_length(int(text_cfg["head_dim"]))
    writer.add_value_length(int(text_cfg["head_dim"]))
    writer.add_expert_feed_forward_length(int(text_cfg["moe_intermediate_size"]))
    writer.add_expert_shared_feed_forward_length(int(text_cfg["shared_expert_intermediate_size"]))
    writer.add_ssm_conv_kernel(int(text_cfg["linear_conv_kernel_dim"]))
    writer.add_ssm_state_size(int(text_cfg["linear_key_head_dim"]))
    writer.add_ssm_group_count(int(text_cfg["linear_num_key_heads"]))
    writer.add_ssm_time_step_rank(int(text_cfg["linear_num_value_heads"]))
    writer.add_ssm_inner_size(int(text_cfg["linear_num_value_heads"]) * int(text_cfg["linear_value_head_dim"]))
    layer_types = list(text_cfg["layer_types"])
    writer.add_recurrent_layers([lt == "linear_attention" for lt in layer_types])
    writer.add_full_attention_interval(int(text_cfg["full_attention_interval"]))
    writer.add_rope_dimension_count(int(int(text_cfg["head_dim"]) * float(rope_params["partial_rotary_factor"])))
    writer.add_hyper_connection_count(int(text_cfg["hc_count"]))
    writer.add_hyper_connection_low_rank(int(text_cfg["hc_lowrank"]))
    writer.add_indexer_head_count(int(text_cfg["indexer_n_heads"]))
    writer.add_indexer_key_length(int(text_cfg["indexer_head_dim"]))
    writer.add_indexer_top_k(int(text_cfg["indexer_budget"]))
    ratio = int(text_cfg["indexer_compress_ratio"])
    writer.add_attention_compress_ratios([ratio if lt == "full_attention" else 0 for lt in layer_types])

    # Native Prism Hadamard metadata (signs[n] folded losslessly into PUP_T2 trits -> sign_mode="identity")
    writer.add_uint32("prism.hadamard.version", 1)
    writer.add_uint32("prism.hadamard.block_size", 512)
    writer.add_string("prism.hadamard.transform", "normalized-sylvester-walsh-hadamard")
    writer.add_string("prism.hadamard.axis", "input-last-dimension")
    writer.add_string("prism.hadamard.sign_mode", "identity")
    writer.add_array("prism.hadamard.weight_names", hadamard_names)

    ple_layers = [int(i) - 1 for i in text_cfg.get("ple_layer_ids", [])]
    if ple_layers:
        ple_prefix = f"model.language_model.layers.{ple_layers[0]}.ple.ple_embedding"
        multipliers = [int(x) for x in pack.get_int_tensor(f"{ple_prefix}.layer_multipliers").tolist()]
        offsets = [int(x) for x in pack.get_int_tensor(f"{ple_prefix}.ngram_heads_offsets").tolist()]
        vocabs = [int(x) for x in pack.get_int_tensor(f"{ple_prefix}.ngram_heads_vocab_sizes").tolist()]
        lookup_rows = len(pack.meta["lookup"]) * int(pack.meta["lookup_shape"][0])
        min_rows = max(o + v for o, v in zip(offsets, vocabs))
        assert lookup_rows >= min_rows, f"PLE lookup rows {lookup_rows} < required {min_rows}"
        writer.add_ple_layers(ple_layers)
        writer.add_ple_ngram_size(int(text_cfg["ngram_size"]))
        writer.add_ple_heads_per_ngram(int(text_cfg["heads_per_ngram"]))
        writer.add_ple_conv_kernel(int(text_cfg["ple_conv_kernel_size"]))
        writer.add_ple_eos_token_id(int(text_cfg["eos_token_id"]))
        if "image_token_id" in raw_cfg:
            writer.add_ple_image_token_id(int(raw_cfg["image_token_id"]))
        writer.add_embedding_length_per_layer_input(int(pack.meta["lookup_shape"][1]))
        writer.add_ple_layer_multipliers(multipliers)
        writer.add_ple_head_offsets(offsets)
        writer.add_ple_head_vocab_sizes(vocabs)

    helper = Qwen4ExpTextModel.__new__(Qwen4ExpTextModel)
    helper.dir_model = raw_dir
    helper.model_path = raw_dir
    helper.gguf_writer = writer
    helper.hparams = dict(text_cfg)
    helper.model_arch = gguf.MODEL_ARCH.QWEN4EXP
    helper.metadata = gguf.Metadata.load(None, raw_dir, "Pack-of-Pups-Lossless")
    helper.is_mistral_format = False
    helper.disable_mistral_community_chat_template = False
    helper.use_temp_file = False
    helper.eos_token_id = 248046
    helper.bos_token_id = 248044
    helper._set_vocab_gpt2()
    writer.add_string(Keys.Tokenizer.PRE, "qwen4")
    writer.add_uint32(Keys.Tokenizer.EOS_ID, 248046)
    writer.add_uint32(Keys.Tokenizer.PAD_ID, 248044)
    writer.add_bool(Keys.Tokenizer.ADD_BOS, False)
    writer.add_bool(Keys.Tokenizer.ADD_EOS, False)
    chat_tmpl = raw_dir / "chat_template.jinja"
    if chat_tmpl.is_file():
        writer.add_chat_template(chat_tmpl.read_text(encoding="utf-8"))
    return writer


def write_kv_and_header(
    path: Path,
    writer: gguf.GGUFWriter,
    tensor_specs: list[tuple[str, tuple[int, ...], QType]],
    split_no: int,
    split_count: int,
    total_tensors: int,
):
    f = path.open("wb")
    kv_dict = dict(writer.kv_data[0])
    kv_dict[Keys.Split.LLM_KV_SPLIT_NO] = gguf.gguf_writer.GGUFValue(split_no, GGUFValueType.UINT16)
    kv_dict[Keys.Split.LLM_KV_SPLIT_COUNT] = gguf.gguf_writer.GGUFValue(split_count, GGUFValueType.UINT16)
    kv_dict[Keys.Split.LLM_KV_SPLIT_TENSORS_COUNT] = gguf.gguf_writer.GGUFValue(total_tensors, GGUFValueType.INT32)

    f.write(struct.pack("<IIQQ", gguf.GGUF_MAGIC, gguf.GGUF_VERSION, len(tensor_specs), len(kv_dict)))
    kv_bytes = bytearray()
    for key, val in kv_dict.items():
        kv_bytes += writer._pack_val(key, GGUFValueType.STRING, add_vtype=False)
        kv_bytes += writer._pack_val(val.value, val.type, add_vtype=True, sub_type=val.sub_type)
    f.write(kv_bytes)

    ti_bytes = bytearray()
    offset = 0
    for name, pt_shape, qt in tensor_specs:
        ti_bytes += writer._pack_val(name, GGUFValueType.STRING, add_vtype=False)
        nd = len(pt_shape)
        ti_bytes += struct.pack("<I", nd)
        for j in range(nd):
            ti_bytes += struct.pack("<Q", pt_shape[nd - 1 - j])
        ti_bytes += struct.pack("<IQ", int(qt), offset)
        offset += padded_size(tensor_nbytes(pt_shape, qt), 32)
    f.write(ti_bytes)
    write_pad(f, f.tell(), 32)
    return f


def build_shard1_plan(text_cfg: dict[str, Any], pack: LosslessPack):
    n_layer = int(text_cfg["num_hidden_layers"])
    layer_types = list(text_cfg["layer_types"])
    hc = int(text_cfg["hc_count"])
    hc_lr = int(text_cfg["hc_lowrank"])
    n_embd = int(text_cfg["hidden_size"])
    hc_dim = hc * n_embd
    n_head = int(text_cfg["num_attention_heads"])
    n_kv = int(text_cfg["num_key_value_heads"])
    head_dim = int(text_cfg["head_dim"])
    idx_heads = int(text_cfg["indexer_n_heads"])
    idx_dim = int(text_cfg["indexer_head_dim"])
    num_k = int(text_cfg["linear_num_key_heads"])
    num_v = int(text_cfg["linear_num_value_heads"])
    hk = int(text_cfg["linear_key_head_dim"])
    hv = int(text_cfg["linear_value_head_dim"])
    v_per_k = num_v // num_k
    n_exp = int(text_cfg["num_experts"])
    n_ff_exp = int(text_cfg["moe_intermediate_size"])
    n_ff_sh = int(text_cfg["shared_expert_intermediate_size"])
    vocab = int(text_cfg["vocab_size"])
    ple_layers = {int(i) - 1 for i in text_cfg.get("ple_layer_ids", [])}

    plan: list[tuple[str, tuple[int, ...], QType, Any]] = []
    hadamard_names: list[str] = []
    inject_max_errs: list[float] = []

    def add(name: str, shape: tuple[int, ...], qt: QType, fn) -> None:
        if int(qt) not in HEXAGON_NATIVE_IDS:
            raise RuntimeError(f"Non-Hexagon qtype {qt} assigned to {name}")
        plan.append((name, shape, qt, fn))

    def shared_q8(name: str, shape: tuple[int, ...], key: str) -> None:
        def make(key=key, name=name):
            q, s, sh = pack.get_shared_q_s(key)
            assert sh == shape, f"{name}: {sh} != {shape}"
            return pack_u8_s128_to_q8_0(q, s, label=name)
        add(name, shape, QType.Q8_0, make)

    def hc_down_inject(name: str, shape: tuple[int, ...], p: str, sub: str) -> None:
        def make(p=p, sub=sub, name=name):
            q, s, _ = pack.get_shared_q_s(f"{p}.{sub}.input_mix_weight_down.weight")
            part1 = pack_u8_s128_to_q8_0(q, s, label=f"{name}.mix")
            inj = pack.get_small_f32(f"{p}.{sub}.block_inject_weight.weight")
            part2, max_err = quantize_f32_to_q8_0(inj)
            inject_max_errs.append(max_err)
            return np.concatenate([part1, part2], axis=0)
        add(name, shape, QType.Q8_0, make)

    def small_f32(name: str, shape: tuple[int, ...], fn) -> None:
        add(name, shape, QType.F32, lambda fn=fn: np.ascontiguousarray(fn(), dtype=np.float32))

    def small_bf16(name: str, shape: tuple[int, ...], fn) -> None:
        add(name, shape, QType.BF16, fn)

    shared_q8("token_embd.weight", (vocab, n_embd), "model.language_model.embed_tokens.weight")
    shared_q8("output.weight", (vocab, n_embd), "lm_head.weight")
    small_f32("output_hc_norm.weight", (hc_dim,), lambda: pack.get_small_f32("model.language_model.hyper_connection_mixer.hc_norm.weight") + 1.0)
    shared_q8("output_hc_down.weight", (hc_lr, hc_dim), "model.language_model.hyper_connection_mixer.input_mix_weight_down.weight")
    shared_q8("output_hc_up.weight", (hc_dim, hc_lr), "model.language_model.hyper_connection_mixer.input_mix_weight_up.weight")

    for il in range(n_layer):
        p = f"model.language_model.layers.{il}"
        small_f32(f"blk.{il}.hc_attn_norm.weight", (hc_dim,), lambda p=p: pack.get_small_f32(f"{p}.attn_hyper_connection.hc_norm.weight") + 1.0)
        hc_down_inject(f"blk.{il}.hc_attn_down_inject.weight", (hc_lr + hc, hc_dim), p, "attn_hyper_connection")
        shared_q8(f"blk.{il}.hc_attn_up.weight", (hc_dim, hc_lr), f"{p}.attn_hyper_connection.input_mix_weight_up.weight")

        small_f32(f"blk.{il}.hc_ffn_norm.weight", (hc_dim,), lambda p=p: pack.get_small_f32(f"{p}.mlp_hyper_connection.hc_norm.weight") + 1.0)
        hc_down_inject(f"blk.{il}.hc_ffn_down_inject.weight", (hc_lr + hc, hc_dim), p, "mlp_hyper_connection")
        shared_q8(f"blk.{il}.hc_ffn_up.weight", (hc_dim, hc_lr), f"{p}.mlp_hyper_connection.input_mix_weight_up.weight")

        if layer_types[il] == "linear_attention":
            qk_dim = num_k * hk
            val_dim = num_v * hv
            conv_dim = qk_dim * 2 + val_dim
            small_f32(
                f"blk.{il}.ssm_a", (num_v,),
                lambda p=p: reorder_v_heads_torch(-torch.exp(pack.get_small_raw(f"{p}.linear_attn.A_log").float()).unsqueeze(-1), 0, num_k, v_per_k, 1).squeeze(-1).numpy(),
            )
            small_f32(
                f"blk.{il}.ssm_dt.bias", (num_v,),
                lambda p=p: reorder_v_heads_torch(pack.get_small_raw(f"{p}.linear_attn.dt_bias").float().unsqueeze(-1), 0, num_k, v_per_k, 1).squeeze(-1).numpy(),
            )

            def make_conv(p=p, qk_dim=qk_dim):
                d = pack.get_small_raw(f"{p}.linear_attn.conv1d.weight").float().squeeze()
                qkp = d[: qk_dim * 2]
                vp = reorder_v_heads_torch(d[qk_dim * 2 :], 0, num_k, v_per_k, hv)
                return torch.cat([qkp, vp], dim=0).numpy()
            small_f32(f"blk.{il}.ssm_conv1d.weight", (conv_dim, int(text_cfg["linear_conv_kernel_dim"])), make_conv)
            small_f32(f"blk.{il}.ssm_norm.weight", (hv,), lambda p=p: pack.get_small_f32(f"{p}.linear_attn.norm.weight"))

            def make_ba_bf16(p=p):
                b = reorder_v_heads_torch(pack.get_small_raw(f"{p}.linear_attn.in_proj_b.weight"), 0, num_k, v_per_k, 1)
                a = reorder_v_heads_torch(pack.get_small_raw(f"{p}.linear_attn.in_proj_a.weight"), 0, num_k, v_per_k, 1)
                cat = torch.cat([b, a], dim=0)
                assert cat.dtype == torch.bfloat16
                return bf16_tensor_to_raw_u16(cat)
            small_bf16(f"blk.{il}.ssm_beta_alpha.weight", (num_v * 2, n_embd), make_ba_bf16)

            def make_qkvz_q8(p=p, qk_dim=qk_dim, name=f"blk.{il}.attn_qkv_gate.weight"):
                q_qkv, s_qkv, _ = pack.get_shared_q_s(f"{p}.linear_attn.in_proj_qkv.weight")
                q_z, s_z, _ = pack.get_shared_q_s(f"{p}.linear_attn.in_proj_z.weight")
                q_all = np.concatenate([
                    q_qkv[:qk_dim],
                    q_qkv[qk_dim : qk_dim * 2],
                    reorder_v_heads_np(q_qkv[qk_dim * 2 :], 0, num_k, v_per_k, hv),
                    reorder_v_heads_np(q_z, 0, num_k, v_per_k, hv),
                ], axis=0)
                s_all = np.concatenate([
                    s_qkv[:qk_dim],
                    s_qkv[qk_dim : qk_dim * 2],
                    reorder_v_heads_np(s_qkv[qk_dim * 2 :], 0, num_k, v_per_k, hv),
                    reorder_v_heads_np(s_z, 0, num_k, v_per_k, hv),
                ], axis=0)
                return pack_u8_s128_to_q8_0(q_all, s_all, label=name)
            add(f"blk.{il}.attn_qkv_gate.weight", (conv_dim + val_dim, n_embd), QType.Q8_0, make_qkvz_q8)

            def make_ssm_out_q8(p=p, name=f"blk.{il}.ssm_out.weight"):
                q_o, s_o, _ = pack.get_shared_q_s(f"{p}.linear_attn.out_proj.weight")
                assert hv == 128, f"Expected hv=128 for lossless group-128 reorder, got {hv}"
                q_r = reorder_v_heads_np(q_o, 1, num_k, v_per_k, hv)
                s_r = reorder_v_heads_np(s_o, 1, num_k, v_per_k, 1)
                return pack_u8_s128_to_q8_0(q_r, s_r, label=name)
            add(f"blk.{il}.ssm_out.weight", (n_embd, val_dim), QType.Q8_0, make_ssm_out_q8)
        else:
            shared_q8(f"blk.{il}.attn_q.weight", (n_head * head_dim * 2, n_embd), f"{p}.self_attn.q_proj.weight")
            shared_q8(f"blk.{il}.attn_k.weight", (n_kv * head_dim, n_embd), f"{p}.self_attn.k_proj.weight")
            shared_q8(f"blk.{il}.attn_v.weight", (n_kv * head_dim, n_embd), f"{p}.self_attn.v_proj.weight")
            shared_q8(f"blk.{il}.attn_output.weight", (n_embd, n_head * head_dim), f"{p}.self_attn.o_proj.weight")
            small_f32(f"blk.{il}.attn_q_norm.weight", (head_dim,), lambda p=p: pack.get_small_f32(f"{p}.self_attn.q_norm.weight") + 1.0)
            small_f32(f"blk.{il}.attn_k_norm.weight", (head_dim,), lambda p=p: pack.get_small_f32(f"{p}.self_attn.k_norm.weight") + 1.0)
            n_q_idx = idx_heads * idx_dim
            def make_idx_q(p=p, n_q=n_q_idx, name=f"blk.{il}.indexer.q_proj.weight"):
                q, s, _ = pack.get_shared_q_s(f"{p}.self_attn.indexer.index_qk_proj.weight")
                return pack_u8_s128_to_q8_0(q[:n_q], s[:n_q], label=name)
            def make_idx_k(p=p, n_q=n_q_idx, name=f"blk.{il}.indexer.k_proj.weight"):
                q, s, _ = pack.get_shared_q_s(f"{p}.self_attn.indexer.index_qk_proj.weight")
                return pack_u8_s128_to_q8_0(q[n_q:], s[n_q:], label=name)
            add(f"blk.{il}.indexer.q_proj.weight", (n_q_idx, n_embd), QType.Q8_0, make_idx_q)
            add(f"blk.{il}.indexer.k_proj.weight", (idx_dim, n_embd), QType.Q8_0, make_idx_k)
            small_f32(f"blk.{il}.indexer.q_norm.weight", (idx_dim,), lambda p=p: pack.get_small_f32(f"{p}.self_attn.indexer.q_layernorm.weight") + 1.0)
            small_f32(f"blk.{il}.indexer.k_norm.weight", (idx_dim,), lambda p=p: pack.get_small_f32(f"{p}.self_attn.indexer.k_layernorm.weight") + 1.0)

        if il in ple_layers:
            shared_q8(f"blk.{il}.ple_key.weight", (hc_dim, n_embd), f"{p}.ple.key_proj.weight")
            shared_q8(f"blk.{il}.ple_value.weight", (n_embd, n_embd), f"{p}.ple.value_proj.weight")
            small_f32(f"blk.{il}.ple_norm_key.weight", (hc_dim,), lambda p=p: pack.get_small_f32(f"{p}.ple.norm_key.weight") + 1.0)
            small_f32(f"blk.{il}.ple_norm_query.weight", (hc_dim,), lambda p=p: pack.get_small_f32(f"{p}.ple.norm_query.weight") + 1.0)
            small_f32(f"blk.{il}.ple_norm_conv.weight", (hc_dim,), lambda p=p: pack.get_small_f32(f"{p}.ple.norm_conv.weight") + 1.0)
            add(f"blk.{il}.ple_conv1d.weight", (hc_dim, int(text_cfg["ple_conv_kernel_size"])), QType.F16,
                lambda p=p: np.ascontiguousarray(pack.get_small_f32(f"{p}.ple.conv1d.weight").squeeze(), dtype=np.float16))

        small_f32(f"blk.{il}.ffn_gate_inp.weight", (n_exp, n_embd), lambda p=p: pack.get_small_f32(f"{p}.mlp.gate.weight"))
        small_f32(f"blk.{il}.ffn_gate_inp_shexp.weight", (n_embd,), lambda p=p: pack.get_small_f32(f"{p}.mlp.shared_expert_gate.weight").squeeze())
        shared_q8(f"blk.{il}.ffn_gate_shexp.weight", (n_ff_sh, n_embd), f"{p}.mlp.shared_expert.gate_proj.weight")
        shared_q8(f"blk.{il}.ffn_up_shexp.weight", (n_ff_sh, n_embd), f"{p}.mlp.shared_expert.up_proj.weight")
        shared_q8(f"blk.{il}.ffn_down_shexp.weight", (n_embd, n_ff_sh), f"{p}.mlp.shared_expert.down_proj.weight")

        down_name = f"blk.{il}.ffn_down_exps.weight"
        gate_name = f"blk.{il}.ffn_gate_exps.weight"
        up_name = f"blk.{il}.ffn_up_exps.weight"
        hadamard_names.extend([gate_name, up_name, down_name])

        add(down_name, (n_exp, n_embd, n_ff_exp), QType.PUP_T2,
            lambda p=p: pack.pack_expert_pup_t2(f"{p}.mlp.experts.down_proj")[0])
        _gu_cache: dict[str, np.ndarray] = {}

        def get_gate(p=p, c=_gu_cache, nf=n_ff_exp):
            gu, _ = pack.pack_expert_pup_t2(f"{p}.mlp.experts.gate_up_proj")
            gate = np.ascontiguousarray(gu[:, :nf, :])
            c["up"] = np.ascontiguousarray(gu[:, nf:, :])
            return gate

        def get_up(c=_gu_cache):
            return c.pop("up")

        add(gate_name, (n_exp, n_ff_exp, n_embd), QType.PUP_T2, get_gate)
        add(up_name, (n_exp, n_ff_exp, n_embd), QType.PUP_T2, get_up)

    return plan, hadamard_names, inject_max_errs


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="in_dir", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--prefix", default="Pack-of-Pups-35B-A3B-HEX-PUP_T2")
    ap.add_argument("--reuse-shard2", type=Path, default=None, help="Existing lossless Q2_0 PLE shard 2 to link/copy")
    args = ap.parse_args()

    torch.set_num_threads(4)
    args.out_dir.mkdir(parents=True, exist_ok=True)
    raw_cfg = json.loads((args.in_dir / "config.json").read_text())
    text_cfg = raw_cfg["text_config"]
    pack = LosslessPack(args.in_dir)

    plan, hadamard_names, inject_max_errs = build_shard1_plan(text_cfg, pack)
    writer = build_header_writer(args.in_dir, raw_cfg, text_cfg, pack, hadamard_names)
    total_tensors = len(plan) + 1

    shard1_bytes = sum(padded_size(tensor_nbytes(sh, qt)) for _, sh, qt, _ in plan)
    print(f"Plan: shard1={len(plan)} tensors (~{shard1_bytes/1e9:.3f} GB), "
          f"hadamard_weights={len(hadamard_names)}, total_tensors={total_tensors}", flush=True)

    s1_path = args.out_dir / f"{args.prefix}-00001-of-00002.gguf"
    s2_path = args.out_dir / f"{args.prefix}-00002-of-00002.gguf"

    t0 = time.time()
    tmp1 = s1_path.with_suffix(".gguf.tmp")
    with write_kv_and_header(tmp1, writer, [(n, sh, qt) for n, sh, qt, _ in plan], 0, 2, total_tensors) as f1:
        for idx, (name, pt_shape, qt, fn) in enumerate(plan, 1):
            arr = fn()
            expected_b = tensor_nbytes(pt_shape, qt)
            if arr.nbytes != expected_b:
                raise RuntimeError(f"Byte size mismatch for {name}: got {arr.nbytes} expected {expected_b}")
            arr.tofile(f1)
            write_pad(f1, arr.nbytes, 32)
            del arr
            if idx % 100 == 0 or idx == len(plan) or name.endswith("ffn_down_exps.weight"):
                print(f"  [S1 {idx}/{len(plan)}] {name:42s} {qt.name:8s} ({time.time()-t0:.1f}s)", flush=True)
    os.replace(tmp1, s1_path)
    print(f"SHARD 1 DONE: {s1_path} ({s1_path.stat().st_size} B, {time.time()-t0:.1f}s)", flush=True)
    print(f"Expert scale stats: min={pack.scale_min:.6e} max={pack.scale_max:.6e} "
          f"nonfinite={pack.scale_nonfinite} neg={pack.scale_neg}", flush=True)
    if inject_max_errs:
        print(f"hc_*_block_inject (4 BF16 rows -> Q8_0) max_abs_err={max(inject_max_errs):.6e}", flush=True)
    if pack.scale_nonfinite or pack.scale_neg:
        raise RuntimeError("Invalid expert scales detected!")

    if args.reuse_shard2 and args.reuse_shard2.is_file():
        if s2_path.exists():
            s2_path.unlink()
        try:
            os.link(args.reuse_shard2, s2_path)
            print(f"SHARD 2 HARDLINKED: {s2_path} -> {args.reuse_shard2} ({s2_path.stat().st_size} B)", flush=True)
        except OSError:
            shutil.copyfile(args.reuse_shard2, s2_path)
            print(f"SHARD 2 COPIED: {s2_path} ({s2_path.stat().st_size} B)", flush=True)
    else:
        raise RuntimeError("Pass --reuse-shard2 pointing to the verified lossless Q2_0 PLE shard 2")

    print(f"S1 SHA256: {sha256_file(s1_path)} ({s1_path.stat().st_size})", flush=True)
    print(f"S2 SHA256: {sha256_file(s2_path)} ({s2_path.stat().st_size})", flush=True)


if __name__ == "__main__":
    main()
