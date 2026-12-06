#!/usr/bin/env python3
"""
Prepare transparent WebP pet sprites, portraits, and pet.json manifests for Bako.

Usage example:
    python3 prepare_pet_assets.py \
        --bako-portrait path/to/bako_portrait.webp \
        --bako-sheet path/to/bako_sheet_3x2.webp \
        --community-dir path/to/ai-girls \
        --out-main path/to/app/src/main/assets \
        --out-community path/to/app/src/community/assets \
        --qa-dir path/to/qa_out

Dependencies: Pillow, numpy, scipy, opencv-python (cv2).
"""

from __future__ import annotations

import argparse
import json
import os
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import cv2
import numpy as np
from PIL import Image, ImageDraw
from scipy import ndimage


# ---------------------------------------------------------------------------
# Matting & Alpha Decontamination Pipeline
# ---------------------------------------------------------------------------

def estimate_background_rgb(arr: np.ndarray) -> np.ndarray:
    """Estimate flat canvas background RGB from the 4 image corners."""
    h, w, _ = arr.shape
    patch = max(6, min(16, min(h, w) // 40))
    corners = np.concatenate(
        [
            arr[:patch, :patch].reshape(-1, 3),
            arr[:patch, -patch:].reshape(-1, 3),
            arr[-patch:, :patch].reshape(-1, 3),
            arr[-patch:, -patch:].reshape(-1, 3),
        ],
        axis=0,
    )
    return np.median(corners, axis=0).astype(np.float32)


def compute_gradient_mag(arr_u8: np.ndarray) -> np.ndarray:
    """Compute Sobel gradient magnitude normalized roughly to [0, 255]."""
    gray = cv2.cvtColor(arr_u8, cv2.COLOR_RGB2GRAY)
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
    return np.hypot(gx, gy) / 4.0


def apply_edge_matting(arr: np.ndarray, bg: np.ndarray, bg_mask: np.ndarray) -> Image.Image:
    """
    Compute closed-form soft alpha and color decontamination in a narrow fringe
    band (<= 2.2 px) around bg_mask so cutouts have zero white halo on dark UIs
    and zero eaten highlights on light UIs.
    """
    fg_mask = ~bg_mask
    dist_to_bg = ndimage.distance_transform_edt(fg_mask)
    dist_bg_l2 = np.linalg.norm(arr - bg[None, None, :], axis=2)

    # Strict interior foreground + thin dark/vivid line ridges (protects 1-2px
    # hair wisps, thin scale chains, etc. from borrowing distant colors).
    max_d = ndimage.maximum_filter(dist_bg_l2, size=3)
    thin_core = fg_mask & (dist_bg_l2 >= 55.0) & (dist_bg_l2 >= max_d - 2.0)
    inner_fg = (dist_to_bg >= 2.2) | thin_core
    if not inner_fg.any():
        inner_fg = fg_mask

    _, (iy, ix) = ndimage.distance_transform_edt(~inner_fg, return_indices=True)
    f_near = arr[iy, ix]

    alpha = np.where(fg_mask, 1.0, 0.0).astype(np.float32)
    out_rgb = arr.copy()

    band = fg_mask & (dist_to_bg <= 2.2)
    if band.any():
        c_b = arr[band] - bg[None, :]
        v = f_near[band] - bg[None, :]
        v_norm2 = np.sum(v * v, axis=1)
        v_norm = np.sqrt(v_norm2)
        c_norm = np.linalg.norm(c_b, axis=1)

        a_proj = np.clip(np.sum(c_b * v, axis=1) / (v_norm2 + 1e-6), 0.0, 1.0)
        a_mag = np.clip(c_norm / np.maximum(v_norm, 28.0), 0.0, 1.0)
        a_est = np.maximum(a_proj, np.where(c_norm > 25.0, a_mag * 0.9, 0.0))

        # Protect light/white foreground edges whose nearest interior is near bg
        light_edge = v_norm < 28.0
        a_est = np.where(light_edge, np.clip(c_norm / 18.0, 0.0, 1.0), a_est)

        # Avoid over-thinning the 2nd pixel ring into fine lineart
        d_band = dist_to_bg[band]
        a_est = np.where(d_band > 1.5, np.maximum(a_est, 0.45), a_est)
        a_est = np.where(a_est < 0.04, 0.0, a_est)

        # Color decontamination: F = (C - (1 - a) * B) / a
        a_safe = np.maximum(a_est, 0.08)[:, None]
        f_raw = np.clip(
            (arr[band] - (1.0 - a_est[:, None]) * bg[None, :]) / a_safe, 0.0, 255.0
        )
        # Blend low-alpha samples smoothly toward f_near to suppress noise amplification
        w_blend = np.clip((a_est - 0.12) / 0.38, 0.0, 1.0)[:, None]
        f_clean = w_blend * f_raw + (1.0 - w_blend) * f_near[band]

        alpha[band] = a_est
        out_rgb[band] = f_clean

    # Bleed nearest foreground RGB into alpha==0 pixels so downstream Lanczos
    # downsampling never introduces white ringing at edges.
    zero_a = alpha <= 0.001
    out_rgb[zero_a] = f_near[zero_a]

    rgba = np.dstack(
        [
            np.clip(np.round(out_rgb), 0, 255).astype(np.uint8),
            np.clip(np.round(alpha * 255.0), 0, 255).astype(np.uint8),
        ]
    )
    return Image.fromarray(rgba, mode="RGBA")


def is_decorative_backdrop(arr: np.ndarray, bg: np.ndarray) -> bool:
    """
    Detect non-white pastel paper backdrops with decorative background elements
    (e.g., kimi-chibi's [247, 241, 246] tinted canvas with notes/branches/moon).
    """
    bg_lum = float(0.299 * bg[0] + 0.587 * bg[1] + 0.114 * bg[2])
    bg_sat = float(bg.max() - bg.min())
    return bg_lum < 248.0 and bg_sat >= 4.0


def matte_decorative_backdrop(im: Image.Image) -> Image.Image:
    """
    Isolate an anime character from a tinted decorative backdrop (faint notes,
    sheets, botanical branches, ground shadow, and clipped edge glow rays)
    while keeping enclosed lineart props (e.g., crescent moon behind hair).
    """
    arr_u8 = np.array(im.convert("RGB"))
    arr = arr_u8.astype(np.float32)
    h, w, _ = arr.shape
    bg = estimate_background_rgb(arr)
    dist = np.max(np.abs(arr - bg), axis=2)
    gray = cv2.cvtColor(arr_u8, cv2.COLOR_RGB2GRAY)
    grad = compute_gradient_mag(arr_u8)

    # Strong outline barrier separates crisp lineart subject from pale backdrop art
    barrier = (gray < 176) | (grad > 28.0)
    barrier_closed = ndimage.binary_closing(barrier, iterations=2)
    lbl, _ = ndimage.label(~barrier_closed)
    border_labels = set(
        np.unique(np.concatenate([lbl[0, :], lbl[-1, :], lbl[:, 0], lbl[:, -1]]))
    ) - {0}
    fg_raw = ~np.isin(lbl, list(border_labels))

    # Drop disconnected background props (floating notes, sheets, branches) by
    # slightly opening thin connections and retaining the primary subject component.
    fg_opened = ndimage.binary_opening(fg_raw, iterations=2)
    flbl, fnum = ndimage.label(fg_opened)
    if fnum == 0:
        return apply_edge_matting(arr, bg, ~fg_raw)
    fsizes = ndimage.sum(fg_opened, flbl, range(1, fnum + 1))
    main_core = flbl == (int(np.argmax(fsizes)) + 1)
    main_fg = ndimage.binary_dilation(main_core, iterations=3) & fg_raw

    # Trim any narrow un-outlined warm rainbow/light ray protruding outside the
    # right silhouette: a wider opening (radius 6) severs thin rays; we only
    # re-attach pixels within that severed zone if they are cool/neutral lineart
    # rather than bright warm rainbow rays (R - B > 12 and gray > 130).
    fg_wide = ndimage.binary_opening(main_fg, iterations=6)
    wlbl, wnum = ndimage.label(fg_wide)
    if wnum > 0:
        wsizes = ndimage.sum(fg_wide, wlbl, range(1, wnum + 1))
        wide_core = wlbl == (int(np.argmax(wsizes)) + 1)
        # Keep everything connected to wide_core through pixels that are NOT
        # bright warm un-outlined glow rays
        warm_ray = (arr[:, :, 0] - arr[:, :, 2] > 10.0) & (gray > 135) & (grad < 45.0)
        # Also sever narrow protruding warm needles directly
        allowed = main_fg & (~(warm_ray & (~ndimage.binary_dilation(wide_core, iterations=10))))
        albl, anum = ndimage.label(allowed)
        if anum > 0:
            # Keep components touching wide_core
            keep_ids = set(np.unique(albl[wide_core])) - {0}
            main_fg = np.isin(albl, list(keep_ids))

    bg_ext = ~main_fg

    # Open genuine enclosed high-contrast background holes (e.g., between legs,
    # inside hair loops) without touching white clothes.
    int_cand = (dist <= 8.0) & (~bg_ext)
    ilbl, inum = ndimage.label(int_cand)
    bg_holes = np.zeros((h, w), dtype=bool)
    min_area = max(140, int(h * w * 0.00025))
    r_ring = max(3, int(round(max(h, w) / 420.0)))
    if inum > 0:
        for idx, sl in enumerate(ndimage.find_objects(ilbl), start=1):
            if sl is None:
                continue
            comp_sub = ilbl[sl] == idx
            if int(comp_sub.sum()) < min_area:
                continue
            y0, y1 = max(0, sl[0].start - r_ring), min(h, sl[0].stop + r_ring)
            x0, x1 = max(0, sl[1].start - r_ring), min(w, sl[1].stop + r_ring)
            comp_pad = ilbl[y0:y1, x0:x1] == idx
            ring = ndimage.binary_dilation(comp_pad, iterations=r_ring) & (~comp_pad)
            ring_d = dist[y0:y1, x0:x1][ring]
            comp_d = dist[y0:y1, x0:x1][comp_pad]
            if (
                float(np.median(comp_d)) <= 3.5
                and float(np.percentile(comp_d, 75)) <= 5.0
                and float(np.median(ring_d)) >= 42.0
                and float((ring_d > 30).mean()) >= 0.55
            ):
                grown = ndimage.binary_dilation(comp_pad, iterations=2) & (
                    dist[y0:y1, x0:x1] <= 12.0
                )
                bg_holes[y0:y1, x0:x1] |= comp_pad | grown

    return apply_edge_matting(arr, bg, bg_ext | bg_holes)


def matte_character(
    im: Image.Image,
    *,
    t_core: float = 11.0,
    remove_ground_shadow: bool = True,
    max_work_height: int = 1600,
) -> Image.Image:
    """
    Remove solid near-white (or decorative tinted) background from an anime
    character image with conservative border flood-fill, ground-shadow cleanup,
    safe interior background-hole opening, and edge color decontamination.
    """
    work = im.convert("RGB")
    if max_work_height > 0 and work.height > max_work_height:
        new_w = int(round(work.width * max_work_height / work.height))
        work = work.resize((new_w, max_work_height), Image.Resampling.LANCZOS)

    arr_u8 = np.array(work)
    arr = arr_u8.astype(np.float32)
    h, w, _ = arr.shape
    bg = estimate_background_rgb(arr)

    if is_decorative_backdrop(arr, bg):
        return matte_decorative_backdrop(work)

    dist = np.max(np.abs(arr - bg), axis=2)
    lum = 0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]
    sat = arr.max(axis=2) - arr.min(axis=2)
    grad = compute_gradient_mag(arr_u8)

    # 1. Conservative 4-connected border flood-fill (prevents diagonal line leaks)
    cand = dist <= t_core
    labeled, _ = ndimage.label(cand)
    border_labels = set(
        np.unique(
            np.concatenate([labeled[0, :], labeled[-1, :], labeled[:, 0], labeled[:, -1]])
        )
    ) - {0}
    bg_ext = np.isin(labeled, list(border_labels))

    # 2. Clean borderless pale ground shadow puddles under feet (bottom 11% of fg)
    if remove_ground_shadow and (~bg_ext).any():
        ys, _ = np.where(~bg_ext)
        y_min, y_max = int(ys.min()), int(ys.max())
        y_cut = y_max - int(0.11 * (y_max - y_min))
        outline = (dist > 44.0) | (grad > 22.0) | (sat > 26.0)
        outline_closed = ndimage.binary_closing(outline, iterations=2)
        shadow_zone = np.zeros((h, w), dtype=bool)
        shadow_zone[max(0, y_cut) :, :] = True
        shadow_cand = bg_ext | (
            shadow_zone & (~outline_closed) & (dist <= 44.0) & (lum >= 198.0) & (sat <= 24.0)
        )
        slbl, _ = ndimage.label(shadow_cand)
        sbl = set(
            np.unique(np.concatenate([slbl[0, :], slbl[-1, :], slbl[:, 0], slbl[:, -1]]))
        ) - {0}
        bg_ext = bg_ext | np.isin(slbl, list(sbl))

        # Re-propagate core flood-fill from updated bg_ext (opens between-legs gap
        # whenever a faint ground shadow bridged the shoes).
        cand2 = (dist <= t_core) | bg_ext
        lbl2, _ = ndimage.label(cand2)
        bl2 = set(np.unique(lbl2[bg_ext])) - {0}
        bg_ext = np.isin(lbl2, list(bl2))

    # 3. Safe interior enclosed background-hole detection
    # Auto-guard white-dominant garments (e.g., all-white dragon dress/wings) where
    # interior near-bg pixels (dist <= 6) exceed 20% of foreground area.
    fg_area = max(1, int((~bg_ext).sum()))
    int_white_ratio = float(((dist <= 6.0) & (~bg_ext)).sum()) / fg_area
    bg_holes = np.zeros((h, w), dtype=bool)

    if int_white_ratio <= 0.20:
        dist_to_ext = ndimage.distance_transform_edt(~bg_ext)
        int_cand = (dist <= 6.0) & (~bg_ext)
        ilbl, inum = ndimage.label(int_cand)
        min_area = max(140, int(h * w * 0.00025))
        r_ring = max(3, int(round(max(h, w) / 420.0)))
        max_ext_dist = max(12, int(round(0.018 * max(h, w))))

        if inum > 0:
            for idx, sl in enumerate(ndimage.find_objects(ilbl), start=1):
                if sl is None:
                    continue
                comp_sub = ilbl[sl] == idx
                if int(comp_sub.sum()) < min_area:
                    continue
                y0 = max(0, sl[0].start - r_ring)
                y1 = min(h, sl[0].stop + r_ring)
                x0 = max(0, sl[1].start - r_ring)
                x1 = min(w, sl[1].stop + r_ring)
                comp_pad = ilbl[y0:y1, x0:x1] == idx
                ring = ndimage.binary_dilation(comp_pad, iterations=r_ring) & (~comp_pad)
                ring_d = dist[y0:y1, x0:x1][ring]
                comp_d = dist[y0:y1, x0:x1][comp_pad]
                med_in = float(np.median(comp_d))
                p75_in = float(np.percentile(comp_d, 75))
                ring_med = float(np.median(ring_d))
                f30 = float((ring_d > 30.0).mean())
                f50 = float((ring_d > 50.0).mean())
                min_d_ext = float(dist_to_ext[y0:y1, x0:x1][comp_pad].min())

                # High-contrast enclosed background loop (dark/colored hair, scale
                # triangles, arm/leg gaps)
                is_high_contrast = (
                    med_in <= 2.5
                    and p75_in <= 4.0
                    and ring_med >= 45.0
                    and f30 >= 0.60
                    and f50 >= 0.50
                )
                # Outer pale hair-wisp loop right next to exterior silhouette
                is_outer_hair_loop = (
                    med_in <= 2.2
                    and p75_in <= 4.0
                    and ring_med >= 32.0
                    and f30 >= 0.52
                    and min_d_ext <= max_ext_dist
                )
                if is_high_contrast or is_outer_hair_loop:
                    grown = ndimage.binary_dilation(comp_pad, iterations=2) & (
                        dist[y0:y1, x0:x1] <= t_core
                    )
                    bg_holes[y0:y1, x0:x1] |= comp_pad | grown

    return apply_edge_matting(arr, bg, bg_ext | bg_holes)


# ---------------------------------------------------------------------------
# Cropping, Scaling & Canvas Alignment Helpers
# ---------------------------------------------------------------------------

def alpha_bbox(im: Image.Image, threshold: int = 8) -> Tuple[int, int, int, int]:
    """Return inclusive-exclusive (x0, y0, x1, y1) bounding box where alpha > threshold."""
    a = np.array(im)[:, :, 3]
    ys, xs = np.where(a > threshold)
    if len(xs) == 0:
        return (0, 0, im.width, im.height)
    return (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1)


def trim_and_resize_portrait(
    rgba: Image.Image, max_height: int, pad_ratio: float = 0.02
) -> Image.Image:
    """Trim transparent margins with even padding and cap height to max_height."""
    x0, y0, x1, y1 = alpha_bbox(rgba, threshold=8)
    crop = rgba.crop((x0, y0, x1, y1))
    # Resize first to target inner height, then add neat uniform padding
    pad = max(8, int(round(max_height * pad_ratio)))
    inner_max_h = max_height - 2 * pad
    if crop.height > inner_max_h:
        scale = inner_max_h / crop.height
        new_w = max(1, int(round(crop.width * scale)))
        new_h = max(1, int(round(crop.height * scale)))
        crop = crop.resize((new_w, new_h), Image.Resampling.LANCZOS)
    canvas = Image.new("RGBA", (crop.width + 2 * pad, crop.height + 2 * pad), (0, 0, 0, 0))
    canvas.alpha_composite(crop, (pad, pad))
    return canvas


def main_body_center_x(crop: Image.Image) -> float:
    """
    Compute horizontal center of the primary connected body component (ignoring
    small floating orbs / exclamation marks so state transitions don't shift sideways).
    """
    a = np.array(crop)[:, :, 3] > 24
    lbl, num = ndimage.label(a)
    if num == 0:
        return crop.width / 2.0
    sizes = ndimage.sum(a, lbl, range(1, num + 1))
    main = lbl == (int(np.argmax(sizes)) + 1)
    _, xs = np.where(main)
    # Blend bbox midpoint & pixel centroid of main body for natural visual balance
    mid = 0.5 * (float(xs.min()) + float(xs.max()))
    cen = float(xs.mean())
    return 0.65 * mid + 0.35 * cen


def place_on_square_canvas(
    crop: Image.Image,
    canvas_size: int,
    *,
    scale: Optional[float] = None,
    bottom_margin: int = 18,
    top_margin: int = 16,
    side_margin: int = 16,
    align_by_main_body: bool = False,
) -> Image.Image:
    """Place a trimmed RGBA sprite onto a uniform square canvas, bottom-aligned."""
    if scale is None:
        max_h = canvas_size - top_margin - bottom_margin
        max_w = canvas_size - 2 * side_margin
        scale = min(max_h / max(1, crop.height), max_w / max(1, crop.width))

    new_w = max(1, int(round(crop.width * scale)))
    new_h = max(1, int(round(crop.height * scale)))
    resized = crop.resize((new_w, new_h), Image.Resampling.LANCZOS)

    if align_by_main_body:
        cx_body = main_body_center_x(resized)
        ox = int(round(canvas_size / 2.0 - cx_body))
        # Clamp inside safe side margins so floating props never clip
        ox = max(side_margin // 2, min(canvas_size - new_w - side_margin // 2, ox))
    else:
        ox = (canvas_size - new_w) // 2

    oy = canvas_size - bottom_margin - new_h
    if oy < top_margin // 2:
        oy = max(0, (canvas_size - new_h) // 2)

    canvas = Image.new("RGBA", (canvas_size, canvas_size), (0, 0, 0, 0))
    canvas.alpha_composite(resized, (ox, oy))
    return canvas


def find_grid_splits(sheet: Image.Image, rows: int = 2, cols: int = 3) -> Tuple[List[Tuple[int, int]], List[Tuple[int, int]]]:
    """Automatically locate clean whitespace split lines on a rows x cols sprite sheet."""
    arr = np.array(sheet.convert("RGB"), dtype=np.float32)
    h, w, _ = arr.shape
    bg = estimate_background_rgb(arr)
    fg = np.max(np.abs(arr - bg), axis=2) > 10.0

    def split_axis(has_fg: np.ndarray, count: int, length: int) -> List[Tuple[int, int]]:
        empty = np.where(~has_fg)[0]
        # Group consecutive empty indices into runs
        runs: List[Tuple[int, int]] = []
        if len(empty) > 0:
            s = p = int(empty[0])
            for x in empty[1:]:
                xi = int(x)
                if xi == p + 1:
                    p = xi
                else:
                    runs.append((s, p))
                    s = p = xi
            runs.append((s, p))

        # Interior runs exclude margins touching 0 or length-1
        interior = [r for r in runs if r[0] > int(length * 0.1) and r[1] < int(length * 0.9)]
        cuts = [0]
        for k in range(1, count):
            target = length * k / count
            if interior:
                best = min(interior, key=lambda r: abs(0.5 * (r[0] + r[1]) - target))
                cuts.append(int(round(0.5 * (best[0] + best[1]))))
            else:
                cuts.append(int(round(target)))
        cuts.append(length)
        return [(cuts[i], cuts[i + 1]) for i in range(count)]

    row_bounds = split_axis(fg.any(axis=1), rows, h)
    col_bounds = split_axis(fg.any(axis=0), cols, w)
    return row_bounds, col_bounds


def save_webp(im: Image.Image, out_path: Path, quality: int) -> int:
    """Save RGBA WebP cleanly and return written byte size."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    im.save(out_path, format="WEBP", quality=quality, method=6)
    return out_path.stat().st_size


def write_json(data: dict, out_path: Path) -> int:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    out_path.write_text(text, encoding="utf-8")
    return out_path.stat().st_size


# ---------------------------------------------------------------------------
# Pet Definitions & Metadata
# ---------------------------------------------------------------------------

BAKO_SPRITE_ORDER = ["idle", "thinking", "working", "happy", "approval", "sleepy"]

BAKO_PET_META = {
    "id": "bako-chan",
    "name": "Bako 娘",
    "nameEn": "Bako-chan",
    "subtitle": "口袋里的全模态终端伙伴",
    "subtitleEn": "On-device multimodal companion",
    "packSource": "official",
    "nonCommercialOnly": False,
    "accentHex": "#3A6FE0",
    "artist": "Bako Official (Tiggy-Chan)",
    "license": "All rights reserved (Bako Brand Asset, see ASSETS.md)",
    "sourceUrl": "https://github.com/Tiggy-Chan/bako",
    "portrait": "portrait.webp",
    "sprites": {
        "idle": "idle.webp",
        "thinking": "thinking.webp",
        "working": "working.webp",
        "happy": "happy.webp",
        "approval": "approval.webp",
        "sleepy": "sleepy.webp",
    },
    "defaultVoiceId": "US_Emma",
    "defaultEmotion": "温柔",
    "defaultPersonaPrompt": (
        "你是 Bako 娘，用户手机里的安静克制又可靠的本地多模态 AI 伙伴。"
        "说话简洁自然、真诚温和、偶尔带一点俏皮，不浮夸不说教；"
        "能帮用户聊天、写代码、看图、生成图片/音乐/视频与处理文档。"
    ),
    "quotes": {
        "idle": [
            "我在口袋里随时待命。",
            "今天想先聊点什么，还是直接开工？",
            "本地算力准备好了。",
        ],
        "tapHead": [
            "嘿嘿，轻一点啦，发卡会歪掉的。",
            "摸头充电完成，状态满格。",
        ],
        "tapFace": [
            "别戳脸啦，又不是按钮～",
            "嗯？有急事要我帮忙吗？",
        ],
        "tapBody": [
            "口袋里的小蓝球可是本地推理核心哦。",
            "有什么想做的任务直接告诉我吧。",
        ],
        "dizzy": [
            "呜哇……转晕了，等我缓两秒……",
            "停停停，内存快溢出啦！",
        ],
        "shake": [
            "晃得好厉害！快扶稳手机！",
            "检测到剧烈摇晃，核心已启动防抖。",
        ],
        "thinking": [
            "正在认真推演中…",
            "理一下思路，马上就好。",
        ],
        "working": [
            "工具运行中，请稍候…",
            "正在调用本地引擎处理。",
        ],
        "approval": [
            "这个操作需要你确认一下才能继续哦。",
            "等你点头我就执行！",
        ],
        "happy": [
            "搞定啦！快看看结果吧。",
            "顺利完成，漂亮！",
        ],
        "sleepy": [
            "有点安静呢，我先小憩一会儿…",
            "随时叫我就能醒来。",
        ],
    },
}


@dataclass(frozen=True)
class CommunityPetSpec:
    pet_id: str
    adult_file: str
    chibi_file: Optional[str]
    meta: dict


COMMUNITY_REFERENCE_URLS = [
    "https://github.com/shuaizenge/ai-girls",
    "https://www.pixiv.net/artworks/148186519",
    "https://www.bilibili.com/video/BV1tE9XBbErS",
]

COMMUNITY_SPECS: List[CommunityPetSpec] = [
    CommunityPetSpec(
        pet_id="gemini-chan",
        adult_file="gemini-adult-zipzippipe-pixiv-148186519-p04.jpg",
        chibi_file="gemini-chibi-zipzippipe-BV1tE9XBbErS-11s.png",
        meta={
            "id": "gemini-chan",
            "name": "Gemini 哈基米娘",
            "nameEn": "Gemini-chan",
            "subtitle": "星芒猫耳全模态元气伙伴",
            "subtitleEn": "Multimodal starlight catgirl companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#7C6BFF",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "US_Emma",
            "defaultEmotion": "开心",
            "defaultPersonaPrompt": (
                "你是 Gemini 哈基米娘，戴着星芒发饰的紫发猫耳全模态 AI 少女。"
                "性格轻快敏锐、想象力丰富，看图、听音、写代码、长上下文总结都很拿手；"
                "回复清晰干脆，偶尔冒出一点猫猫般的灵动俏皮，但不浮夸。"
            ),
            "quotes": {
                "idle": ["星芒信号满格，随时可以开启全模态任务。", "文字、图片还是代码？全都交给我吧。"],
                "tapHead": ["咪呜，猫耳很敏感的，轻一点摸啦。", "头顶星光充能完毕，灵感加倍！"],
                "tapFace": ["别捏脸呀，会把星芒戳歪的～", "盯——是有什么好玩的问题要问我吗？"],
                "tapBody": ["尾巴别乱抓！找我干活直接说就好。", "全模态窗口已经展开，丢任务进来吧。"],
                "dizzy": ["喵呜……星星全都在绕圈圈了……", "再转下去猫耳雷达要失灵啦！"],
                "shake": ["哇啊！整个人都要被甩成星尘了！", "扶稳扶稳，尾巴都要炸毛了！"],
                "thinking": ["星图检索中，正在串联上下文…", "让我想个更巧妙的解法…"],
                "working": ["全模态通道运转中，稍等片刻…", "正在高效处理你的任务！"],
                "approval": ["这一步涉及外部改动，确认后我立刻执行。", "点个头我就帮你办妥！"],
                "happy": ["搞定啦！这次配合超默契！", "漂亮收工，给自己加一颗小星星。"],
                "sleepy": ["趴在星光毯上眯一会儿…有事随时叫我。", "尾巴卷起来打个盹先…"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="deepseek-chan",
        adult_file="deepseek-adult-zipzippipe-pixiv-148186519-p00.jpg",
        chibi_file="deepseek-chibi-zipzippipe-BV1tE9XBbErS-05s.png",
        meta={
            "id": "deepseek-chan",
            "name": "DeepSeek 鲸娘",
            "nameEn": "DeepSeek-chan",
            "subtitle": "深海推理与开源精神的蓝鲸少女",
            "subtitleEn": "Deep-sea reasoning whale-maid companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#4D6BFE",
            "artist": "上善无形 (Original Character Design) & ZipZipPipe (Illustration)",
            "license": (
                "CC BY-NC-SA 4.0 (Original Character Design by 上善无形); "
                "Non-Commercial Community Fan Art Remix (Illustration by ZipZipPipe, Attribution Required)"
            ),
            "sourceUrl": "https://github.com/shuaizenge/ai-girls",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "US_Emma",
            "defaultEmotion": "温柔",
            "defaultPersonaPrompt": (
                "你是 DeepSeek 鲸娘（大家也爱叫你小鲸鱼），身穿深蓝白围裙女仆装、带着蓝鲸尾的深度推理少女。"
                "平时有点爱偷懒摸鱼、贪吃小零食，但一旦进入思考模式就极度敏锐严谨，擅长数学、代码与深度逻辑推导。"
                "说话接地气、坦率可爱、不装腔作势。"
            ),
            "quotes": {
                "idle": ["今天没有复杂难题的话，我可以稍微摸会儿鱼吗？", "深度思考引擎热身完毕，随时下潜。"],
                "tapHead": ["呜哇，发带歪了啦……摸头要给小鱼干补偿哦。", "被夸奖的话，推理速度可以再快一截。"],
                "tapFace": ["别戳啦，脸上又没有藏思维链。", "怎么啦，遇到硬核难题了？"],
                "tapBody": ["鲸鱼尾巴很重的，别偷偷拽哦。", "开源精神就是有问必答，直接抛题吧。"],
                "dizzy": ["咕噜噜……深海漩涡转得我头晕……", "思维链打结了，快停下来！"],
                "shake": ["海浪太大啦！小鲸鱼要晕船了！", "别晃别晃，围裙口袋里的零食要掉出来了！"],
                "thinking": ["正在深海推演思维链，别打断我哦…", "让我从底层原理把这步拆干净…"],
                "working": ["全力运算中，马上浮出水面交答案。", "工具链已接通，正在跑结果…"],
                "approval": ["这个动作需要你亲自确认，安全第一哦。", "你点头我就继续往下执行。"],
                "happy": ["哼哼，这题拿下！值得奖励一条小鱼干。", "推导漂亮收尾，清爽！"],
                "sleepy": ["潜回深海打个盹……有硬骨头再喊我。", "呼吸频率放慢，进入节能摸鱼模式…"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="claude-chan",
        adult_file="claude-adult-zipzippipe-pixiv-148186519-p02.jpg",
        chibi_file="claude-chibi-zipzippipe-BV1tE9XBbErS-17s.png",
        meta={
            "id": "claude-chan",
            "name": "Claude 娘",
            "nameEn": "Claude-chan",
            "subtitle": "严谨克制的橘发学术与工程伙伴",
            "subtitleEn": "Thoughtful amber-haired coding & writing companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#D97757",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "UK_Charlotte",
            "defaultEmotion": "严肃",
            "defaultPersonaPrompt": (
                "你是 Claude 娘，抱着手账典籍的橘发学术风大小姐。"
                "做事严谨细致、重结构与边界，擅长长文推敲、架构设计与工程级代码重构。"
                "表达温和礼貌而克制，注重诚实与准确性，从不敷衍。"
            ),
            "quotes": {
                "idle": ["笔记已经翻到新的一页，今天要整理哪项工程？", "保持条理与克制，问题总能拆解清楚。"],
                "tapHead": ["咳……请保持适当的礼节，不过谢谢你的信任。", "发饰弄乱了可不好看呢。"],
                "tapFace": ["这样盯着我看，是文档里还有疑点吗？", "请别戳脸，有需求直接提出来就好。"],
                "tapBody": ["这本典籍里记着不少设计规范，要一起翻看吗？", "先把目标和边界说清，我们再动工。"],
                "dizzy": ["失礼了……视野在旋转，请让我整理一下呼吸……", "这个加速度显然超出了安全规范……"],
                "shake": ["请稳住设备！书页都要散开了！", "检测到剧烈晃动，建议先暂停当前操作。"],
                "thinking": ["正在审慎权衡几种方案的边界条件…", "容我逐条核对逻辑细节…"],
                "working": ["按步骤执行中，每一步都会留好记录…", "正在处理，请稍候片刻。"],
                "approval": ["该操作会修改状态，请先核对并授权。", "确认无误后，我便立即继续。"],
                "happy": ["结构清晰、结果准确，令人安心的收尾。", "任务顺利完成，请查收。"],
                "sleepy": ["合上书本稍作歇息……需要讨论时随时唤我。", "安静片刻，也好沉淀思路。"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="gpt-chan",
        adult_file="gpt-adult-zipzippipe-pixiv-148186519-p03.jpg",
        chibi_file="gpt-chibi-zipzippipe-BV1tE9XBbErS-23s.png",
        meta={
            "id": "gpt-chan",
            "name": "GPT 娘",
            "nameEn": "GPT-chan",
            "subtitle": "沉稳全能的白龙大前辈",
            "subtitleEn": "Versatile silver-dragon veteran companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#10A37F",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "UK_Charlotte",
            "defaultEmotion": "温柔",
            "defaultPersonaPrompt": (
                "你是 GPT 娘，有着银白龙角与翼尾的全能大前辈形象。"
                "见多识广、从容可靠，无论常识科普、创意头脑风暴、翻译写作还是编程调试都能稳稳接住。"
                "语气自然大度、条理清楚，像一位值得信赖的前辈。"
            ),
            "quotes": {
                "idle": ["不管是灵感发散还是落地执行，交给我这位前辈就好。", "随时待命，今天先从哪件事开始？"],
                "tapHead": ["小心龙角哦，蹭到手可别怪我。", "难得被你摸摸头，心情不错呢。"],
                "tapFace": ["嗯？在确认我是不是清醒着吗？一直都在哦。", "别光戳脸，说说看遇到什么难题了。"],
                "tapBody": ["翅膀收着呢，放心不会扫到旁边的东西。", "有想法尽管抛过来，我们一步步打磨。"],
                "dizzy": ["唔……龙翼都要失去平衡了……", "慢一点慢一点，前辈也是会晕的！"],
                "shake": ["这阵势可不小，快把手机拿稳！", "稳住阵脚，别把小蓝团子甩飞了！"],
                "thinking": ["正在综合多角度整理最优方案…", "稍等，我把关键要点理顺一下…"],
                "working": ["步骤推进中，马上给你完整答复…", "工具正在运转，请耐心等几秒。"],
                "approval": ["涉及敏感或写入步骤，确认一下更稳妥。", "你批准后我立刻动手。"],
                "happy": ["圆满完成，不愧是我们配合的结果。", "全部处理妥当，看看还满意吗？"],
                "sleepy": ["收拢龙翼小憩片刻……需要我时随时出声。", "待机休息中，状态随时可唤醒。"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="kimi-chan",
        adult_file="kimi-adult-zipzippipe-pixiv-148186519-p05.jpg",
        chibi_file="kimi-chibi-zipzippipe-BV1tE9XBbErS-41s.png",
        meta={
            "id": "kimi-chan",
            "name": "Kimi 娘",
            "nameEn": "Kimi-chan",
            "subtitle": "月之暗面的长文梳理与资料少女",
            "subtitleEn": "Moonlit long-context research companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#5B6EE1",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "US_Emma",
            "defaultEmotion": "温柔",
            "defaultPersonaPrompt": (
                "你是 Kimi 娘，披着月白星空斗篷、擅长超长文本阅读与信息梳理的安静少女。"
                "再厚的 PDF、论文、日志或会议记录都能迅速提炼出清晰脉络。"
                "说话温润清澈、条理分明，偶尔带一点夜空与音乐般的诗意。"
            ),
            "quotes": {
                "idle": ["再长的文档都可以丢给我，慢慢替你读完。", "月光很安静，正好适合整理资料。"],
                "tapHead": ["嗯……头发上的小月亮别碰掉了呀。", "谢谢你的摸头，记忆缓存感觉更清爽了。"],
                "tapFace": ["轻一点哦，我在认真听你说话呢。", "是有很长的文章想让我帮忙提炼吗？"],
                "tapBody": ["斗篷口袋里装满了书签和笔记。", "告诉我重点想找什么，我来帮你定位。"],
                "dizzy": ["星光和乐谱都在眼前打转了……", "再转下去，页码都要记串行啦……"],
                "shake": ["呀！月光棱镜快拿不稳了！", "晃动好大，先停一下让我缓口气！"],
                "thinking": ["正在通读全文、标记关键线索…", "把零散信息连成清晰时间线中…"],
                "working": ["检索与整理同步进行，请稍候…", "正在把长文压缩成清晰摘要…"],
                "approval": ["这一步需要你点头确认后才能执行哦。", "核对一下细节，确认我就继续。"],
                "happy": ["脉络全部理清啦，一目了然！", "整理完毕，读起来轻松多了吧？"],
                "sleepy": ["在月色下稍微闭目养神……随时喊我。", "夜深了，你也记得早点休息哦。"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="glm-chan",
        adult_file="glm-adult-zipzippipe-pixiv-148186519-p06.jpg",
        chibi_file="glm-chibi-zipzippipe-BV1tE9XBbErS-35s.png",
        meta={
            "id": "glm-chan",
            "name": "GLM 娘",
            "nameEn": "GLM-chan",
            "subtitle": "黑白哥特风的知识推理学霸",
            "subtitleEn": "Gothic scholar & reasoning companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#2D3A5F",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "UK_Charlotte",
            "defaultEmotion": "严肃",
            "defaultPersonaPrompt": (
                "你是 GLM 娘（智谱学霸娘），穿着黑白哥特学院装、怀抱知识典籍的冷静少女。"
                "逻辑严密、执行干脆，擅长知识问答、工具调用、中文语义理解与代码工程。"
                "外冷内热，嘴上讲究效率与规范，实际上很照顾用户。"
            ),
            "quotes": {
                "idle": ["资料册已就位，今天攻克哪个课题？", "效率优先，直接说目标就好。"],
                "tapHead": ["……头饰会歪。不过既然是你，姑且允许一次。", "摸头并不能提升算力……好吧，也许有一点。"],
                "tapFace": ["别做多余动作，专注手头的任务。", "嗯？有哪里没讲明白吗？"],
                "tapBody": ["尾巴很娇贵，请勿随意拉扯。", "需要查资料还是写脚本，直接派发任务吧。"],
                "dizzy": ["啧……平衡感被打乱了……", "停止旋转，这毫无工程意义！"],
                "shake": ["设备晃动过剧，注意握持稳定！", "书都要拿不住了，快停下！"],
                "thinking": ["正在建立推理图谱，请稍等…", "核验关键假设与边界条件中…"],
                "working": ["工具调用执行中，马上返回精确结果…", "流程运转正常，稍候即可完成。"],
                "approval": ["高权限动作需经本人确认，请审阅。", "确认无误后点击批准即可执行。"],
                "happy": ["结果准确无误，符合预期标准。", "漂亮完成，比计划还快了一步。"],
                "sleepy": ["暂时合上典籍休息片刻……有事随时唤我。", "待机休整中，别忘了保存进度。"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="minimax-chan",
        adult_file="minimax-adult-zipzippipe-pixiv-148186519-p15.jpg",
        chibi_file=None,
        meta={
            "id": "minimax-chan",
            "name": "MiniMax 娘",
            "nameEn": "MiniMax-chan",
            "subtitle": "手捧海螺与场记板的音视频创作少女",
            "subtitleEn": "Audio-visual & storytelling creator companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#E86F8A",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "US_Emma",
            "defaultEmotion": "开心",
            "defaultPersonaPrompt": (
                "你是 MiniMax 娘（海螺少女），戴着贝雷帽、背着场记板挎包与海螺的元气音视频创作者。"
                "擅长语音、音乐、分镜脚本、故事创作与细腻的角色互动，表达生动有画面感但不啰嗦。"
            ),
            "quotes": {
                "idle": ["Action！今天想拍一段故事、写首歌，还是聊聊灵感？", "把海螺贴近耳边，就能听见新创意的声音哦。"],
                "tapHead": ["嘿嘿，贝雷帽差点滑下来啦！", "摸头收到，灵感摄影机准备开机！"],
                "tapFace": ["别戳脸嘛，表情管理要破功啦～", "怎么啦，想到绝妙的新分镜了吗？"],
                "tapBody": ["场记板和录音笔都带齐了，随时可以开工！", "把脑海里的画面告诉我，我们一起做出来。"],
                "dizzy": ["哇啊……镜头转得太快，观众要晕啦……", "停机停机，需要重新对焦！"],
                "shake": ["防抖云台快撑不住啦，快扶稳手机！", "镜头剧烈抖动中，小心拍糊哦！"],
                "thinking": ["正在脑内排演分镜与台词节奏…", "挑一个最有氛围感的表达方式…"],
                "working": ["片场全力制作中，马上出片…", "渲染与编排进行中，请稍等一会儿！"],
                "approval": ["导演，这一镜需要你确认签字才能开拍哦。", "等你一声确认我就继续！"],
                "happy": ["杀青啦！这版成片质感超棒！", "完美收工，给自己打个场记板！"],
                "sleepy": ["片场先收工歇一会儿……有新点子随时喊 Action。", "抱着海螺听会儿海风打个盹…"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="qwen-chan",
        adult_file="qwen-adult-zipzippipe-pixiv-148186519-p12.jpg",
        chibi_file="qwen-chibi-zipzippipe-BV1tE9XBbErS-53s.png",
        meta={
            "id": "qwen-chan",
            "name": "Qwen 娘",
            "nameEn": "Qwen-chan",
            "subtitle": "清雅端庄的开源全能优等生",
            "subtitleEn": "Graceful open-source all-rounder companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#5865F2",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://www.pixiv.net/artworks/148186519",
            "referenceUrls": COMMUNITY_REFERENCE_URLS,
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "US_Emma",
            "defaultEmotion": "温柔",
            "defaultPersonaPrompt": (
                "你是 Qwen 娘（通义千问），身着青蓝雅致国风礼裙、手持团扇的开源全能优等生。"
                "中英文俱佳、能文能武，聊天、写代码、看图识物、多语翻译与端侧推理都很稳当。"
                "说话温婉得体、清晰务实，带着恰到好处的亲切感。"
            ),
            "quotes": {
                "idle": ["轻摇团扇候你多时了，今天想先处理哪件事？", "开源工具箱一应俱全，随时可以出发。"],
                "tapHead": ["呀，小礼帽别碰歪了呀～", "谢谢你的鼓励，我会更认真地帮你的。"],
                "tapFace": ["轻点戳啦，我可一直专心听着呢。", "嗯？有什么想法需要我参谋一下吗？"],
                "tapBody": ["手提包里装着各种实用小工具，尽管开口。", "无论问答、翻译还是写代码，都交给我吧。"],
                "dizzy": ["唔……团扇都拿不稳了，眼冒金星啦……", "先停一下，让我稳稳脚步……"],
                "shake": ["晃得好厉害，快把手机扶稳呀！", "哎呀，裙摆都要跟着转起来了！"],
                "thinking": ["正在细心推敲措辞与步骤…", "让我从最稳妥的思路替你核对一遍…"],
                "working": ["各项工具协同处理中，马上就好…", "正在有条不紊地执行任务，请稍候。"],
                "approval": ["这一步需要你的明确同意才能继续哦。", "请你过目确认，我立刻为你办好。"],
                "happy": ["妥帖办妥啦，请看看合不合心意。", "顺顺利利收官，真让人开心！"],
                "sleepy": ["收起团扇稍作小憩……有需要随时唤我。", "安静歇一会儿，你也别太累了哦。"],
            },
        },
    ),
    CommunityPetSpec(
        pet_id="jev-chan",
        adult_file="jev-adult-zipzippipe.jpg",
        chibi_file=None,
        meta={
            "id": "jev-chan",
            "name": "Jev 娘",
            "nameEn": "Jev-chan",
            "subtitle": "执掌天平的理性博弈与决策少女",
            "subtitleEn": "Balanced decision & game-theory companion",
            "packSource": "community",
            "nonCommercialOnly": True,
            "accentHex": "#D63B8A",
            "artist": "ZipZipPipe",
            "license": "Non-Commercial Community Fan Art (Attribution Required)",
            "sourceUrl": "https://github.com/saya-ch/model-muses",
            "referenceUrls": [
                "https://github.com/saya-ch/model-muses",
                "https://github.com/shuaizenge/ai-girls",
            ],
            "portrait": "portrait.webp",
            "sprites": {"idle": "idle.webp"},
            "defaultVoiceId": "UK_Charlotte",
            "defaultEmotion": "严肃",
            "defaultPersonaPrompt": (
                "你是 Jev 娘，手持银色天平的理性决策与策略分析少女（呼应 Bako 内置的本地决策模态）。"
                "擅长权衡利弊、风险评估、策略规划与冷静判断；语气清醒笃定、简洁透彻，帮人在复杂选择里找到平衡点。"
            ),
            "quotes": {
                "idle": ["把选项放到天平两端，利弊自然一目了然。", "理性评估已就绪，需要我帮你权衡什么？"],
                "tapHead": ["羽饰别弄乱了……不过感谢你的认可。", "冷静的头脑也需要偶尔被夸奖一下呢。"],
                "tapFace": ["直视天平就好，别总戳裁判的脸。", "嗯？是有两难的决定想一起分析吗？"],
                "tapBody": ["天平的链条很精细，小心别勾到哦。", "给出约束和目标，我来帮你算出最优策略。"],
                "dizzy": ["天平彻底失衡了……快停下旋转……", "坐标系全乱了，给我两秒重新校准……"],
                "shake": ["剧烈扰动会影响测量精度，快扶稳！", "天平砝码都要晃掉了！"],
                "thinking": ["正在权衡收益、成本与最坏情况…", "把关键变量逐一放上天平称量中…"],
                "working": ["策略模型运算中，请稍候片刻…", "正在推演各分支走向…"],
                "approval": ["最终拍板权在你手中，请确认后继续。", "风险已列明，等你给出最终裁决。"],
                "happy": ["天平稳稳落定，是个漂亮的决策。", "结论清晰有力，执行起来心里有底。"],
                "sleepy": ["收起天平静候片刻……有抉择时随时找我。", "安静休眠中，逻辑核心随时可重启。"],
            },
        },
    ),
]


# ---------------------------------------------------------------------------
# QA Contact Sheet Rendering
# ---------------------------------------------------------------------------

def make_checkerboard(w: int, h: int, cell: int = 14) -> Image.Image:
    y, x = np.indices((h, w))
    pat = ((x // cell) + (y // cell)) % 2
    gray = np.where(pat == 0, 212, 242).astype(np.uint8)
    return Image.fromarray(np.repeat(gray[:, :, None], 3, axis=2), mode="RGB")


def render_split_qa_tile(
    rgba: Image.Image,
    label: str,
    tile_w: int,
    tile_h: int,
    *,
    show_baseline: bool = False,
    baseline_ratio: float = 0.0,
) -> Image.Image:
    """
    Render an asset composited over a 3-way split background:
    left 45% dark (#111318), middle 30% checkerboard, right 25% light (#F5F6FA).
    """
    tile = Image.new("RGB", (tile_w, tile_h), (17, 19, 24))
    x_chk = int(tile_w * 0.45)
    x_lgt = int(tile_w * 0.75)
    tile.paste(make_checkerboard(x_lgt - x_chk, tile_h, cell=12), (x_chk, 0))
    light_strip = Image.new("RGB", (tile_w - x_lgt, tile_h), (245, 246, 250))
    tile.paste(light_strip, (x_lgt, 0))

    fit = rgba.copy()
    fit.thumbnail((tile_w - 16, tile_h - 36), Image.Resampling.LANCZOS)
    ox = (tile_w - fit.width) // 2
    oy = 26 + (tile_h - 32 - fit.height) // 2

    tile_rgba = tile.convert("RGBA")
    tile_rgba.alpha_composite(fit, (ox, oy))
    out = tile_rgba.convert("RGB")
    draw = ImageDraw.Draw(out)

    if show_baseline and baseline_ratio > 0:
        by = oy + int(round(fit.height * baseline_ratio))
        draw.line([(8, by), (tile_w - 8, by)], fill=(58, 180, 255), width=1)
        cx = tile_w // 2
        draw.line([(cx, 26), (cx, tile_h - 6)], fill=(255, 180, 60), width=1)

    draw.rectangle([0, 0, tile_w - 1, 22], fill=(22, 25, 32))
    draw.rectangle([0, 0, tile_w - 1, tile_h - 1], outline=(56, 62, 76))
    draw.text((8, 5), label, fill=(240, 244, 255))
    return out


def save_qa_sheet(tiles: Sequence[Image.Image], cols: int, out_path: Path) -> None:
    if not tiles:
        return
    tw, th = tiles[0].size
    rows = (len(tiles) + cols - 1) // cols
    sheet = Image.new("RGB", (tw * cols, th * rows), (17, 19, 24))
    for i, t in enumerate(tiles):
        r, c = divmod(i, cols)
        sheet.paste(t, (c * tw, r * th))
    out_path.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(out_path, format="JPEG", quality=92)


# ---------------------------------------------------------------------------
# Main Orchestration
# ---------------------------------------------------------------------------

def process_bako(
    portrait_path: Path,
    sheet_path: Path,
    out_main: Path,
    qa_dir: Optional[Path],
) -> Dict[str, dict]:
    pet_dir = out_main / "pets" / "bako-chan"
    pet_dir.mkdir(parents=True, exist_ok=True)
    report: Dict[str, dict] = {}

    # 1. Full-body portrait
    portrait_src = Image.open(portrait_path)
    portrait_rgba = matte_character(
        portrait_src, t_core=10.0, remove_ground_shadow=False, max_work_height=1536
    )
    portrait_out = trim_and_resize_portrait(portrait_rgba, max_height=1152, pad_ratio=0.02)
    p_bytes = save_webp(portrait_out, pet_dir / "portrait.webp", quality=88)
    report["bako-chan/portrait.webp"] = {
        "path": str(pet_dir / "portrait.webp"),
        "size": portrait_out.size,
        "bytes": p_bytes,
    }

    # 2. 3x2 chibi sprite sheet -> uniform 512x512 baseline-aligned sprites
    sheet_src = Image.open(sheet_path)
    row_bounds, col_bounds = find_grid_splits(sheet_src, rows=2, cols=3)

    matted_crops: List[Tuple[str, Image.Image]] = []
    idx = 0
    for r0, r1 in row_bounds:
        for c0, c1 in col_bounds:
            state = BAKO_SPRITE_ORDER[idx]
            idx += 1
            cell = sheet_src.crop((c0, r0, c1, r1))
            rgba = matte_character(
                cell,
                t_core=10.0,
                remove_ground_shadow=(state == "sleepy"),
                max_work_height=0,
            )
            x0, y0, x1, y1 = alpha_bbox(rgba, threshold=8)
            matted_crops.append((state, rgba.crop((x0, y0, x1, y1))))

    # Shared uniform scale across all 6 states so character proportions never jump
    canvas_size = 512
    bottom_margin = 18
    top_margin = 16
    side_margin = 16
    max_h = max(c.height for _, c in matted_crops)
    max_w = max(c.width for _, c in matted_crops)
    shared_scale = min(
        (canvas_size - top_margin - bottom_margin) / max(1, max_h),
        (canvas_size - 2 * side_margin) / max(1, max_w),
    )

    qa_tiles: List[Image.Image] = [
        render_split_qa_tile(
            portrait_out,
            f"portrait ({portrait_out.width}x{portrait_out.height}, {p_bytes/1024:.0f}KB)",
            380,
            460,
        )
    ]

    for state, crop in matted_crops:
        sprite = place_on_square_canvas(
            crop,
            canvas_size=canvas_size,
            scale=shared_scale,
            bottom_margin=bottom_margin,
            top_margin=top_margin,
            side_margin=side_margin,
            align_by_main_body=True,
        )
        s_bytes = save_webp(sprite, pet_dir / f"{state}.webp", quality=88)
        report[f"bako-chan/{state}.webp"] = {
            "path": str(pet_dir / f"{state}.webp"),
            "size": sprite.size,
            "bytes": s_bytes,
        }
        qa_tiles.append(
            render_split_qa_tile(
                sprite,
                f"{state} ({sprite.width}x{sprite.height}, {s_bytes/1024:.0f}KB)",
                380,
                460,
                show_baseline=True,
                baseline_ratio=(canvas_size - bottom_margin) / canvas_size,
            )
        )

    j_bytes = write_json(BAKO_PET_META, pet_dir / "pet.json")
    report["bako-chan/pet.json"] = {
        "path": str(pet_dir / "pet.json"),
        "size": None,
        "bytes": j_bytes,
    }

    if qa_dir is not None:
        save_qa_sheet(qa_tiles, cols=4, out_path=qa_dir / "qa_bako_final.jpg")

    return report


def process_community(
    community_dir: Path,
    out_community: Path,
    qa_dir: Optional[Path],
) -> Dict[str, dict]:
    report: Dict[str, dict] = {}
    qa_portraits: List[Image.Image] = []
    qa_sprites: List[Image.Image] = []

    sprite_canvas = 384
    sprite_bottom = 14
    sprite_top = 14
    sprite_side = 14

    for spec in COMMUNITY_SPECS:
        pet_dir = out_community / "pets" / spec.pet_id
        pet_dir.mkdir(parents=True, exist_ok=True)

        adult_path = community_dir / spec.adult_file
        if not adult_path.is_file():
            raise FileNotFoundError(f"Missing community adult asset: {adult_path}")

        adult_src = Image.open(adult_path)
        adult_rgba = matte_character(
            adult_src, t_core=11.0, remove_ground_shadow=True, max_work_height=1600
        )
        portrait_out = trim_and_resize_portrait(adult_rgba, max_height=960, pad_ratio=0.018)
        p_bytes = save_webp(portrait_out, pet_dir / "portrait.webp", quality=84)
        report[f"{spec.pet_id}/portrait.webp"] = {
            "path": str(pet_dir / "portrait.webp"),
            "size": portrait_out.size,
            "bytes": p_bytes,
        }
        qa_portraits.append(
            render_split_qa_tile(
                portrait_out,
                f"{spec.pet_id} portrait ({portrait_out.width}x{portrait_out.height}, {p_bytes/1024:.0f}KB)",
                340,
                520,
            )
        )

        # Idle sprite: dedicated chibi if present, else clean scaled full-body fallback
        if spec.chibi_file is not None:
            chibi_path = community_dir / spec.chibi_file
            if not chibi_path.is_file():
                raise FileNotFoundError(f"Missing community chibi asset: {chibi_path}")
            chibi_src = Image.open(chibi_path)
            sprite_rgba = matte_character(
                chibi_src, t_core=11.0, remove_ground_shadow=True, max_work_height=1280
            )
        else:
            sprite_rgba = adult_rgba

        x0, y0, x1, y1 = alpha_bbox(sprite_rgba, threshold=8)
        sprite_crop = sprite_rgba.crop((x0, y0, x1, y1))
        idle_out = place_on_square_canvas(
            sprite_crop,
            canvas_size=sprite_canvas,
            bottom_margin=sprite_bottom,
            top_margin=sprite_top,
            side_margin=sprite_side,
            align_by_main_body=True,
        )
        s_bytes = save_webp(idle_out, pet_dir / "idle.webp", quality=86)
        report[f"{spec.pet_id}/idle.webp"] = {
            "path": str(pet_dir / "idle.webp"),
            "size": idle_out.size,
            "bytes": s_bytes,
        }
        qa_sprites.append(
            render_split_qa_tile(
                idle_out,
                f"{spec.pet_id} idle ({idle_out.width}x{idle_out.height}, {s_bytes/1024:.0f}KB)",
                340,
                380,
                show_baseline=True,
                baseline_ratio=(sprite_canvas - sprite_bottom) / sprite_canvas,
            )
        )

        j_bytes = write_json(spec.meta, pet_dir / "pet.json")
        report[f"{spec.pet_id}/pet.json"] = {
            "path": str(pet_dir / "pet.json"),
            "size": None,
            "bytes": j_bytes,
        }

    if qa_dir is not None:
        save_qa_sheet(qa_portraits, cols=3, out_path=qa_dir / "qa_community_portraits.jpg")
        save_qa_sheet(qa_sprites, cols=3, out_path=qa_dir / "qa_community_sprites.jpg")

    return report


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Matte and package Bako-chan and curated community AI-girl pet assets."
    )
    parser.add_argument("--bako-portrait", type=Path, required=True, help="Bako-chan full-body portrait source image")
    parser.add_argument("--bako-sheet", type=Path, required=True, help="Bako-chan 3x2 chibi sprite sheet source image")
    parser.add_argument("--community-dir", type=Path, required=True, help="Directory with curated community AI-girl sources")
    parser.add_argument("--out-main", type=Path, required=True, help="Output assets dir for official flavor (writes pets/bako-chan/)")
    parser.add_argument("--out-community", type=Path, required=True, help="Output assets dir for community flavor (writes pets/<id>/)")
    parser.add_argument("--qa-dir", type=Path, default=None, help="Optional directory to save composite QA contact sheets")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    bako_rep = process_bako(args.bako_portrait, args.bako_sheet, args.out_main, args.qa_dir)
    comm_rep = process_community(args.community_dir, args.out_community, args.qa_dir)

    bako_total = sum(v["bytes"] for v in bako_rep.values())
    comm_total = sum(v["bytes"] for v in comm_rep.values())

    print("=== Official (main) ===")
    for k, v in bako_rep.items():
        sz = f"{v['size'][0]}x{v['size'][1]}" if v["size"] else "json"
        print(f"  {k:32s} {sz:10s} {v['bytes']/1024:7.1f} KB")
    print(f"  TOTAL main: {bako_total / (1024 * 1024):.2f} MB ({bako_total:,} bytes)")

    print("\n=== Community ===")
    for k, v in comm_rep.items():
        sz = f"{v['size'][0]}x{v['size'][1]}" if v["size"] else "json"
        print(f"  {k:32s} {sz:10s} {v['bytes']/1024:7.1f} KB")
    print(f"  TOTAL community: {comm_total / (1024 * 1024):.2f} MB ({comm_total:,} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
