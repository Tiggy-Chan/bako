#!/usr/bin/env python3
"""Validate all Android values*/strings.xml files for XML integrity, duplicate keys, and printf placeholder parity."""

from __future__ import annotations

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

PLACEHOLDER_RE = re.compile(r"%(?:(\d+)\$)?[-+#0,(]*(?:\d+)?(?:\.\d+)?[sdifxXoeEgGaAbBcChH%]")


def extract_placeholders(value: str) -> list[str]:
    tokens: list[str] = []
    for m in PLACEHOLDER_RE.finditer(value):
        raw = m.group(0)
        if raw == "%%":
            continue
        tokens.append(raw)
    return sorted(tokens)


def parse_strings(path: pathlib.Path) -> tuple[dict[str, str], list[str]]:
    errors: list[str] = []
    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        return {}, [f"{path}: invalid XML: {exc}"]

    root = tree.getroot()
    strings: dict[str, str] = {}
    for elem in root.findall("string"):
        name = elem.attrib.get("name", "").strip()
        if not name:
            errors.append(f"{path}: <string> missing name attribute")
            continue
        if name in strings:
            errors.append(f"{path}: duplicate string key '{name}'")
            continue
        strings[name] = "".join(elem.itertext())
    return strings, errors


def main() -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    res_dir = repo_root / "app" / "src" / "main" / "res"
    base_file = res_dir / "values" / "strings.xml"
    if not base_file.is_file():
        print(f"Base strings file not found: {base_file}", file=sys.stderr)
        return 1

    base_strings, errors = parse_strings(base_file)
    base_placeholders = {k: extract_placeholders(v) for k, v in base_strings.items()}
    locale_files = sorted(p for p in res_dir.glob("values-*/strings.xml") if p.is_file())
    if not locale_files:
        errors.append("No localized values-*/strings.xml files found")

    for loc_file in locale_files:
        loc_strings, loc_errors = parse_strings(loc_file)
        errors.extend(loc_errors)
        rel = loc_file.relative_to(repo_root)
        for key, value in loc_strings.items():
            if key not in base_strings:
                errors.append(f"{rel}: orphan key '{key}' not present in values/strings.xml")
                continue
            expected_ph = base_placeholders[key]
            actual_ph = extract_placeholders(value)
            if actual_ph != expected_ph:
                errors.append(
                    f"{rel}: placeholder mismatch for '{key}': expected {expected_ph}, got {actual_ph}"
                )

    if errors:
        for err in errors:
            print(f"[FAIL] {err}", file=sys.stderr)
        return 1

    print(
        f"[OK] Validated {len(locale_files) + 1} locale strings.xml files "
        f"({len(base_strings)} base keys, 0 XML/duplicate/placeholder/orphan errors)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
