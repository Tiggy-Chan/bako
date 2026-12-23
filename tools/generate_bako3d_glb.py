#!/usr/bin/env python3
"""
Generate Bako-chan's built-in cel-shaded 3D avatar (glTF 2.0 binary `.glb`) for Bako's
on-device OpenGL ES 3.0 Companion Stage.

Visual palette strictly follows Bako-chan's official design sheet:
- Frost-white minimalist coat: #F5F7FC
- Pale slate-blue pleated dress: #E2EAF8
- Silver-white to pale ice-blue bob hair: #DDE8FA / #C9DBFA
- Sapphire-blue eyes & luminous floating core orb: #366ADE / #4880F5
- Translucent frosted-glass cube hairpins & chest pocket box: #DCE8FF (alpha blend)

Outputs: app/src/main/assets/pets/bako-chan/bako_chan_3d.glb
"""
from __future__ import annotations

import json
import math
import os
import struct
from pathlib import Path
from typing import Dict, List, Tuple


def v_add(a, b):
    return (a[0] + b[0], a[1] + b[1], a[2] + b[2])


def v_sub(a, b):
    return (a[0] - b[0], a[1] - b[1], a[2] - b[2])


def v_cross(a, b):
    return (
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    )


def v_norm(a):
    l = math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])
    if l < 1e-8:
        return (0.0, 1.0, 0.0)
    return (a[0] / l, a[1] / l, a[2] / l)


