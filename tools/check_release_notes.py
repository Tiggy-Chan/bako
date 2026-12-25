#!/usr/bin/env python3
"""Validate the bilingual GitHub release notes against installed Bako's updater."""
import argparse
import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
RELEASES = ROOT / "docs" / "releases"
MAX_BULLETS = 6
MAX_UNITS = 600
HISTORICAL = {"v0.2.7.md", "v0.2.8.md", "v0.2.9.md"}
TAG = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9][A-Za-z0-9.-]*)?\Z")
DETAILS = re.compile(r"<details>(.*?)</details>", re.DOTALL)
SUMMARY = re.compile(r"<summary>.*?</summary>", re.DOTALL)


def clean(line):
    # Match AppUpdateManager.extractReleaseHighlights.
    return re.sub(r"\*\*([^*]+)\*\*", r"\1", line).replace("`", "")


def utf16_units(text):
    return len(text.encode("utf-16-le")) // 2


def summary_lines(block, heading, language):
    lines = block.strip().splitlines()
    if not lines or lines[0].strip() != heading or sum(line.strip() == heading for line in lines) != 1:
        raise ValueError(f"{language}: expected leading heading {heading!r}")
    bullets = []
    for line in lines[1:]:
        if re.match(r"^#{1,6}\s", line):
            break
        if not line.strip():
            continue
        if not line.startswith("- ") or not line[2:].strip():
            raise ValueError(f"{language}: summary must contain nonempty, unindented '- ' bullets")
        bullets.append(clean(line.strip()))
    if not 1 <= len(bullets) <= MAX_BULLETS:
        raise ValueError(f"{language}: expected 1–{MAX_BULLETS} summary bullets; got {len(bullets)}")
    expected = "\n".join(bullets)
    units = utf16_units(expected)
    if units > MAX_UNITS:
        raise ValueError(f"{language}: {units} UTF-16 units exceeds {MAX_UNITS}; shorten/group bullets")
    # The legacy/current app reads the first six hyphen bullets anywhere in this
    # language block, even after a detailed heading. Compare the actual extraction
    # to the intended summary, not merely the headline section's length.
    parsed = "\n".join(clean(line.strip()) for line in block.splitlines()
                       if line.strip().startswith("- "))
    visible = "\n".join(parsed.splitlines()[:MAX_BULLETS])
    if visible != expected:
        raise ValueError(f"{language}: app would include unintended detail bullets; use numbered detail lists when summary has fewer than six bullets")
    return len(bullets), units


def validate(body, tag):
    if not TAG.fullmatch(tag):
        raise ValueError(f"Invalid release tag: {tag!r}")
    blocks = list(DETAILS.finditer(body))
    if len(blocks) != 1 or body.count("<details>") != 1 or body.count("</details>") != 1:
        raise ValueError("Expected exactly one <details> block containing the Chinese notes")
    match = blocks[0]
    zh = match.group(1)
    if len(list(SUMMARY.finditer(zh))) != 1 or not SUMMARY.match(zh.lstrip()):
        raise ValueError("Chinese <details> block must start with a single <summary> element")
    zh = SUMMARY.sub("", zh)
    en = body[:match.start()] + body[match.end():]
    return {
        "EN": summary_lines(en, f"### What's New in Bako {tag}", "EN"),
        "ZH": summary_lines(zh, f"### Bako {tag} 更新内容", "ZH"),
    }


def check_file(tag):
    if not TAG.fullmatch(tag):
        raise ValueError(f"Invalid release tag: {tag!r}")
    path = RELEASES / f"{tag}.md"
    if not path.is_file():
        raise ValueError(f"Missing required release notes: docs/releases/{tag}.md")
    body = path.read_text(encoding="utf-8")
    stats = validate(body, tag)
    print(f"{path.name}: " + "; ".join(f"{lang} {bullets} bullets, {units}/{MAX_UNITS} UTF-16 units" for lang, (bullets, units) in stats.items()))
    return body


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--tag", help="Validate exactly docs/releases/<tag>.md")
    group.add_argument("--all", action="store_true", help="Validate every release note under the current contract")
    group.add_argument("--verify-json", metavar="TAG", help="Validate canonical file and compare with GitHub Release JSON read from stdin")
    args = parser.parse_args()
    try:
        if args.all:
            candidates = sorted(p for p in RELEASES.glob("v*.md") if p.name not in HISTORICAL)
            if not candidates:
                raise ValueError("No current-contract release files found")
            for path in candidates:
                check_file(path.stem)
        elif args.tag:
            check_file(args.tag)
        else:
            expected = check_file(args.verify_json)
            actual = json.load(sys.stdin).get("body")
            if not isinstance(actual, str) or actual.replace("\r\n", "\n").rstrip("\r\n") != expected.rstrip("\r\n"):
                raise ValueError("Published GitHub Release body differs from the validated release notes file")
            validate(actual, args.verify_json)
            print("GitHub Release body matches the canonical file")
        return 0
    except (OSError, ValueError, TypeError) as exc:
        print(f"Release notes check failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
