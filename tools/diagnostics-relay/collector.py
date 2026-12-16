#!/usr/bin/env python3
"""
Bako Privacy-Safe Diagnostics & Transparency Hub (`logs.bako.run`).

Zero-dependency Python 3 server providing:
  - GET  /                    : Read-only public transparency & wish-wall status page (no web upload forms)
  - GET  /v1/public           : Read-only JSON feed of active redacted logs & moderated wishes
  - GET  /health              : Health & disk quota telemetry
  - POST /v1/diagnostics      : App-only redacted diagnostics intake (PoW + rate limit + disk quota + redaction)
  - POST /v1/wishes           : App-only wish-wall intake (PoW + rate limit + moderation queue)
  - POST /v1/status           : Per-device receipt-verified status sync (zero cross-user leakage)
  - GET  /v1/admin/pending    : Admin queue inspection (Bearer ADMIN_TOKEN)
  - POST /v1/admin/triage     : Admin triage/reply update for logs & wishes (Bearer ADMIN_TOKEN)
"""

import datetime
import hashlib
import html
import http.server
import json
import os
import re
import secrets
import socketserver
import threading
import time
import uuid

HOST = os.environ.get("BAKO_DIAG_HOST", "127.0.0.1")
PORT = int(os.environ.get("BAKO_DIAG_PORT", "19876"))
DATA_DIR = os.path.abspath(os.environ.get("BAKO_DIAG_DATA_DIR", "/var/lib/bako-diagnostics"))
ADMIN_TOKEN = os.environ.get("BAKO_DIAG_ADMIN_TOKEN", "").strip()

MAX_DIAG_BODY = 131_072          # 128 KiB
MAX_WISH_BODY = 16_384           # 16 KiB
MAX_STATUS_BODY = 32_768         # 32 KiB
MAX_ADMIN_BODY = 65_536          # 64 KiB
MAX_LOG_DISK_BYTES = 150 * 1024 * 1024   # 150 MiB hard cap for production diagnostics
MAX_DEBUG_DISK_BYTES = 20 * 1024 * 1024  # 20 MiB separate cap for debug quarantine
MAX_WISH_DISK_BYTES = 20 * 1024 * 1024   # 20 MiB hard cap for wishes
MAX_RECEIPTS_ENTRIES = 50_000
MAX_CONCURRENT_REQUESTS = 32
SOCKET_TIMEOUT_SEC = 10.0

POW_DIFFICULTY_BITS = 16
POW_MAX_DRIFT_SEC = 600
MIN_POW_VERSION_CODE = 11        # v0.2.8 (code 10) legacy clients accepted with stricter rate limits
MAX_SAMPLES_PER_FP_PUBLIC = 3
PUBLIC_CACHE_TTL_SEC = 30.0

ALLOWED_LOG_SEVERITIES = {"p0", "p1", "p2", "p3", "env", "pending"}
ALLOWED_LOG_STATUSES = {"received", "triaging", "fixing", "fixed", "env_or_usage", "wontfix"}
ALLOWED_WISH_STATUSES = {"pending_review", "evaluating", "planned", "shipped", "declined"}

# Public display expiration windows (metadata receipts remain 180 days so returning apps still get replies)
OPEN_ISSUE_PUBLIC_DAYS = 60
RESOLVED_ISSUE_PUBLIC_DAYS = 30
WISH_ACTIVE_PUBLIC_DAYS = 90
WISH_SHIPPED_PUBLIC_DAYS = 30
WISH_DECLINED_PUBLIC_DAYS = 14
RECEIPT_RETENTION_DAYS = 180

SAFE_TOKEN = re.compile(r"[^A-Za-z0-9_.-]+")
SALT = secrets.token_hex(16)
STATE_LOCK = threading.RLock()
REQ_SEMAPHORE = threading.BoundedSemaphore(MAX_CONCURRENT_REQUESTS)
RATE_MAP = {}       # key -> list[ts]
USED_POW = {}       # proof_key -> ts
PUBLIC_CACHE = {"version": 0, "cached_version": -1, "ts": 0.0, "payload": None}