class MeshPart:
    def __init__(self, name: str, material: str):
        self.name = name
        self.material = material
        self.positions: List[Tuple[float, float, float]] = []
        self.normals: List[Tuple[float, float, float]] = []
        self.indices: List[int] = []

    def add_ellipsoid(
        self,
        center: Tuple[float, float, float],
        radii: Tuple[float, float, float],
        stacks: int = 16,
        slices: int = 24,
        rot_x: float = 0.0,
        rot_z: float = 0.0,
        y_taper: float = 0.0,
    ):
        cx, cy, cz = center
        rx, ry, rz = radii
        base = len(self.positions)
        cos_x, sin_x = math.cos(rot_x), math.sin(rot_x)
        cos_z, sin_z = math.cos(rot_z), math.sin(rot_z)

        for i in range(stacks + 1):
            phi = math.pi * i / stacks
            sp = math.sin(phi)
            cp = math.cos(phi)
            taper = 1.0 + y_taper * cp
            for j in range(slices + 1):
                theta = 2.0 * math.pi * j / slices
                st = math.sin(theta)
                ct = math.cos(theta)
                lx = rx * sp * ct * taper
                ly = ry * cp
                lz = rz * sp * st * taper
                # rotate Z then X
                x1 = lx * cos_z - ly * sin_z
                y1 = lx * sin_z + ly * cos_z
                z1 = lz
                y2 = y1 * cos_x - z1 * sin_x
                z2 = y1 * sin_x + z1 * cos_x
                x2 = x1
                nx = sp * ct / max(rx, 1e-4)
                ny = cp / max(ry, 1e-4)
                nz = sp * st / max(rz, 1e-4)
                nx1 = nx * cos_z - ny * sin_z
                ny1 = nx * sin_z + ny * cos_z
                ny2 = ny1 * cos_x - nz * sin_x
                nz2 = ny1 * sin_x + nz * cos_x
                self.positions.append((cx + x2, cy + y2, cz + z2))
                self.normals.append(v_norm((nx1, ny2, nz2)))

        stride = slices + 1
        for i in range(stacks):
            for j in range(slices):
                a = base + i * stride + j
                b = a + stride
                c = b + 1
                d = a + 1
                self.indices.extend([a, b, d, b, c, d])

    def add_lathe(
        self,
        profile: List[Tuple[float, float]],
        slices: int = 28,
        center: Tuple[float, float, float] = (0.0, 0.0, 0.0),
        z_scale: float = 1.0,
        pleats: int = 0,
        pleat_amp: float = 0.0,
    ):
        cx, cy, cz = center
        base = len(self.positions)
        rings = len(profile)
        for i, (r_base, y) in enumerate(profile):
            # tangent along profile
            r_prev, y_prev = profile[max(0, i - 1)]
            r_next, y_next = profile[min(rings - 1, i + 1)]
            dr = r_next - r_prev
            dy = y_next - y_prev
            for j in range(slices + 1):
                theta = 2.0 * math.pi * j / slices
                flute = 1.0 + pleat_amp * math.cos(pleats * theta) if pleats > 0 else 1.0
                r = r_base * flute
                ct, st = math.cos(theta), math.sin(theta)
                px = cx + r * ct
                py = cy + y
                pz = cz + r * st * z_scale
                # Outward normal perpendicular to tangent (dr, dy)
                nr = dy
                ny = -dr
                n = v_norm((nr * ct, ny, nr * st / max(z_scale, 0.2)))
                self.positions.append((px, py, pz))
                self.normals.append(n)
        stride = slices + 1
        for i in range(rings - 1):
            for j in range(slices):
                a = base + i * stride + j
                b = a + stride
                c = b + 1
                d = a + 1
                self.indices.extend([a, d, b, b, d, c])

    def add_rounded_box(
        self,
        center: Tuple[float, float, float],
        half_extents: Tuple[float, float, float],
        rot_y: float = 0.0,
        rot_z: float = 0.0,
    ):
        cx, cy, cz = center
        hx, hy, hz = half_extents
        cy_r, sy_r = math.cos(rot_y), math.sin(rot_y)
        cz_r, sz_r = math.cos(rot_z), math.sin(rot_z)

        def xform(p):
            x, y, z = p
            x1 = x * cz_r - y * sz_r
            y1 = x * sz_r + y * cz_r
            x2 = x1 * cy_r + z * sy_r
            z2 = -x1 * sy_r + z * cy_r
            return (cx + x2, cy + y1, cz + z2)

        def xform_n(n):
            x, y, z = n
            x1 = x * cz_r - y * sz_r
            y1 = x * sz_r + y * cz_r
            x2 = x1 * cy_r + z * sy_r
            z2 = -x1 * sy_r + z * cy_r
            return v_norm((x2, y1, z2))

        faces = [
            ((0, 0, 1), [(-hx, -hy, hz), (hx, -hy, hz), (hx, hy, hz), (-hx, hy, hz)]),
            ((0, 0, -1), [(hx, -hy, -hz), (-hx, -hy, -hz), (-hx, hy, -hz), (hx, hy, -hz)]),
            ((1, 0, 0), [(hx, -hy, hz), (hx, -hy, -hz), (hx, hy, -hz), (hx, hy, hz)]),
            ((-1, 0, 0), [(-hx, -hy, -hz), (-hx, -hy, hz), (-hx, hy, hz), (-hx, hy, -hz)]),
            ((0, 1, 0), [(-hx, hy, hz), (hx, hy, hz), (hx, hy, -hz), (-hx, hy, -hz)]),
            ((0, -1, 0), [(-hx, -hy, -hz), (hx, -hy, -hz), (hx, -hy, hz), (-hx, -hy, hz)]),
        ]
        for normal, quad in faces:
            base = len(self.positions)
            n = xform_n(normal)
            for pt in quad:
                self.positions.append(xform(pt))
                self.normals.append(n)
            self.indices.extend([base, base + 1, base + 2, base, base + 2, base + 3])

    def add_cylinder(
        self,
        p0: Tuple[float, float, float],
        p1: Tuple[float, float, float],
        r0: float,
        r1: float,
        slices: int = 16,
    ):
        axis = v_sub(p1, p0)
        length = math.sqrt(axis[0] ** 2 + axis[1] ** 2 + axis[2] ** 2)
        if length < 1e-6:
            return
        u = (axis[0] / length, axis[1] / length, axis[2] / length)
        ref = (1.0, 0.0, 0.0) if abs(u[0]) < 0.85 else (0.0, 0.0, 1.0)
        t1 = v_norm(v_cross(u, ref))
        t2 = v_norm(v_cross(u, t1))
        base = len(self.positions)
        for ring_i, (pt, rad) in enumerate([(p0, r0), (p1, r1)]):
            for j in range(slices + 1):
                th = 2.0 * math.pi * j / slices
                ct, st = math.cos(th), math.sin(th)
                dir_v = (t1[0] * ct + t2[0] * st, t1[1] * ct + t2[1] * st, t1[2] * ct + t2[2] * st)
                self.positions.append((pt[0] + dir_v[0] * rad, pt[1] + dir_v[1] * rad, pt[2] + dir_v[2] * rad))
                self.normals.append(v_norm(dir_v))
        stride = slices + 1
        for j in range(slices):
            a = base + j
            b = a + stride
            c = b + 1
            d = a + 1
            self.indices.extend([a, b, d, b, c, d])


