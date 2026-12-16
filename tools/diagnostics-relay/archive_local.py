#!/usr/bin/env python3
"""
Local Mac archive manager for Bako diagnostics & wish-wall history.

Never deletes local archived logs:
  1. Additive rsync mirror from server:/var/lib/bako-diagnostics -> <archive_dir>/raw-mirror/
  2. Organizes logs by app version into <archive_dir>/releases/v<version>/
     - manifest.json (version, severity, status, reply, device counts)
     - summary.md (human-readable digest)
     - resolved/ , open/ , self-dev-filtered/
  3. Produces compressed .tar.gz bundles in <archive_dir>/bundles/
     (strictly excludes self-dev logs and debug quarantine for safe external archival)
  4. Optional --baidu-dir <path> copies clean release bundles when desired.
"""

import argparse
import datetime
import glob
import io
import json
import os
import shlex
import shutil
import subprocess
import tarfile
from collections import defaultdict


def is_dev_test_device(record, exclude_models=()):
    """Separates developer debug builds or explicitly configured dev test devices from public archives."""
    if str(record.get("build_type", "")).lower() == "debug":
        return True
    dev_id = f"{record.get('device_brand', '').strip()} {record.get('device_model', '').strip()}".strip()
    if exclude_models and dev_id in exclude_models:
        return True
    return False


def sync_from_server(remote_host, remote_dir, raw_mirror_dir):
    os.makedirs(raw_mirror_dir, exist_ok=True)
    # Single compressed SSH tar stream (-n avoids stdin wait): fast, zero remote rsync dependency, strictly additive locally.
    data = subprocess.check_output(
        ["ssh", "-n", "-o", "BatchMode=yes", "-o", "ControlMaster=no", "-o", "ControlPath=none", "-o", "ConnectTimeout=10", remote_host, f"tar -C {shlex.quote(remote_dir)} -czf - ."],
        timeout=90,
    )
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tar:
        for member in tar.getmembers():
            if member.name in (".", "./") or member.name.startswith("/") or ".." in member.name.split("/"):
                continue
            target = os.path.join(raw_mirror_dir, member.name.lstrip("./"))
            if member.isdir():
                os.makedirs(target, exist_ok=True)
            elif member.isfile():
                # Always refresh _meta/ (triage & wishes), never overwrite existing historical log files
                if not os.path.exists(target) or "_meta/" in member.name:
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    src = tar.extractfile(member)
                    if src is not None:
                        tmp = target + ".tmp"
                        with open(tmp, "wb") as out:
                            shutil.copyfileobj(src, out)
                        os.replace(tmp, target)