# Defense-in-depth server-side redaction patterns
PUBLIC_HOSTS = {
    "bako.run", "logs.bako.run", "huggingface.co", "hf-mirror.com", "github.com", "api.github.com",
    "api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com", "openrouter.ai",
    "api.deepseek.com", "api.groq.com", "dashscope.aliyuncs.com", "ark.cn-beijing.volces.com",
}
REDACT_RULES = [
    (re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"), "[REDACTED_PRIVATE_KEY]"),
    (re.compile(r"(Authorization\s*[:=]\s*(?:Bearer|Basic)\s+)([^\s\"'`,;]+)", re.I), r"\1[REDACTED_TOKEN]"),
    (re.compile(r"(x-api-key\s*[:=]\s*)([^\s\"'`,;]+)", re.I), r"\1[REDACTED_API_KEY]"),
    (re.compile(r'(?i)("(?:apiKey|api_key|token|access_token|refresh_token|receipt_token|password|passwd|secret|client_secret|private_key)"\s*:\s*")([^"]*)(")'), r"\1[REDACTED]\3"),
    (re.compile(r"(?i)([?&](?:api_key|apikey|token|access_token|key|secret)=)([^&\s\"'<>`]+)"), r"\1[REDACTED]"),
    (re.compile(r"(?<![A-Za-z0-9_-])sk-ant-[A-Za-z0-9_-]{12,}"), "[REDACTED_ANTHROPIC_KEY]"),
    (re.compile(r"(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{12,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"(?<![A-Za-z0-9_])hf_[A-Za-z0-9]{12,}"), "[REDACTED_HF_TOKEN]"),
    (re.compile(r"(?<![A-Za-z0-9_])(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})"), "[REDACTED_GH_TOKEN]"),
    (re.compile(r"(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{20,}"), "[REDACTED_GOOGLE_KEY]"),
    (re.compile(r"(?<![A-Za-z0-9_-])gsk_[A-Za-z0-9_-]{16,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"(?<![A-Za-z0-9_-])(?:omni|bako)-[a-fA-F0-9]{16,}"), "[REDACTED_LOCAL_TOKEN]"),
    (re.compile(r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b"), "[REDACTED_EMAIL]"),
    (re.compile(r"/Users/[^/\s\"'<>`]+/"), "/Users/[REDACTED]/"),
    (re.compile(r"/home/[^/\s\"'<>`]+/"), "/home/[REDACTED]/"),
    (re.compile(r"(?i)([A-Z]:\\Users\\)([^\\\s\"'<>`]+)(\\)"), r"\1[REDACTED]\3"),
    (re.compile(r"/(?:sdcard|storage/emulated/\d+)/Download/Bako/workspaces/[^/\s\"'<>`]+/"), "/sdcard/Download/Bako/workspaces/[REDACTED]/"),
    (re.compile(r"/(?:sdcard|storage/emulated/\d+)/Download/(?!Bako/(?:models|outputs)/)[^\s\"'<>`]+"), "/sdcard/Download/[REDACTED_FILE]"),
]
IPV4_RX = re.compile(r"(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.])")
SOCKET_HOST_RX = re.compile(r'(?i)(Unable to resolve host "|failed to connect to |UnknownHostException:\s*|Hostname\s+)([A-Za-z0-9](?:[A-Za-z0-9-]*\.)+[A-Za-z]{2,})(["/\s:]|$)')

META_DIR = os.path.join(DATA_DIR, "_meta")
TRIAGE_PATH = os.path.join(META_DIR, "triage.json")
RECEIPTS_PATH = os.path.join(META_DIR, "receipts.json")
WISHES_PATH = os.path.join(META_DIR, "wishes.json")
DEBUG_DIR = os.path.join(DATA_DIR, "_debug_quarantine")


def utc_now():
    return datetime.datetime.now(datetime.timezone.utc)


def parse_iso(ts):
    if not ts:
        return None
    try:
        return datetime.datetime.fromisoformat(str(ts).replace("Z", "+00:00"))
    except Exception:
        return None


def redact_text(value):
    if not isinstance(value, str) or not value:
        return ""
    out = value
    for rx, rep in REDACT_RULES:
        out = rx.sub(rep, out)

    def _mask_host(m):
        host = m.group(2).lower()
        if any(host == h or host.endswith("." + h) for h in PUBLIC_HOSTS):
            return m.group(0)
        return f"{m.group(1)}[REDACTED_HOST]{m.group(3)}"

    out = SOCKET_HOST_RX.sub(_mask_host, out)

    def _mask_ip(m):
        a, b, c, d = (int(m.group(i)) for i in range(1, 5))
        if max(a, b, c, d) > 255:
            return m.group(0)
        if a == 127 or (a == 0 and b == 0 and c == 0 and d == 0):
            return m.group(0)
        is_private = (
            a == 10
            or (a == 192 and b == 168)
            or (a == 172 and 16 <= b <= 31)
            or (a == 169 and b == 254)
            or (a == 100 and 64 <= b <= 127)
            or (a == 198 and b in (18, 19))
        )
        return "[REDACTED_LAN_IP]" if is_private else m.group(0)

    return IPV4_RX.sub(_mask_ip, out)


def has_leading_zero_bits(digest_bytes, bits):
    rem = bits
    for b in digest_bytes:
        if rem <= 0:
            return True
        if rem >= 8:
            if b != 0:
                return False
            rem -= 8
        else:
            mask = (0xFF << (8 - rem)) & 0xFF
            return (b & mask) == 0
    return rem <= 0


def parse_int(val, default=0):
    if isinstance(val, bool) or val is None:
        return default
    try:
        return int(val)
    except (ValueError, TypeError):
        return default


def canonical_subject_tag(subject):
    return hashlib.sha256(str(subject).strip().encode("utf-8")).hexdigest()[:16]


def verify_and_consume_pow(scope, subject, ts_raw, nonce_raw):
    try:
        ts = int(ts_raw)
        nonce = int(nonce_raw)
    except Exception:
        return False
    now = int(time.time())
    if abs(now - ts) > POW_MAX_DRIFT_SEC:
        return False
    tag = canonical_subject_tag(subject)
    msg_v2 = f"bako-pow-v2:{scope}:{ts}:{tag}:{nonce}".encode("utf-8")
    msg_v1 = f"bako-pow-v1:{scope}:{ts}:{str(subject)[:64]}:{nonce}".encode("utf-8")
    valid = has_leading_zero_bits(hashlib.sha256(msg_v2).digest(), POW_DIFFICULTY_BITS) or has_leading_zero_bits(
        hashlib.sha256(msg_v1).digest(), POW_DIFFICULTY_BITS
    )
    if not valid:
        return False
    proof_key = f"{scope}:{ts}:{tag}:{nonce}"
    with STATE_LOCK:
        cutoff = now - POW_MAX_DRIFT_SEC * 2
        if len(USED_POW) > 4096:
            expired = [k for k, v in USED_POW.items() if v < cutoff]
            for k in expired:
                USED_POW.pop(k, None)
            if len(USED_POW) > 8192:
                for k in sorted(USED_POW, key=USED_POW.get)[:2048]:
                    USED_POW.pop(k, None)
        if proof_key in USED_POW:
            return False
        USED_POW[proof_key] = now
    return True


def invalidate_public_cache():
    with STATE_LOCK:
        PUBLIC_CACHE["version"] += 1


def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as fh:
            return json.load(fh)
    except Exception:
        return default


def save_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(obj, fh, ensure_ascii=False, indent=2)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def dir_size_bytes(root, skip_dirs=()):
    total = 0
    for cur_root, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in skip_dirs]
        for fn in files:
            try:
                total += os.path.getsize(os.path.join(cur_root, fn))
            except OSError:
                pass
    return total


def hash_token(tok):
    return hashlib.sha256(tok.encode("utf-8")).hexdigest()


def check_rate_limit(handler, bucket, max_req, window_sec):
    # Trust only Nginx-injected X-Real-IP (never client-spoofable leftmost X-Forwarded-For)
    real_ip = (handler.headers.get("X-Real-IP") or "").strip()
    ip = real_ip or handler.client_address[0] or "unknown"
    hour = int(time.time() // 3600)
    key = f"{bucket}:{hashlib.sha256(f'{SALT}:{hour}:{ip}'.encode()).hexdigest()[:16]}"
    now = time.time()
    with STATE_LOCK:
        arr = [t for t in RATE_MAP.get(key, []) if now - t < window_sec]
        if len(arr) >= max_req:
            RATE_MAP[key] = arr
            return False
        arr.append(now)
        RATE_MAP[key] = arr
        if len(RATE_MAP) > 4096:
            # Evict stale entries rather than wiping active rate limits
            stale = [k for k, v in RATE_MAP.items() if not v or (now - max(v)) > 3600]
            for k in stale:
                RATE_MAP.pop(k, None)
            if len(RATE_MAP) > 6144:
                for k in sorted(RATE_MAP, key=lambda x: max(RATE_MAP[x]) if RATE_MAP[x] else 0)[:1024]:
                    RATE_MAP.pop(k, None)
        return True


def iter_log_files():
    if not os.path.isdir(DATA_DIR):
        return []
    out = []
    for entry in sorted(os.scandir(DATA_DIR), key=lambda e: e.name):
        if not entry.is_dir() or entry.name.startswith("_"):
            continue
        for f in sorted(os.scandir(entry.path), key=lambda e: e.name):
            if f.is_file() and f.name.endswith(".json"):
                out.append(f.path)
    return out


def prune_receipts(receipts):
    cutoff = utc_now() - datetime.timedelta(days=RECEIPT_RETENTION_DAYS)
    keep = {}
    for k, v in receipts.items():
        dt = parse_iso(v.get("created_at"))
        if dt is None or dt >= cutoff:
            keep[k] = v
    if len(keep) > MAX_RECEIPTS_ENTRIES:
        ordered = sorted(keep.items(), key=lambda kv: kv[1].get("created_at", ""))
        keep = dict(ordered[-MAX_RECEIPTS_ENTRIES:])
    return keep


def is_issue_visible_on_public_page(triage_entry, last_seen_iso):
    if triage_entry.get("hidden"):
        return False
    status = triage_entry.get("status", "received")
    now = utc_now()
    if status in ("fixed", "env_or_usage", "wontfix"):
        ref = parse_iso(triage_entry.get("resolved_at") or triage_entry.get("updated_at") or last_seen_iso)
        if ref and (now - ref).days >= RESOLVED_ISSUE_PUBLIC_DAYS:
            return False
        return True
    ref = parse_iso(last_seen_iso or triage_entry.get("updated_at"))
    if ref and (now - ref).days >= OPEN_ISSUE_PUBLIC_DAYS:
        return False
    return True


def is_wish_visible_on_public_page(wish):
    if not wish.get("published"):
        return False
    status = wish.get("status", "pending_review")
    if status == "pending_review":
        return False
    now = utc_now()
    ref = parse_iso(wish.get("updated_at") or wish.get("created_at"))
    if not ref:
        return True
    age_days = (now - ref).days
    if status == "declined":
        return age_days < WISH_DECLINED_PUBLIC_DAYS
    if status == "shipped":
        return age_days < WISH_SHIPPED_PUBLIC_DAYS
    return age_days < WISH_ACTIVE_PUBLIC_DAYS


def get_cached_public_payload():
    now = time.time()
    with STATE_LOCK:
        if (
            PUBLIC_CACHE["payload"] is not None
            and PUBLIC_CACHE["cached_version"] == PUBLIC_CACHE["version"]
            and (now - PUBLIC_CACHE["ts"]) < PUBLIC_CACHE_TTL_SEC
        ):
            return PUBLIC_CACHE["payload"]
        ver = PUBLIC_CACHE["version"]
    built = build_public_payload()
    with STATE_LOCK:
        if PUBLIC_CACHE["version"] == ver:
            PUBLIC_CACHE["payload"] = built
            PUBLIC_CACHE["cached_version"] = ver
            PUBLIC_CACHE["ts"] = time.time()
    return built


def redact_exit_reasons(raw_list):
    if not isinstance(raw_list, list):
        return []
    out = []
    for ex in raw_list[:3]:
        if not isinstance(ex, dict):
            continue
        item = {
            "timestamp": str(ex.get("timestamp", ""))[:40],
            "reason": str(ex.get("reason", ""))[:32],
            "status": parse_int(ex.get("status"), 0),
            "pss_mb": parse_int(ex.get("pss_mb"), 0),
            "rss_mb": parse_int(ex.get("rss_mb"), 0),
        }
        desc = redact_text(str(ex.get("description", "")))[:200]
        if desc:
            item["description"] = desc
        trace = redact_text(str(ex.get("trace_excerpt", "")))[:3200]
        if trace:
            item["trace_excerpt"] = trace
        out.append(item)
    return out


def build_public_payload():
    with STATE_LOCK:
        triage_db = load_json(TRIAGE_PATH, {"fingerprints": {}})
        fp_triage = triage_db.get("fingerprints", {})
        wishes_db = load_json(WISHES_PATH, {"items": []})
        files = iter_log_files()

    groups = {}
    all_devices = set()
    total_logs = 0

    for path in files:
        try:
            with open(path, "r", encoding="utf-8") as fh:
                d = json.load(fh)
        except Exception:
            continue
        if not isinstance(d, dict):
            continue
        if d.get("build_type") == "debug":
            continue
        fp = SAFE_TOKEN.sub("", str(d.get("fingerprint", "unknown")))[:24] or "unknown"
        total_logs += 1
        dev_label = f"{d.get('device_brand', '').strip()} {d.get('device_model', '').strip()}".strip() or "Android Device"
        all_devices.add(dev_label)
        ts = d.get("_received_at_utc") or d.get("generated_at") or ""

        g = groups.get(fp)
        if g is None:
            g = {
                "fingerprint": fp,
                "category": str(d.get("category", "runtime")),
                "title": redact_text(str(d.get("title", "Diagnostics Report")))[:140],
                "error": redact_text(str(d.get("error", "")))[:500],
                "count": 0,
                "devices": {},
                "versions": set(),
                "first_seen": ts,
                "last_seen": ts,
                "samples": [],
            }
            groups[fp] = g
        g["count"] += 1
        g["devices"][dev_label] = g["devices"].get(dev_label, 0) + 1
        if d.get("app_version"):
            g["versions"].add(str(d.get("app_version")))
        if ts and (not g["first_seen"] or ts < g["first_seen"]):
            g["first_seen"] = ts
        if ts and (not g["last_seen"] or ts > g["last_seen"]):
            g["last_seen"] = ts

        # Keep exact redacted verbatim sample (latest up to MAX_SAMPLES_PER_FP_PUBLIC)
        clean_sample = {
            "report_id": d.get("_report_id") or os.path.basename(path)[:-5],
            "received_at": ts,
            "trigger": d.get("trigger", "manual"),
            "app_version": d.get("app_version", ""),
            "android_release": d.get("android_release", ""),
            "android_sdk": d.get("android_sdk", 0),
            "device": dev_label,
            "soc_model": d.get("soc_model", ""),
            "total_ram_mb": d.get("total_ram_mb", 0),
            "avail_ram_mb": d.get("avail_ram_mb", 0),
            "active_backend": d.get("active_backend", ""),
            "vulkan_available": d.get("vulkan_available", False),
            "opencl_available": d.get("opencl_available", False),
            "hexagon_available": d.get("hexagon_available", False),
            "ready_model_ids": [redact_text(str(m)) for m in (d.get("ready_model_ids") if isinstance(d.get("ready_model_ids"), list) else [])[:12]],
            "error": redact_text(str(d.get("error", ""))),
            "note": redact_text(str(d.get("note", ""))),
            "exit_reasons": redact_exit_reasons(d.get("exit_reasons")),
            "breadcrumbs": redact_text(str(d.get("breadcrumbs", ""))),
            "last_java_crash": redact_text(str(d.get("last_java_crash", ""))),
            "log_tail": redact_text(str(d.get("log_tail", ""))),
        }
        g["samples"].append(clean_sample)
        if len(g["samples"]) > MAX_SAMPLES_PER_FP_PUBLIC:
            g["samples"] = g["samples"][-MAX_SAMPLES_PER_FP_PUBLIC:]

    sev_rank = {"p0": 0, "p1": 1, "p2": 2, "p3": 3, "env": 4, "pending": 5}
    issues = []
    archived_count = 0
    for fp, g in groups.items():
        tr = fp_triage.get(fp, {})
        if not is_issue_visible_on_public_page(tr, g["last_seen"]):
            archived_count += 1
            continue
        status = tr.get("status", "received")
        severity = tr.get("severity", "pending")
        expires_days = RESOLVED_ISSUE_PUBLIC_DAYS if status in ("fixed", "env_or_usage", "wontfix") else OPEN_ISSUE_PUBLIC_DAYS
        ref_dt = parse_iso(tr.get("resolved_at") or tr.get("updated_at") or g["last_seen"]) if status in ("fixed", "env_or_usage", "wontfix") else parse_iso(g["last_seen"])
        remaining_days = max(1, expires_days - (utc_now() - ref_dt).days) if ref_dt else expires_days
        issues.append({
            "fingerprint": fp,
            "category": g["category"],
            "title": tr.get("display_title") or g["title"],
            "error": g["error"],
            "count": g["count"],
            "device_count": len(g["devices"]),
            "devices": [{"name": k, "count": v} for k, v in sorted(g["devices"].items(), key=lambda x: -x[1])[:8]],
            "versions": sorted(g["versions"]),
            "first_seen": g["first_seen"],
            "last_seen": g["last_seen"],
            "severity": severity,
            "status": status,
            "reply": tr.get("reply", ""),
            "fixed_version": tr.get("fixed_version", ""),
            "updated_at": tr.get("updated_at", ""),
            "remaining_public_days": remaining_days,
            "samples": list(reversed(g["samples"])),
        })

    issues.sort(key=lambda x: (sev_rank.get(x["severity"], 9), -x["count"], x["fingerprint"]))

    public_wishes = []
    for w in wishes_db.get("items", []):
        if not is_wish_visible_on_public_page(w):
            continue
        public_wishes.append({
            "id": w["id"],
            "category": w.get("category", "feature"),
            "title": w.get("title", ""),
            "detail": w.get("detail", ""),
            "status": w.get("status", "evaluating"),
            "reply": w.get("reply", ""),
            "fixed_version": w.get("fixed_version", ""),
            "created_at": w.get("created_at", ""),
            "updated_at": w.get("updated_at", ""),
            "app_version": w.get("app_version", ""),
        })
    public_wishes.sort(key=lambda x: x.get("updated_at") or x.get("created_at"), reverse=True)

    return {
        "generated_at": utc_now().isoformat(),
        "stats": {
            "total_logs": total_logs,
            "active_issues": len(issues),
            "archived_issues": archived_count,
            "unique_devices": len(all_devices),
            "fixed_issues": sum(1 for i in issues if i["status"] == "fixed"),
            "in_progress_issues": sum(1 for i in issues if i["status"] in ("fixing", "triaging")),
            "public_wishes": len(public_wishes),
        },
        "policy": {
            "open_public_days": OPEN_ISSUE_PUBLIC_DAYS,
            "resolved_public_days": RESOLVED_ISSUE_PUBLIC_DAYS,
            "receipt_retention_days": RECEIPT_RETENTION_DAYS,
            "web_submission_enabled": False,
        },
        "issues": issues,
        "wishes": public_wishes,
    }


PUBLIC_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none';" />
<title>Bako 脱敏日志公示与许愿墙 · logs.bako.run</title>
<style>
  :root {
    --bg: #f6f7f9; --surface: #ffffff; --field: #f0f2f6; --ink: #1b1f24; --muted: #5b636e; --dim: #8a929c;
    --line: #e2e6ec; --accent: #2f66df; --accent-soft: #eaf0fd;
    --p0-bg: #fdecee; --p0-fg: #b42334; --p1-bg: #fff3e6; --p1-fg: #b55309;
    --p2-bg: #eaf1fe; --p2-fg: #2457c5; --p3-bg: #eef1f5; --p3-fg: #545d68;
    --st-fixed-bg: #e8f7ef; --st-fixed-fg: #1b7346;
    --st-fixing-bg: #eaf1fe; --st-fixing-fg: #2457c5;
    --st-triaging-bg: #fff6e5; --st-triaging-fg: #9c6508;
    --st-env-bg: #eef1f5; --st-env-fg: #545d68;
  }
  @media (prefers-color-scheme: dark) {
    :root {
      --bg: #0e1014; --surface: #161920; --field: #1d212a; --ink: #eef0f4; --muted: #a1a8b3; --dim: #737b87;
      --line: #272c36; --accent: #7aa2ff; --accent-soft: #1b253d;
      --p0-bg: #3b1920; --p0-fg: #ff8e9b; --p1-bg: #3a2614; --p1-fg: #ffb870;
      --p2-bg: #1a2742; --p2-fg: #8bb4ff; --p3-bg: #232730; --p3-fg: #a3abb8;
      --st-fixed-bg: #153324; --st-fixed-fg: #6cd69e;
      --st-fixing-bg: #1a2742; --st-fixing-fg: #8bb4ff;
      --st-triaging-bg: #362a14; --st-triaging-fg: #f0c36d;
      --st-env-bg: #232730; --st-env-fg: #a3abb8;
    }
  }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif; background: var(--bg); color: var(--ink); line-height: 1.6; -webkit-font-smoothing: antialiased; }
  .wrap { max-width: 960px; margin: 0 auto; padding: 28px 18px 64px; }
  header { margin-bottom: 22px; }
  .brand { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
  .brand h1 { font-size: 22px; font-weight: 650; margin: 0; letter-spacing: -0.02em; }
  .pill-ro { font-size: 12px; color: var(--muted); background: var(--surface); border: 1px solid var(--line); border-radius: 999px; padding: 4px 10px; }
  .thanks { margin-top: 14px; background: var(--surface); border: 1px solid var(--line); border-radius: 14px; padding: 14px 16px; color: var(--muted); font-size: 14px; }
  .thanks strong { color: var(--ink); }
  .stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(145px, 1fr)); gap: 10px; margin: 18px 0 20px; }
  .stat { background: var(--surface); border: 1px solid var(--line); border-radius: 12px; padding: 12px 14px; }
  .stat .num { font-size: 22px; font-weight: 650; letter-spacing: -0.02em; }
  .stat .lbl { font-size: 12px; color: var(--dim); margin-top: 2px; }
  .tabs { display: flex; gap: 8px; border-bottom: 1px solid var(--line); padding-bottom: 10px; margin-bottom: 16px; flex-wrap: wrap; }
  .tab { border: 1px solid var(--line); background: var(--surface); color: var(--muted); padding: 7px 14px; border-radius: 10px; font-size: 14px; font-weight: 500; cursor: pointer; }
  .tab.active { background: var(--accent-soft); color: var(--accent); border-color: transparent; font-weight: 600; }
  .filters { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 14px; }
  .chip { border: 1px solid var(--line); background: var(--surface); color: var(--muted); padding: 4px 10px; border-radius: 999px; font-size: 12px; cursor: pointer; }
  .chip.active { background: var(--ink); color: var(--bg); border-color: var(--ink); }
  .card { background: var(--surface); border: 1px solid var(--line); border-radius: 14px; padding: 16px; margin-bottom: 12px; }
  .card-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
  .badges { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; }
  .badge { display: inline-block; font-size: 11px; font-weight: 600; padding: 2px 8px; border-radius: 6px; }
  .sev-p0 { background: var(--p0-bg); color: var(--p0-fg); }
  .sev-p1 { background: var(--p1-bg); color: var(--p1-fg); }
  .sev-p2 { background: var(--p2-bg); color: var(--p2-fg); }
  .sev-p3, .sev-env, .sev-pending { background: var(--p3-bg); color: var(--p3-fg); }
  .st-fixed, .st-shipped { background: var(--st-fixed-bg); color: var(--st-fixed-fg); }
  .st-fixing, .st-planned { background: var(--st-fixing-bg); color: var(--st-fixing-fg); }
  .st-triaging, .st-evaluating { background: var(--st-triaging-bg); color: var(--st-triaging-fg); }
  .st-env_or_usage, .st-wontfix, .st-declined, .st-received { background: var(--st-env-bg); color: var(--st-env-fg); }
  .ver-badge { background: var(--accent-soft); color: var(--accent); }
  .title { font-size: 15px; font-weight: 600; margin: 8px 0 4px; word-break: break-word; }
  .meta { font-size: 12px; color: var(--dim); display: flex; gap: 12px; flex-wrap: wrap; }
  .reply { margin-top: 10px; background: var(--field); border-radius: 10px; padding: 10px 12px; font-size: 13px; color: var(--ink); }
  .reply-lbl { font-size: 11px; font-weight: 600; color: var(--accent); margin-bottom: 3px; }
  details { margin-top: 10px; }
  summary { cursor: pointer; font-size: 12px; color: var(--muted); user-select: none; }
  pre { margin: 8px 0 0; padding: 10px 12px; background: var(--field); border: 1px solid var(--line); border-radius: 10px; overflow-x: auto; font-size: 11.5px; line-height: 1.5; color: var(--muted); font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; white-space: pre-wrap; word-break: break-word; }
  .empty { text-align: center; padding: 36px 16px; color: var(--dim); background: var(--surface); border: 1px dashed var(--line); border-radius: 14px; font-size: 14px; }
  footer { margin-top: 32px; padding-top: 16px; border-top: 1px solid var(--line); font-size: 12px; color: var(--dim); }
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div class="brand">
      <h1>Bako 脱敏日志公示与许愿墙</h1>
      <span class="pill-ro">只读公示页 · 仅支持在 Bako App 内提交</span>
    </div>
    <div class="thanks">
      <strong>致谢每一位让 Bako 变得更好的朋友：</strong>
      端侧本地 AI 需要面对成百上千种芯片、内存与系统驱动组合。下面每一份脱敏诊断日志与每一条真诚许愿，都直接帮助我们定位真机问题、推进版本迭代。为保证完全公开透明，本页原样展示已脱敏的日志样本与逐条处理答复；绝不含聊天内容、提示词、密钥、序列号或原始 IP。你的设备可在 Bako App「设置 → 我的反馈与许愿进度」精准同步仅属于自己的处理进展。
    </div>
  </header>

  <section class="stats" id="stats"></section>

  <nav class="tabs">
    <button class="tab active" data-tab="logs">诊断日志公示</button>
    <button class="tab" data-tab="wishes">许愿墙（已审核公开）</button>
  </nav>

  <div id="logs-panel">
    <div class="filters" id="sev-filters"></div>
    <div class="filters" id="st-filters"></div>
    <div id="logs-list"></div>
  </div>

  <div id="wishes-panel" style="display:none">
    <div class="thanks" style="margin-top:0;margin-bottom:14px;">
      <strong>如何许愿：</strong>为防止网页脚本灌水，请打开真机 Bako App →「设置 → 反馈与许愿」提交需求。所有许愿都会先经筛选过滤，无论采纳与否，你都能在自己的 App 里收到明确答复。
    </div>
    <div id="wishes-list"></div>
  </div>

  <footer id="footer">
    加载中…
  </footer>
</div>
<script>
const SEV_LABELS = { p0: "P0 紧急", p1: "P1 高", p2: "P2 中", p3: "P3 低", env: "环境/用法", pending: "待分级" };
const ST_LABELS = {
  fixed: "已修复", fixing: "修复中", triaging: "排查中", env_or_usage: "使用/环境问题", wontfix: "暂不处理", received: "已收录",
  evaluating: "评估中", planned: "已采纳", shipped: "已上线", declined: "暂不计划"
};
let DATA = null;
let sevFilter = "all";
let stFilter = "all";

function esc(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}
function fmtDate(iso) {
  if (!iso) return "";
  try { return new Date(iso).toLocaleString("zh-CN", { hour12: false }); } catch { return iso; }
}

function renderStats() {
  const s = DATA.stats;
  document.getElementById("stats").innerHTML = [
    ["已收录脱敏日志", s.total_logs],
    ["当前公示问题", s.active_issues],
    ["覆盖机型数", s.unique_devices],
    ["已修复 / 跟进中", `${s.fixed_issues} / ${s.in_progress_issues}`],
    ["已公开许愿", s.public_wishes]
  ].map(([l, n]) => `<div class="stat"><div class="num">${esc(n)}</div><div class="lbl">${esc(l)}</div></div>`).join("");
}

function renderFilters() {
  const sevs = [["all", "全部等级"], ["p0", "P0 紧急"], ["p1", "P1 高"], ["p2", "P2 中"], ["p3", "P3 低"], ["env", "环境/用法"]];
  document.getElementById("sev-filters").innerHTML = sevs.map(([k, l]) =>
    `<button class="chip ${sevFilter === k ? "active" : ""}" data-sev="${k}">${l}</button>`
  ).join("");
  const sts = [["all", "全部状态"], ["fixed", "已修复"], ["fixing", "修复中"], ["triaging", "排查中"], ["env_or_usage", "使用/环境问题"], ["received", "已收录"]];
  document.getElementById("st-filters").innerHTML = sts.map(([k, l]) =>
    `<button class="chip ${stFilter === k ? "active" : ""}" data-st="${k}">${l}</button>`
  ).join("");
  document.querySelectorAll("[data-sev]").forEach(b => b.onclick = () => { sevFilter = b.dataset.sev; renderFilters(); renderLogs(); });
  document.querySelectorAll("[data-st]").forEach(b => b.onclick = () => { stFilter = b.dataset.st; renderFilters(); renderLogs(); });
}

function renderLogs() {
  const list = (DATA.issues || []).filter(i =>
    (sevFilter === "all" || i.severity === sevFilter) &&
    (stFilter === "all" || i.status === stFilter)
  );
  const el = document.getElementById("logs-list");
  if (!list.length) {
    el.innerHTML = `<div class="empty">当前筛选条件下暂无公示记录</div>`;
    return;
  }
  el.innerHTML = list.map(i => {
    const verHtml = i.fixed_version ? `<span class="badge ver-badge">预计/已含版本：${esc(i.fixed_version)}</span>` : "";
    const devStr = (i.devices || []).map(d => `${d.name}×${d.count}`).join(" · ");
    const replyHtml = i.reply ? `<div class="reply"><div class="reply-lbl">开发者答复与排查进展</div><div>${esc(i.reply)}</div></div>` : "";
    const samplesHtml = (i.samples || []).map((smp, idx) =>
      `<details><summary>查看原样脱敏日志样本 #${idx + 1}（${esc(smp.device)} · v${esc(smp.app_version)} · ${esc(smp.trigger)} · ${esc(fmtDate(smp.received_at))}）</summary><pre>${esc(JSON.stringify(smp, null, 2))}</pre></details>`
    ).join("");
    return `<article class="card">
      <div class="card-head">
        <div class="badges">
          <span class="badge sev-${esc(i.severity)}">${esc(SEV_LABELS[i.severity] || i.severity)}</span>
          <span class="badge st-${esc(i.status)}">${esc(ST_LABELS[i.status] || i.status)}</span>
          <span class="badge st-received">${esc(i.category)}</span>
          ${verHtml}
        </div>
        <span class="meta"><span>指纹 #${esc(i.fingerprint)}</span><span>命中 ${esc(i.count)} 次</span></span>
      </div>
      <div class="title">${esc(i.title)}</div>
      <div class="meta">
        <span>涉及机型（${esc(i.device_count)}）：${esc(devStr)}</span>
        <span>最近上报：${esc(fmtDate(i.last_seen))}</span>
        <span>公示剩余约 ${esc(i.remaining_public_days)} 天（到期转入离线归档）</span>
      </div>
      ${replyHtml}
      ${samplesHtml}
    </article>`;
  }).join("");
}

function renderWishes() {
  const list = DATA.wishes || [];
  const el = document.getElementById("wishes-list");
  if (!list.length) {
    el.innerHTML = `<div class="empty">首批许愿墙已就绪，欢迎在 Bako App「设置 → 反馈与许愿」留下你的第一条想法。</div>`;
    return;
  }
  el.innerHTML = list.map(w => {
    const verHtml = w.fixed_version ? `<span class="badge ver-badge">目标/上线版本：${esc(w.fixed_version)}</span>` : "";
    const replyHtml = w.reply ? `<div class="reply"><div class="reply-lbl">开发者回应</div><div>${esc(w.reply)}</div></div>` : "";
    return `<article class="card">
      <div class="card-head">
        <div class="badges">
          <span class="badge st-${esc(w.status)}">${esc(ST_LABELS[w.status] || w.status)}</span>
          <span class="badge st-received">${esc(w.category)}</span>
          ${verHtml}
        </div>
        <span class="meta"><span>#${esc(w.id)}</span><span>${esc(fmtDate(w.created_at))}</span></span>
      </div>
      <div class="title">${esc(w.title)}</div>
      ${w.detail ? `<div style="font-size:13.5px;color:var(--muted);margin-top:4px;white-space:pre-wrap;">${esc(w.detail)}</div>` : ""}
      ${replyHtml}
    </article>`;
  }).join("");
}

document.querySelectorAll(".tab").forEach(btn => {
  btn.onclick = () => {
    document.querySelectorAll(".tab").forEach(x => x.classList.remove("active"));
    btn.classList.add("active");
    document.getElementById("logs-panel").style.display = btn.dataset.tab === "logs" ? "" : "none";
    document.getElementById("wishes-panel").style.display = btn.dataset.tab === "wishes" ? "" : "none";
  };
});

fetch("/v1/public").then(r => r.json()).then(d => {
  DATA = d;
  renderStats();
  renderFilters();
  renderLogs();
  renderWishes();
  document.getElementById("footer").textContent =
    `数据更新时间：${fmtDate(d.generated_at)} · 公示保留策略：未关闭问题 ${d.policy.open_public_days} 天，已解决/已答复记录 ${d.policy.resolved_public_days} 天后自动下架并完整归档；App 端状态索引留存 ${d.policy.receipt_retention_days} 天。`;
}).catch(() => {
  document.getElementById("logs-list").innerHTML = `<div class="empty">加载公示数据失败，请稍后刷新。</div>`;
});
</script>
</body>
</html>
"""


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = SOCKET_TIMEOUT_SEC

    def setup(self):
        super().setup()
        self.connection.settimeout(SOCKET_TIMEOUT_SEC)

    def handle(self):
        if not REQ_SEMAPHORE.acquire(blocking=False):
            try:
                self.connection.sendall(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            except Exception:
                pass
            return
        try:
            super().handle()
        finally:
            REQ_SEMAPHORE.release()

    def log_message(self, fmt, *args):
        # Strictly zero raw-IP stdout/stderr access logging.
        pass

    def _send_bytes(self, code, content_type, body_bytes):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body_bytes)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.end_headers()
        self.wfile.write(body_bytes)

    def _send_json(self, code, payload):
        self._send_bytes(code, "application/json; charset=utf-8", json.dumps(payload, ensure_ascii=False).encode("utf-8"))

    def _read_json(self, max_bytes):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(400, {"ok": False, "error": "invalid_content_length"})
            return None
        if length <= 0 or length > max_bytes:
            self._send_json(413, {"ok": False, "error": "payload_too_large"})
            return None
        try:
            obj = json.loads(self.rfile.read(length).decode("utf-8"))
            if not isinstance(obj, dict):
                raise ValueError("not_object")
            return obj
        except Exception:
            self._send_json(400, {"ok": False, "error": "invalid_json"})
            return None

    def _require_admin(self):
        if not ADMIN_TOKEN:
            self._send_json(503, {"ok": False, "error": "admin_not_configured"})
            return False
        auth = self.headers.get("Authorization", "").strip()
        if not auth.startswith("Bearer ") or not secrets.compare_digest(auth[7:].strip(), ADMIN_TOKEN):
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return False
        return True

    def do_GET(self):
        path = self.path.split("?", 1)[0].rstrip("/") or "/"
        if path == "/":
            self._send_bytes(200, "text/html; charset=utf-8", PUBLIC_HTML.encode("utf-8"))
            return
        if path in ("/health", "/v1/diagnostics/health", "/v1/bako/diagnostics/health"):
            log_bytes = dir_size_bytes(DATA_DIR, skip_dirs=("_meta", "_debug_quarantine"))
            self._send_json(200, {
                "ok": True,
                "service": "bako-diagnostics-hub",
                "log_disk_mb": round(log_bytes / (1024 * 1024), 2),
                "log_quota_mb": MAX_LOG_DISK_BYTES // (1024 * 1024),
            })
            return
        if path == "/v1/public":
            if not check_rate_limit(self, "public", 60, 60):
                self._send_json(429, {"ok": False, "error": "rate_limited"})
                return
            self._send_json(200, get_cached_public_payload())
            return
        if path == "/v1/admin/pending":
            if not self._require_admin():
                return
            with STATE_LOCK:
                wishes = load_json(WISHES_PATH, {"items": []}).get("items", [])
                triage = load_json(TRIAGE_PATH, {"fingerprints": {}}).get("fingerprints", {})
            self._send_json(200, {
                "ok": True,
                "pending_wishes": [w for w in wishes if w.get("status") == "pending_review"],
                "all_wishes": wishes,
                "triage_fingerprints": triage,
            })
            return
        self._send_json(404, {"ok": False, "error": "not_found"})

    def do_POST(self):
        path = self.path.split("?", 1)[0].rstrip("/")
        if path in ("/v1/diagnostics", "/v1/bako/diagnostics"):
            self._handle_diagnostics_upload()
        elif path == "/v1/wishes":
            self._handle_wish_submit()
        elif path == "/v1/status":
            self._handle_status_sync()
        elif path == "/v1/admin/triage":
            self._handle_admin_triage()
        else:
            self._send_json(404, {"ok": False, "error": "not_found"})

    def _handle_diagnostics_upload(self):
        obj = self._read_json(MAX_DIAG_BODY)
        if obj is None:
            return
        if parse_int(obj.get("schema_version"), 0) != 1:
            self._send_json(400, {"ok": False, "error": "unsupported_schema"})
            return
        sdk = parse_int(obj.get("android_sdk"), 0)
        ver_code = parse_int(obj.get("app_version_code"), 0)
        if sdk < 28 or sdk > 50 or ver_code <= 0:
            self._send_json(400, {"ok": False, "error": "invalid_device_metadata"})
            return

        fp = SAFE_TOKEN.sub("", str(obj.get("fingerprint", "")))[:24]
        if not fp:
            raw_fp = f"{obj.get('app_version')}|{obj.get('category')}|{obj.get('error')}"
            fp = hashlib.sha256(raw_fp.encode("utf-8")).hexdigest()[:16]

        pow_ts = self.headers.get("X-Bako-Pow-Ts", "")
        pow_nonce = self.headers.get("X-Bako-Pow-Nonce", "")
        has_pow = bool(pow_ts and pow_nonce)
        if ver_code >= MIN_POW_VERSION_CODE or has_pow:
            if not verify_and_consume_pow("diag", fp, pow_ts, pow_nonce):
                self._send_json(403, {"ok": False, "error": "invalid_pow"})
                return
            if not check_rate_limit(self, "diag", 8, 600):
                self._send_json(429, {"ok": False, "error": "rate_limited"})
                return
        else:
            # Backward compatibility for v0.2.8 (code 10) already installed on real phones
            if not check_rate_limit(self, "diag_legacy", 4, 600):
                self._send_json(429, {"ok": False, "error": "rate_limited"})
                return

        now = utc_now()
        cat = SAFE_TOKEN.sub("", str(obj.get("category", "runtime")))[:24] or "runtime"
        report_id = f"{now.strftime('%Y%m%d_%H%M%S')}_{cat}_{fp}_{uuid.uuid4().hex[:6]}"
        build_type = "debug" if str(obj.get("build_type", "release")).lower() == "debug" else "release"
        raw_models = obj.get("ready_model_ids")
        safe_models = [redact_text(str(m))[:120] for m in raw_models[:16]] if isinstance(raw_models, list) else []

        sanitized = {
            "schema_version": 1,
            "fingerprint": fp,
            "generated_at": str(obj.get("generated_at", ""))[:40],
            "trigger": SAFE_TOKEN.sub("", str(obj.get("trigger", "manual")))[:24] or "manual",
            "app_version": str(obj.get("app_version", "unknown"))[:32],
            "app_version_code": ver_code,
            "build_type": build_type,
            "android_sdk": sdk,
            "android_release": str(obj.get("android_release", ""))[:24],
            "device_brand": str(obj.get("device_brand", ""))[:48],
            "device_model": str(obj.get("device_model", ""))[:64],
            "soc_model": str(obj.get("soc_model", ""))[:64],
            "primary_abi": str(obj.get("primary_abi", ""))[:24],
            "total_ram_mb": parse_int(obj.get("total_ram_mb"), 0),
            "avail_ram_mb": parse_int(obj.get("avail_ram_mb"), 0),
            "oem_family": str(obj.get("oem_family", ""))[:32],
            "active_backend": str(obj.get("active_backend", ""))[:32],
            "vulkan_available": bool(obj.get("vulkan_available", False)),
            "opencl_available": bool(obj.get("opencl_available", False)),
            "hexagon_available": bool(obj.get("hexagon_available", False)),
            "ready_model_ids": safe_models,
            "category": cat,
            "title": redact_text(str(obj.get("title", "Diagnostics Report")))[:140],
            "error": redact_text(str(obj.get("error", "")))[:500],
            "note": redact_text(str(obj.get("note", "")))[:800],
            "summary_markdown": redact_text(str(obj.get("summary_markdown", "")))[:8000],
            "log_tail": redact_text(str(obj.get("log_tail", "")))[:6000],
            "breadcrumbs": redact_text(str(obj.get("breadcrumbs", "")))[:3000],
            "last_java_crash": redact_text(str(obj.get("last_java_crash", "")))[:3000],
            "exit_reasons": redact_exit_reasons(obj.get("exit_reasons")),
            "_received_at_utc": now.isoformat(),
            "_report_id": report_id,
        }

        receipt_token = secrets.token_hex(16)
        with STATE_LOCK:
            if build_type == "debug":
                if dir_size_bytes(DEBUG_DIR) >= MAX_DEBUG_DISK_BYTES:
                    self._send_json(507, {"ok": False, "error": "debug_quota_reached"})
                    return
                target_root = DEBUG_DIR
            else:
                if dir_size_bytes(DATA_DIR, skip_dirs=("_meta", "_debug_quarantine")) >= MAX_LOG_DISK_BYTES:
                    self._send_json(507, {"ok": False, "error": "storage_quota_reached"})
                    return
                target_root = os.path.join(DATA_DIR, now.strftime("%Y-%m-%d"))
            os.makedirs(target_root, exist_ok=True)
            dest = os.path.join(target_root, f"{report_id}.json")
            save_json(dest, sanitized)

            receipts = prune_receipts(load_json(RECEIPTS_PATH, {}))
            receipts[f"log:{report_id}"] = {
                "kind": "log",
                "id": report_id,
                "fingerprint": fp,
                "token_hash": hash_token(receipt_token),
                "created_at": now.isoformat(),
            }
            save_json(RECEIPTS_PATH, receipts)

            triage_db = load_json(TRIAGE_PATH, {"fingerprints": {}})
            tr = triage_db.get("fingerprints", {}).get(fp, {})
            if build_type != "debug":
                PUBLIC_CACHE["version"] += 1

        self._send_json(200, {
            "ok": True,
            "id": report_id,
            "fingerprint": fp,
            "receipt_token": receipt_token,
            "received_at": now.isoformat(),
            "severity": tr.get("severity", "pending"),
            "status": tr.get("status", "received"),
            "reply": tr.get("reply", ""),
            "fixed_version": tr.get("fixed_version", ""),
        })

    def _handle_wish_submit(self):
        obj = self._read_json(MAX_WISH_BODY)
        if obj is None:
            return
        if parse_int(obj.get("schema_version"), 0) != 1:
            self._send_json(400, {"ok": False, "error": "unsupported_schema"})
            return
        sdk = parse_int(obj.get("android_sdk"), 0)
        ver_code = parse_int(obj.get("app_version_code"), 0)
        if sdk < 28 or sdk > 50 or ver_code <= 0:
            self._send_json(400, {"ok": False, "error": "invalid_client"})
            return

        raw_title = str(obj.get("title", "")).strip()[:80]
        title = redact_text(raw_title)[:80]
        detail = redact_text(str(obj.get("detail", "")).strip())[:600]
        if len(title) < 4 or len(title) + len(detail) < 8:
            self._send_json(400, {"ok": False, "error": "too_short", "message": "请填写至少 8 个字的有效描述"})
            return

        pow_ts = self.headers.get("X-Bako-Pow-Ts", "")
        pow_nonce = self.headers.get("X-Bako-Pow-Nonce", "")
        if not verify_and_consume_pow("wish", title, pow_ts, pow_nonce):
            self._send_json(403, {"ok": False, "error": "invalid_pow", "message": "安全校验未通过，请确认手机系统时间准确后重试"})
            return

        if not check_rate_limit(self, "wish", 2, 3600):
            self._send_json(429, {"ok": False, "error": "rate_limited", "message": "提交过于频繁，请 1 小时后再试"})
            return

        now = utc_now()
        content_hash = hashlib.sha256(f"{title.lower()}|{detail.lower()}".encode("utf-8")).hexdigest()[:16]
        cat = SAFE_TOKEN.sub("", str(obj.get("category", "feature")))[:24] or "feature"
        wish_id = f"wish_{now.strftime('%Y%m%d_%H%M%S')}_{uuid.uuid4().hex[:6]}"
        receipt_token = secrets.token_hex(16)

        with STATE_LOCK:
            if os.path.isfile(WISHES_PATH) and os.path.getsize(WISHES_PATH) >= MAX_WISH_DISK_BYTES:
                self._send_json(507, {"ok": False, "error": "wish_quota_reached", "message": "许愿池暂满，请稍后再试"})
                return
            wishes_db = load_json(WISHES_PATH, {"items": []})
            items = wishes_db.get("items", [])
            if any(w.get("content_hash") == content_hash for w in items[-200:]):
                self._send_json(409, {"ok": False, "error": "duplicate_wish", "message": "这条愿望已经收到过啦，感谢支持！"})
                return
            wish = {
                "id": wish_id,
                "category": cat,
                "title": title,
                "detail": detail,
                "content_hash": content_hash,
                "app_version": str(obj.get("app_version", ""))[:32],
                "app_version_code": ver_code,
                "build_type": "debug" if str(obj.get("build_type", "release")).lower() == "debug" else "release",
                "device_brand": str(obj.get("device_brand", ""))[:32],
                "device_model": str(obj.get("device_model", ""))[:48],
                "status": "pending_review",
                "published": False,
                "reply": "已收到你的许愿，等待开发者筛选评估，后续进度会同步到你的 App。",
                "fixed_version": "",
                "created_at": now.isoformat(),
                "updated_at": now.isoformat(),
            }
            items.append(wish)
            wishes_db["items"] = items
            save_json(WISHES_PATH, wishes_db)

            receipts = prune_receipts(load_json(RECEIPTS_PATH, {}))
            receipts[f"wish:{wish_id}"] = {
                "kind": "wish",
                "id": wish_id,
                "token_hash": hash_token(receipt_token),
                "created_at": now.isoformat(),
            }
            save_json(RECEIPTS_PATH, receipts)

        self._send_json(200, {
            "ok": True,
            "id": wish_id,
            "receipt_token": receipt_token,
            "received_at": now.isoformat(),
            "status": "pending_review",
            "reply": wish["reply"],
        })

    def _handle_status_sync(self):
        if not check_rate_limit(self, "status", 30, 600):
            self._send_json(429, {"ok": False, "error": "rate_limited"})
            return
        obj = self._read_json(MAX_STATUS_BODY)
        if obj is None:
            return
        req_items = obj.get("items")
        if not isinstance(req_items, list) or len(req_items) > 50:
            self._send_json(400, {"ok": False, "error": "invalid_items"})
            return

        with STATE_LOCK:
            receipts = load_json(RECEIPTS_PATH, {})
            triage = load_json(TRIAGE_PATH, {"fingerprints": {}}).get("fingerprints", {})
            wishes = {w["id"]: w for w in load_json(WISHES_PATH, {"items": []}).get("items", []) if "id" in w}

        results = []
        for entry in req_items:
            if not isinstance(entry, dict):
                continue
            kind = str(entry.get("kind", ""))
            item_id = str(entry.get("id", ""))
            token = str(entry.get("receipt_token", ""))
            if kind not in ("log", "wish") or not item_id or not token:
                continue
            rec = receipts.get(f"{kind}:{item_id}")
            if not rec or not secrets.compare_digest(rec.get("token_hash", ""), hash_token(token)):
                continue
            if kind == "log":
                fp = rec.get("fingerprint", "")
                tr = triage.get(fp, {})
                results.append({
                    "kind": "log",
                    "id": item_id,
                    "fingerprint": fp,
                    "severity": tr.get("severity", "pending"),
                    "status": tr.get("status", "received"),
                    "reply": tr.get("reply", ""),
                    "fixed_version": tr.get("fixed_version", ""),
                    "updated_at": tr.get("updated_at", rec.get("created_at", "")),
                })
            else:
                w = wishes.get(item_id)
                if not w:
                    continue
                results.append({
                    "kind": "wish",
                    "id": item_id,
                    "severity": "wish",
                    "status": w.get("status", "pending_review"),
                    "reply": w.get("reply", ""),
                    "fixed_version": w.get("fixed_version", ""),
                    "updated_at": w.get("updated_at", w.get("created_at", "")),
                })
        self._send_json(200, {"ok": True, "results": results})

    def _handle_admin_triage(self):
        if not self._require_admin():
            return
        obj = self._read_json(MAX_ADMIN_BODY)
        if obj is None:
            return
        now_iso = utc_now().isoformat()
        kind = str(obj.get("kind", "log"))
        with STATE_LOCK:
            if kind == "log":
                fp = SAFE_TOKEN.sub("", str(obj.get("fingerprint", "")))[:24]
                if not fp:
                    self._send_json(400, {"ok": False, "error": "missing_fingerprint"})
                    return
                triage_db = load_json(TRIAGE_PATH, {"fingerprints": {}})
                fps = triage_db.setdefault("fingerprints", {})
                cur = fps.get(fp, {})
                severity = str(obj.get("severity", cur.get("severity", "pending"))).lower()
                status = str(obj.get("status", cur.get("status", "triaging"))).lower()
                if severity not in ALLOWED_LOG_SEVERITIES or status not in ALLOWED_LOG_STATUSES:
                    self._send_json(400, {"ok": False, "error": "invalid_severity_or_status"})
                    return
                cur.update({
                    "severity": severity,
                    "status": status,
                    "reply": str(obj.get("reply", cur.get("reply", "")))[:1200],
                    "fixed_version": str(obj.get("fixed_version", cur.get("fixed_version", "")))[:32],
                    "display_title": str(obj.get("display_title", cur.get("display_title", "")))[:140],
                    "hidden": bool(obj.get("hidden", cur.get("hidden", False))),
                    "updated_at": now_iso,
                })
                if status in ("fixed", "env_or_usage", "wontfix"):
                    if not cur.get("resolved_at"):
                        cur["resolved_at"] = now_iso
                else:
                    cur.pop("resolved_at", None)
                fps[fp] = cur
                save_json(TRIAGE_PATH, triage_db)
                PUBLIC_CACHE["version"] += 1
                self._send_json(200, {"ok": True, "fingerprint": fp, "entry": cur})
            elif kind == "wish":
                wish_id = str(obj.get("id", ""))
                wishes_db = load_json(WISHES_PATH, {"items": []})
                target = next((w for w in wishes_db.get("items", []) if w.get("id") == wish_id), None)
                if not target:
                    self._send_json(404, {"ok": False, "error": "wish_not_found"})
                    return
                w_status = str(obj.get("status", target.get("status", "evaluating"))).lower()
                if w_status not in ALLOWED_WISH_STATUSES:
                    self._send_json(400, {"ok": False, "error": "invalid_wish_status"})
                    return
                target["status"] = w_status
                target["published"] = bool(obj.get("published", target.get("published", False)))
                target["reply"] = str(obj.get("reply", target.get("reply", "")))[:1200]
                target["fixed_version"] = str(obj.get("fixed_version", target.get("fixed_version", "")))[:32]
                target["updated_at"] = now_iso
                save_json(WISHES_PATH, wishes_db)
                PUBLIC_CACHE["version"] += 1
                self._send_json(200, {"ok": True, "wish": target})
            else:
                self._send_json(400, {"ok": False, "error": "invalid_kind"})


class ThreadedServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


if __name__ == "__main__":
    os.makedirs(DATA_DIR, exist_ok=True)
    os.makedirs(META_DIR, exist_ok=True)
    os.makedirs(DEBUG_DIR, exist_ok=True)
    ThreadedServer((HOST, PORT), Handler).serve_forever()