def build_bako_chan() -> Tuple[Dict[str, dict], List[dict]]:
    # Palette matching Bako-chan official design sheet
    materials = {
        "skin": {"pbrMetallicRoughness": {"baseColorFactor": [0.99, 0.91, 0.87, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.7}},
        "blush": {"pbrMetallicRoughness": {"baseColorFactor": [0.98, 0.72, 0.75, 0.75], "metallicFactor": 0.0, "roughnessFactor": 0.8}, "alphaMode": "BLEND"},
        "hair_main": {"pbrMetallicRoughness": {"baseColorFactor": [0.85, 0.90, 0.98, 1.0], "metallicFactor": 0.05, "roughnessFactor": 0.45}},
        "hair_ice": {"pbrMetallicRoughness": {"baseColorFactor": [0.74, 0.84, 0.98, 1.0], "metallicFactor": 0.08, "roughnessFactor": 0.40}},
        "coat_white": {"pbrMetallicRoughness": {"baseColorFactor": [0.96, 0.97, 0.99, 1.0], "metallicFactor": 0.02, "roughnessFactor": 0.6}},
        "dress_slate": {"pbrMetallicRoughness": {"baseColorFactor": [0.84, 0.89, 0.97, 1.0], "metallicFactor": 0.02, "roughnessFactor": 0.65}},
        "trim_silver": {"pbrMetallicRoughness": {"baseColorFactor": [0.68, 0.76, 0.88, 1.0], "metallicFactor": 0.35, "roughnessFactor": 0.35}},
        "eye_sapphire": {"pbrMetallicRoughness": {"baseColorFactor": [0.21, 0.42, 0.87, 1.0], "metallicFactor": 0.1, "roughnessFactor": 0.2}},
        "eye_dark": {"pbrMetallicRoughness": {"baseColorFactor": [0.10, 0.16, 0.32, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.25}},
        "eye_highlight": {"pbrMetallicRoughness": {"baseColorFactor": [1.0, 1.0, 1.0, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.1}, "emissiveFactor": [0.9, 0.95, 1.0]},
        "mouth": {"pbrMetallicRoughness": {"baseColorFactor": [0.90, 0.49, 0.56, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.5}},
        "glass_frost": {"pbrMetallicRoughness": {"baseColorFactor": [0.84, 0.91, 1.0, 0.52], "metallicFactor": 0.05, "roughnessFactor": 0.18}, "alphaMode": "BLEND"},
        "orb_core": {"pbrMetallicRoughness": {"baseColorFactor": [0.28, 0.52, 0.97, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.12}, "emissiveFactor": [0.25, 0.48, 0.95]},
        "sock_white": {"pbrMetallicRoughness": {"baseColorFactor": [0.95, 0.96, 0.99, 1.0], "metallicFactor": 0.0, "roughnessFactor": 0.75}},
        "shoe_frost": {"pbrMetallicRoughness": {"baseColorFactor": [0.88, 0.92, 0.98, 1.0], "metallicFactor": 0.12, "roughnessFactor": 0.4}},
    }

    # --- Node: Body (centered around y=0..1.72, standing on y=0) ---
    body_parts: List[MeshPart] = []

    dress = MeshPart("dress", "dress_slate")
    dress.add_lathe(
        profile=[
            (0.01, 0.54),
            (0.30, 0.55),
            (0.25, 0.72),
            (0.18, 0.88),
            (0.16, 0.98),
            (0.14, 1.06),
        ],
        slices=32,
        z_scale=0.84,
        pleats=14,
        pleat_amp=0.055,
    )
    body_parts.append(dress)

    coat = MeshPart("coat", "coat_white")
    # Tailored frost-white short coat over upper torso & collar
    coat.add_lathe(
        profile=[
            (0.24, 0.75),
            (0.21, 0.86),
            (0.175, 0.98),
            (0.19, 1.08),
            (0.15, 1.15),
            (0.075, 1.17),
        ],
        slices=28,
        z_scale=0.82,
    )
    # Collar flaps
    coat.add_rounded_box((-0.07, 1.14, 0.12), (0.055, 0.032, 0.018), rot_y=0.35, rot_z=0.30)
    coat.add_rounded_box((0.07, 1.14, 0.12), (0.055, 0.032, 0.018), rot_y=-0.35, rot_z=-0.30)
    body_parts.append(coat)

    trim = MeshPart("trim", "trim_silver")
    # Clean silver hem belt & pocket rim
    trim.add_lathe(profile=[(0.244, 0.745), (0.246, 0.765), (0.242, 0.77)], slices=28, z_scale=0.82)
    trim.add_rounded_box((0.0, 1.13, 0.142), (0.025, 0.025, 0.012), rot_z=0.785)  # sapphire brooch base
    body_parts.append(trim)

    # Legs, thigh-high socks & Mary Jane shoes
    legs_skin = MeshPart("legs_skin", "skin")
    for sx in (-0.088, 0.088):
        legs_skin.add_cylinder((sx, 0.42, 0.0), (sx, 0.62, 0.0), 0.044, 0.055, slices=16)
    # Neck
    legs_skin.add_cylinder((0.0, 1.15, 0.0), (0.0, 1.24, 0.0), 0.045, 0.042, slices=16)
    body_parts.append(legs_skin)

    socks = MeshPart("socks", "sock_white")
    for sx in (-0.088, 0.088):
        socks.add_cylinder((sx, 0.08, 0.0), (sx, 0.43, 0.0), 0.036, 0.046, slices=16)
    body_parts.append(socks)

    shoes = MeshPart("shoes", "shoe_frost")
    for sx in (-0.088, 0.088):
        shoes.add_ellipsoid((sx, 0.045, 0.025), (0.046, 0.042, 0.082), stacks=12, slices=18)
    body_parts.append(shoes)

    # --- Node: Head (pivot at neck y=1.22) ---
    head_parts: List[MeshPart] = []
    face = MeshPart("face", "skin")
    # Cute chibi-balanced anime head (slight soft chin taper)
    face.add_ellipsoid((0.0, 0.19, 0.0), (0.205, 0.215, 0.195), stacks=20, slices=28, y_taper=0.08)
    # Tiny delicate ears
    face.add_ellipsoid((-0.205, 0.16, -0.01), (0.028, 0.045, 0.024), stacks=10, slices=12)
    face.add_ellipsoid((0.205, 0.16, -0.01), (0.028, 0.045, 0.024), stacks=10, slices=12)
    head_parts.append(face)

    blush = MeshPart("blush", "blush")
    blush.add_ellipsoid((-0.105, 0.125, 0.168), (0.034, 0.016, 0.012), stacks=8, slices=12)
    blush.add_ellipsoid((0.105, 0.125, 0.168), (0.034, 0.016, 0.012), stacks=8, slices=12)
    head_parts.append(blush)

    # Silver-white bob hair dome + sculpted side locks + bangs
    hair = MeshPart("hair_main", "hair_main")
    hair.add_ellipsoid((0.0, 0.225, -0.022), (0.228, 0.225, 0.222), stacks=20, slices=28, y_taper=-0.04)
    # Back bob shell
    hair.add_ellipsoid((0.0, 0.08, -0.105), (0.235, 0.205, 0.145), stacks=16, slices=24, y_taper=-0.12)
    # Side bob locks framing cheeks
    for sx in (-1.0, 1.0):
        hair.add_ellipsoid((sx * 0.205, 0.075, 0.035), (0.068, 0.195, 0.082), stacks=14, slices=18, rot_z=sx * 0.08, y_taper=-0.14)
        hair.add_ellipsoid((sx * 0.165, 0.035, 0.085), (0.046, 0.155, 0.055), stacks=12, slices=16, rot_z=sx * 0.14, y_taper=-0.18)
    # Layered front bangs
    for bx, bw, bh, bz, rz in [
        (-0.115, 0.052, 0.105, 0.165, 0.18),
        (-0.045, 0.055, 0.112, 0.185, 0.06),
        (0.035, 0.056, 0.108, 0.186, -0.05),
        (0.112, 0.052, 0.102, 0.166, -0.18),
    ]:
        hair.add_ellipsoid((bx, 0.275, bz), (bw, bh, 0.045), stacks=12, slices=14, rot_x=0.22, rot_z=rz, y_taper=-0.22)
    head_parts.append(hair)

    # Ice-blue translucent inner hair tips (subtle gradient accent)
    hair_ice = MeshPart("hair_ice", "hair_ice")
    for sx in (-1.0, 1.0):
        hair_ice.add_ellipsoid((sx * 0.185, -0.065, 0.045), (0.052, 0.082, 0.065), stacks=10, slices=14, rot_z=-sx * 0.12)
    hair_ice.add_ellipsoid((0.0, -0.085, -0.135), (0.215, 0.085, 0.105), stacks=10, slices=18)
    head_parts.append(hair_ice)

    # Two iconic translucent frosted-glass cube hairpins on left temple
    hairpins = MeshPart("hairpins", "glass_frost")
    hairpins.add_rounded_box((0.155, 0.305, 0.145), (0.028, 0.028, 0.028), rot_y=-0.35, rot_z=-0.22)
    hairpins.add_rounded_box((0.195, 0.260, 0.118), (0.023, 0.023, 0.023), rot_y=-0.42, rot_z=-0.18)
    head_parts.append(hairpins)

    # --- Child Nodes of Head: LeftEye, RightEye, Mouth ---
    def make_eye_parts(side: float) -> List[MeshPart]:
        iris = MeshPart("iris", "eye_sapphire")
        iris.add_ellipsoid((0.0, 0.0, 0.0), (0.038, 0.048, 0.018), stacks=12, slices=16)
        pupil = MeshPart("pupil", "eye_dark")
        pupil.add_ellipsoid((0.0, 0.004, 0.012), (0.022, 0.029, 0.010), stacks=10, slices=14)
        # Upper lash accent
        pupil.add_ellipsoid((0.0, 0.044, 0.011), (0.042, 0.011, 0.010), stacks=8, slices=12, rot_z=-side * 0.10)
        hl = MeshPart("catchlight", "eye_highlight")
        hl.add_ellipsoid((0.012, 0.017, 0.020), (0.011, 0.011, 0.006), stacks=8, slices=10)
        hl.add_ellipsoid((-0.011, -0.014, 0.019), (0.006, 0.006, 0.005), stacks=8, slices=10)
        return [iris, pupil, hl]

    mouth_part = MeshPart("mouth", "mouth")
    mouth_part.add_ellipsoid((0.0, 0.0, 0.0), (0.026, 0.011, 0.010), stacks=8, slices=12)

    # --- Node: LeftArm / RightArm (pivots at shoulders y=1.10) ---
    def make_arm_parts(side: float) -> List[MeshPart]:
        sleeve = MeshPart("sleeve", "coat_white")
        # Upper arm + curved forearm cradling forward toward the frosted box
        sleeve.add_cylinder((0.0, 0.0, 0.0), (side * 0.06, -0.18, 0.06), 0.044, 0.048, slices=14)
        sleeve.add_cylinder((side * 0.06, -0.18, 0.06), (-side * 0.05, -0.24, 0.21), 0.048, 0.042, slices=14)
        cuff = MeshPart("cuff", "trim_silver")
        cuff.add_ellipsoid((-side * 0.05, -0.24, 0.21), (0.044, 0.044, 0.022), stacks=8, slices=14)
        hand = MeshPart("hand", "skin")
        hand.add_ellipsoid((-side * 0.075, -0.24, 0.245), (0.034, 0.030, 0.038), stacks=10, slices=14)
        return [sleeve, cuff, hand]

    # --- Node: CoreOrb (floating frosted-glass pocket box + glowing sapphire orb at chest y=0.90, z=0.28) ---
    orb_parts = [
        MeshPart("sapphire_orb", "orb_core"),
        MeshPart("frosted_box", "glass_frost"),
    ]
    orb_parts[0].add_ellipsoid((0.0, 0.0, 0.0), (0.056, 0.056, 0.056), stacks=16, slices=22)
    orb_parts[1].add_rounded_box((0.0, 0.0, 0.0), (0.095, 0.095, 0.095), rot_y=0.35, rot_z=0.12)

    nodes = [
        {"name": "Body", "translation": [0.0, 0.0, 0.0], "parts": body_parts, "children": [1, 5, 6, 7]},
        {"name": "Head", "translation": [0.0, 1.21, 0.0], "parts": head_parts, "children": [2, 3, 4]},
        {"name": "LeftEye", "translation": [-0.076, 0.175, 0.182], "parts": make_eye_parts(-1.0), "children": []},
        {"name": "RightEye", "translation": [0.076, 0.175, 0.182], "parts": make_eye_parts(1.0), "children": []},
        {"name": "Mouth", "translation": [0.0, 0.095, 0.186], "parts": [mouth_part], "children": []},
        {"name": "LeftUpperArm", "translation": [-0.185, 1.09, 0.0], "parts": make_arm_parts(-1.0), "children": []},
        {"name": "RightUpperArm", "translation": [0.185, 1.09, 0.0], "parts": make_arm_parts(1.0), "children": []},
        {"name": "CoreOrb", "translation": [0.0, 0.87, 0.275], "parts": orb_parts, "children": []},
    ]
    return materials, nodes


def export_glb(out_path: Path):
    materials_dict, node_defs = build_bako_chan()
    mat_names = list(materials_dict.keys())
    mat_index = {name: i for i, name in enumerate(mat_names)}
    gltf_materials = [{"name": name, **materials_dict[name]} for name in mat_names]

    bin_buf = bytearray()
    buffer_views = []
    accessors = []
    meshes = []
    gltf_nodes = []

    def append_bytes(data: bytes, target: int) -> int:
        while len(bin_buf) % 4 != 0:
            bin_buf.append(0)
        offset = len(bin_buf)
        bin_buf.extend(data)
        bv_idx = len(buffer_views)
        buffer_views.append({
            "buffer": 0,
            "byteOffset": offset,
            "byteLength": len(data),
            "target": target,
        })
        return bv_idx

    for nd in node_defs:
        primitives = []
        for part in nd["parts"]:
            if not part.positions or not part.indices:
                continue
            pos_bytes = bytearray()
            norm_bytes = bytearray()
            min_v = [1e9, 1e9, 1e9]
            max_v = [-1e9, -1e9, -1e9]
            for p, n in zip(part.positions, part.normals):
                for k in range(3):
                    min_v[k] = min(min_v[k], p[k])
                    max_v[k] = max(max_v[k], p[k])
                pos_bytes.extend(struct.pack("<fff", *p))
                norm_bytes.extend(struct.pack("<fff", *n))
            idx_bytes = bytearray()
            for idx in part.indices:
                idx_bytes.extend(struct.pack("<H", idx))

            pos_bv = append_bytes(bytes(pos_bytes), 34962)
            norm_bv = append_bytes(bytes(norm_bytes), 34962)
            idx_bv = append_bytes(bytes(idx_bytes), 34963)

            pos_acc = len(accessors)
            accessors.append({
                "bufferView": pos_bv,
                "componentType": 5126,
                "count": len(part.positions),
                "type": "VEC3",
                "min": min_v,
                "max": max_v,
            })
            norm_acc = len(accessors)
            accessors.append({
                "bufferView": norm_bv,
                "componentType": 5126,
                "count": len(part.normals),
                "type": "VEC3",
            })
            idx_acc = len(accessors)
            accessors.append({
                "bufferView": idx_bv,
                "componentType": 5123,
                "count": len(part.indices),
                "type": "SCALAR",
            })
            primitives.append({
                "attributes": {"POSITION": pos_acc, "NORMAL": norm_acc},
                "indices": idx_acc,
                "material": mat_index[part.material],
            })

        mesh_idx = len(meshes)
        meshes.append({"name": nd["name"], "primitives": primitives})
        node_obj = {
            "name": nd["name"],
            "mesh": mesh_idx,
            "translation": nd["translation"],
        }
        if nd["children"]:
            node_obj["children"] = nd["children"]
        gltf_nodes.append(node_obj)

    while len(bin_buf) % 4 != 0:
        bin_buf.append(0)

    gltf = {
        "asset": {"version": "2.0", "generator": "Bako 3D Avatar Generator"},
        "scene": 0,
        "scenes": [{"name": "BakoChanStage", "nodes": [0]}],
        "nodes": gltf_nodes,
        "meshes": meshes,
        "materials": gltf_materials,
        "bufferViews": buffer_views,
        "accessors": accessors,
        "buffers": [{"byteLength": len(bin_buf)}],
    }

    json_bytes = json.dumps(gltf, separators=(",", ":")).encode("utf-8")
    while len(json_bytes) % 4 != 0:
        json_bytes += b" "

    total_len = 12 + 8 + len(json_bytes) + 8 + len(bin_buf)
    header = struct.pack("<III", 0x46546C67, 2, total_len)
    json_chunk = struct.pack("<II", len(json_bytes), 0x4E4F534A) + json_bytes
    bin_chunk = struct.pack("<II", len(bin_buf), 0x004E4942) + bytes(bin_buf)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(header + json_chunk + bin_chunk)
    tri_count = sum(len(p.indices) // 3 for nd in node_defs for p in nd["parts"])
    print(f"Generated {out_path} ({total_len / 1024:.1f} KiB, {len(gltf_nodes)} nodes, {tri_count} triangles)")


if __name__ == "__main__":
    root = Path(__file__).resolve().parent.parent
    export_glb(root / "app/src/main/assets/pets/bako-chan/bako_chan_3d.glb")