def organize_archives(archive_dir, baidu_dir=None, exclude_models=()):
    raw_dir = os.path.join(archive_dir, "raw-mirror")
    releases_dir = os.path.join(archive_dir, "releases")
    bundles_dir = os.path.join(archive_dir, "bundles")
    wish_dir = os.path.join(archive_dir, "wish-wall")
    os.makedirs(releases_dir, exist_ok=True)
    os.makedirs(bundles_dir, exist_ok=True)
    os.makedirs(wish_dir, exist_ok=True)

    triage_path = os.path.join(raw_dir, "_meta", "triage.json")
    triage = {}
    if os.path.isfile(triage_path):
        with open(triage_path, "r", encoding="utf-8") as fh:
            triage = json.load(fh).get("fingerprints", {})

    wishes_path = os.path.join(raw_dir, "_meta", "wishes.json")
    if os.path.isfile(wishes_path):
        shutil.copy2(wishes_path, os.path.join(wish_dir, "wishes-latest.json"))

    by_version = defaultdict(list)
    for path in sorted(glob.glob(os.path.join(raw_dir, "**", "*.json"), recursive=True)):
        rel = os.path.relpath(path, raw_dir)
        if rel.startswith("_meta") or rel.startswith("_debug_quarantine"):
            continue
        try:
            with open(path, "r", encoding="utf-8") as fh:
                rec = json.load(fh)
        except Exception:
            continue
        if not isinstance(rec, dict):
            continue
        ver = str(rec.get("app_version") or "unknown").strip()
        by_version[ver].append((path, rec))

    now_str = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    for ver, items in sorted(by_version.items()):
        vdir = os.path.join(releases_dir, f"v{ver}")
        resolved_dir = os.path.join(vdir, "resolved")
        open_dir = os.path.join(vdir, "open")
        dev_dir = os.path.join(vdir, "self-dev-filtered")
        for d in (resolved_dir, open_dir, dev_dir):
            if os.path.isdir(d):
                shutil.rmtree(d)
            os.makedirs(d, exist_ok=True)

        fp_stats = defaultdict(lambda: {"count": 0, "devices": set(), "title": "", "category": "", "files": []})
        dev_count = 0
        for src_path, rec in items:
            fn = os.path.basename(src_path)
            if is_dev_test_device(rec, exclude_models=exclude_models):
                dev_count += 1
                shutil.copy2(src_path, os.path.join(dev_dir, fn))
                continue
            fp = str(rec.get("fingerprint") or "unknown")
            tr = triage.get(fp, {})
            st = tr.get("status", "received")
            dst = os.path.join(resolved_dir if st in ("fixed", "env_or_usage", "wontfix") else open_dir, fn)
            shutil.copy2(src_path, dst)
            info = fp_stats[fp]
            info["count"] += 1
            info["devices"].add(f"{rec.get('device_brand', '')} {rec.get('device_model', '')}".strip())
            info["title"] = tr.get("display_title") or rec.get("title", "")
            info["category"] = rec.get("category", "runtime")
            info["files"].append(fn)

        manifest = {
            "app_version": ver,
            "archived_at_utc": now_str,
            "external_log_count": sum(v["count"] for v in fp_stats.values()),
            "self_dev_filtered_count": dev_count,
            "fingerprints": {},
        }
        md_lines = [
            f"# Bako v{ver} 脱敏诊断日志归档",
            f"- 归档时间：{now_str}",
            f"- 外部用户日志：{manifest['external_log_count']} 条（独立指纹 {len(fp_stats)} 个）",
            f"- 已单独隔离的开发机日志：{dev_count} 条",
            "",
            "| 指纹 | 等级 | 状态 | 命中 | 机型数 | 标题 | 评语 |",
            "| :--- | :--- | :--- | ---: | ---: | :--- | :--- |",
        ]
        for fp, info in sorted(fp_stats.items(), key=lambda kv: -kv[1]["count"]):
            tr = triage.get(fp, {})
            entry = {
                "category": info["category"],
                "title": info["title"],
                "count": info["count"],
                "devices": sorted(info["devices"]),
                "severity": tr.get("severity", "pending"),
                "status": tr.get("status", "received"),
                "fixed_version": tr.get("fixed_version", ""),
                "reply": tr.get("reply", ""),
            }
            manifest["fingerprints"][fp] = entry
            def _md_cell(s):
                return str(s or "").replace("|", "\\|").replace("\r", " ").replace("\n", " ")
            md_lines.append(
                f"| `{fp}` | {_md_cell(entry['severity'])} | {_md_cell(entry['status'])} | {entry['count']} | {len(entry['devices'])} | {_md_cell(entry['title'])} | {_md_cell(entry['reply'])} |"
            )

        with open(os.path.join(vdir, "manifest.json"), "w", encoding="utf-8") as fh:
            json.dump(manifest, fh, ensure_ascii=False, indent=2)
        with open(os.path.join(vdir, "summary.md"), "w", encoding="utf-8") as fh:
            fh.write("\n".join(md_lines) + "\n")

        # Build clean public-safe archive tarball (excludes self-dev-filtered)
        bundle_path = os.path.join(bundles_dir, f"bako-diagnostics-v{ver}.tar.gz")
        with tarfile.open(bundle_path, "w:gz") as tar:
            for item_name in ("manifest.json", "summary.md", "resolved", "open"):
                full = os.path.join(vdir, item_name)
                if os.path.exists(full):
                    tar.add(full, arcname=f"v{ver}/{item_name}")

        if baidu_dir and os.path.isdir(baidu_dir):
            dest_dir = os.path.join(baidu_dir, "bako-diagnostics-archives")
            os.makedirs(dest_dir, exist_ok=True)
            shutil.copy2(bundle_path, os.path.join(dest_dir, os.path.basename(bundle_path)))

        print(f"[archive] v{ver}: external={manifest['external_log_count']}, self_dev={dev_count}, bundle={bundle_path}")


def main():
    p = argparse.ArgumentParser(description="Sync and archive Bako diagnostics logs locally.")
    p.add_argument("--remote-host", default="server")
    p.add_argument("--remote-dir", default="/var/lib/bako-diagnostics")
    p.add_argument("--archive-dir", default=os.path.expanduser("~/Archives/bako-diagnostics"))
    p.add_argument("--baidu-dir", default="", help="Optional local Baidu Netdisk sync directory")
    p.add_argument("--exclude-device", action="append", default=[], help="Exclude specific 'Brand Model' test devices from public bundles")
    p.add_argument("--skip-sync", action="store_true")
    args = p.parse_args()

    env_excl = [x.strip() for x in os.environ.get("BAKO_ARCHIVE_EXCLUDE_DEVICES", "").split(",") if x.strip()]
    exclude_models = tuple(args.exclude_device + env_excl)

    if not args.skip_sync:
        sync_from_server(args.remote_host, args.remote_dir, os.path.join(args.archive_dir, "raw-mirror"))
    organize_archives(args.archive_dir, baidu_dir=args.baidu_dir or None, exclude_models=exclude_models)


if __name__ == "__main__":
    main()
