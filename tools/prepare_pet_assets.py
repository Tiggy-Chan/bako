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

@dataclass(frozen=True)
class CommunityPetSpec:
    pet_id: str
    adult_file: str
    chibi_file: Optional[str]

COMMUNITY_SPECS: List[CommunityPetSpec] = [
    CommunityPetSpec("gemini-chan", "gemini-adult-zipzippipe-pixiv-148186519-p04.jpg", "gemini-chibi-zipzippipe-BV1tE9XBbErS-11s.png"),
    CommunityPetSpec("deepseek-chan", "deepseek-adult-zipzippipe-pixiv-148186519-p00.jpg", "deepseek-chibi-zipzippipe-BV1tE9XBbErS-05s.png"),
    CommunityPetSpec("claude-chan", "claude-adult-zipzippipe-pixiv-148186519-p02.jpg", "claude-chibi-zipzippipe-BV1tE9XBbErS-17s.png"),
    CommunityPetSpec("gpt-chan", "gpt-adult-zipzippipe-pixiv-148186519-p03.jpg", "gpt-chibi-zipzippipe-BV1tE9XBbErS-23s.png"),
    CommunityPetSpec("kimi-chan", "kimi-adult-zipzippipe-pixiv-148186519-p05.jpg", "kimi-chibi-zipzippipe-BV1tE9XBbErS-41s.png"),
    CommunityPetSpec("glm-chan", "glm-adult-zipzippipe-pixiv-148186519-p06.jpg", "glm-chibi-zipzippipe-BV1tE9XBbErS-35s.png"),
    CommunityPetSpec("minimax-chan", "minimax-adult-zipzippipe-pixiv-148186519-p15.jpg", None),
    CommunityPetSpec("qwen-chan", "qwen-adult-zipzippipe-pixiv-148186519-p12.jpg", "qwen-chibi-zipzippipe-BV1tE9XBbErS-53s.png"),
    CommunityPetSpec("jev-chan", "jev-adult-zipzippipe.jpg", None),
]

def ensure_manifest(pet_dir: Path, pet_id: str, sprites: Dict[str, str], non_commercial: bool) -> int:
    manifest = pet_dir / "pet.json"
    if manifest.is_file():
        return manifest.stat().st_size
    return write_json({
        "id": pet_id, "name": pet_id, "nameEn": pet_id, "packSource": "community" if non_commercial else "official",
        "nonCommercialOnly": non_commercial, "portrait": "portrait.webp", "sprites": sprites,
    }, manifest)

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

    j_bytes = ensure_manifest(pet_dir, "bako-chan", {s: f"{s}.webp" for s in BAKO_SPRITE_ORDER}, False)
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

        j_bytes = ensure_manifest(pet_dir, spec.pet_id, {"idle": "idle.webp"}, True)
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
