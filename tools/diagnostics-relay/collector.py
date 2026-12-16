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
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
<meta name="color-scheme" content="light dark" />
<meta name="theme-color" content="#f5f5f7" media="(prefers-color-scheme: light)" />
<meta name="theme-color" content="#000000" media="(prefers-color-scheme: dark)" />
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; form-action 'none';" />
<link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'%3E%3Crect width='32' height='32' rx='8' fill='%231d1d1f'/%3E%3Ctext x='16' y='22' text-anchor='middle' font-family='-apple-system,sans-serif' font-size='18' font-weight='700' fill='%23ffffff'%3EB%3C/text%3E%3C/svg%3E" />
<title>Bako · 公开脱敏日志与许愿墙</title>
<style>
  *, *::before, *::after { box-sizing: border-box; }
  html { -webkit-text-size-adjust: 100%; }
  body, h1, h2, h3, p, ul, ol, pre, figure { margin: 0; }
  button, input, select { font: inherit; color: inherit; }

  :root {
    color-scheme: light dark;
    --bg: #f5f5f7;
    --surface: #ffffff;
    --surface-raised: #ffffff;
    --surface-subtle: #f2f2f7;
    --nav-bg: rgba(245, 245, 247, 0.78);
    --nav-bg-solid: rgba(245, 245, 247, 0.97);
    --ink: #1d1d1f;
    --muted: #515154;
    --dim: #68686d;
    --line: rgba(0, 0, 0, 0.08);
    --line-strong: rgba(0, 0, 0, 0.14);
    --shadow-sm: 0 1px 2px rgba(0, 0, 0, 0.04), 0 4px 16px rgba(0, 0, 0, 0.03);
    --shadow-md: 0 2px 6px rgba(0, 0, 0, 0.05), 0 12px 32px rgba(0, 0, 0, 0.05);
    --accent: #0071e3;
    --accent-soft: rgba(0, 113, 227, 0.10);
    --accent-border: rgba(0, 113, 227, 0.22);

    --p0-fg: #c92a2a; --p0-bg: rgba(201, 42, 42, 0.10); --p0-bar: #e03131;
    --p1-fg: #b45309; --p1-bg: rgba(180, 83, 9, 0.11); --p1-bar: #d97706;
    --p2-fg: #0062cc; --p2-bg: rgba(0, 113, 227, 0.10); --p2-bar: #0071e3;
    --p3-fg: #515154; --p3-bg: rgba(81, 81, 84, 0.09); --p3-bar: #86868b;

    --st-fixed-fg: #1b7f4b; --st-fixed-bg: rgba(27, 127, 75, 0.10); --st-fixed-dot: #22a06b;
    --st-fixing-fg: #0062cc; --st-fixing-bg: rgba(0, 113, 227, 0.10); --st-fixing-dot: #0071e3;
    --st-triaging-fg: #9a6700; --st-triaging-bg: rgba(154, 103, 0, 0.11); --st-triaging-dot: #d97706;
    --st-muted-fg: #515154; --st-muted-bg: rgba(81, 81, 84, 0.09); --st-muted-dot: #86868b;

    --radius-lg: 20px;
    --radius-md: 14px;
    --radius-sm: 10px;
    --font-sans: -apple-system, BlinkMacSystemFont, "SF Pro Text", "SF Pro Display", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
    --font-mono: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, monospace;
    accent-color: var(--accent);
  }

  @media (prefers-color-scheme: dark) {
    :root {
      --bg: #000000;
      --surface: #141416;
      --surface-raised: #1c1c1f;
      --surface-subtle: #1f1f23;
      --nav-bg: rgba(10, 10, 12, 0.78);
      --nav-bg-solid: rgba(16, 16, 18, 0.97);
      --ink: #f5f5f7;
      --muted: #a1a1a6;
      --dim: #94949c;
      --line: rgba(255, 255, 255, 0.09);
      --line-strong: rgba(255, 255, 255, 0.16);
      --shadow-sm: 0 1px 0 rgba(255, 255, 255, 0.04) inset, 0 8px 24px rgba(0, 0, 0, 0.35);
      --shadow-md: 0 1px 0 rgba(255, 255, 255, 0.06) inset, 0 14px 36px rgba(0, 0, 0, 0.48);
      --accent: #2997ff;
      --accent-soft: rgba(41, 151, 255, 0.15);
      --accent-border: rgba(41, 151, 255, 0.28);

      --p0-fg: #ff6b72; --p0-bg: rgba(255, 107, 114, 0.16); --p0-bar: #ff5c66;
      --p1-fg: #ffb357; --p1-bg: rgba(255, 179, 87, 0.15); --p1-bar: #ff9f2e;
      --p2-fg: #66b2ff; --p2-bg: rgba(102, 178, 255, 0.15); --p2-bar: #2997ff;
      --p3-fg: #a1a1a6; --p3-bg: rgba(161, 161, 166, 0.14); --p3-bar: #636366;

      --st-fixed-fg: #5cd697; --st-fixed-bg: rgba(92, 214, 151, 0.15); --st-fixed-dot: #34c759;
      --st-fixing-fg: #66b2ff; --st-fixing-bg: rgba(102, 178, 255, 0.15); --st-fixing-dot: #2997ff;
      --st-triaging-fg: #f5c451; --st-triaging-bg: rgba(245, 196, 81, 0.15); --st-triaging-dot: #ffd60a;
      --st-muted-fg: #a1a1a6; --st-muted-bg: rgba(161, 161, 166, 0.14); --st-muted-dot: #8e8e93;
    }
  }

  body {
    font-family: var(--font-sans);
    background: var(--bg);
    color: var(--ink);
    line-height: 1.6;
    -webkit-font-smoothing: antialiased;
    text-rendering: optimizeLegibility;
  }

  a { color: var(--accent); text-decoration: none; }
  a:hover { text-decoration: underline; }
  :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }

  .topbar {
    position: sticky;
    top: 0;
    z-index: 40;
    background: var(--nav-bg);
    backdrop-filter: saturate(180%) blur(20px);
    -webkit-backdrop-filter: saturate(180%) blur(20px);
    border-bottom: 1px solid var(--line);
  }
  @supports not ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) {
    .topbar { background: var(--nav-bg-solid); }
  }

  .topbar-inner {
    max-width: 1020px;
    margin-inline: auto;
    padding: 8px calc(20px + env(safe-area-inset-right, 0px)) 8px calc(20px + env(safe-area-inset-left, 0px));
    min-height: 54px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
  }

  .brand-link {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    color: var(--ink);
    font-weight: 650;
    font-size: 15px;
    letter-spacing: -0.015em;
  }
  .brand-link:hover { text-decoration: none; opacity: 0.85; }

  .brand-mark {
    width: 24px;
    height: 24px;
    border-radius: 7px;
    background: var(--ink);
    color: var(--bg);
    display: inline-grid;
    place-items: center;
    font-size: 13px;
    font-weight: 700;
  }

  .brand-sep { color: var(--dim); font-weight: 400; }
  .brand-sub { color: var(--muted); font-weight: 500; font-size: 14px; }

  .nav-right {
    display: flex;
    align-items: center;
    gap: 14px;
    font-size: 13px;
  }
  .nav-link { color: var(--muted); font-weight: 500; }
  .nav-link:hover { color: var(--ink); text-decoration: none; }

  .ro-pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 4px 10px;
    border-radius: 999px;
    background: var(--surface);
    border: 1px solid var(--line);
    color: var(--muted);
    font-size: 12px;
    font-weight: 500;
  }
  .ro-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--st-fixed-dot);
    flex-shrink: 0;
  }

  .container {
    max-width: 1020px;
    margin-inline: auto;
    padding: 40px calc(20px + env(safe-area-inset-right, 0px)) calc(76px + env(safe-area-inset-bottom, 0px)) calc(20px + env(safe-area-inset-left, 0px));
  }

  /* Hero */
  .hero {
    margin-bottom: 28px;
  }
  .hero-kicker {
    font-size: 12.5px;
    font-weight: 600;
    letter-spacing: 0.02em;
    color: var(--accent);
    margin-bottom: 8px;
  }
  .hero h1 {
    font-size: clamp(28px, 4.5vw, 40px);
    font-weight: 700;
    letter-spacing: -0.03em;
    line-height: 1.18;
    margin-bottom: 12px;
  }
  .hero-lead {
    max-width: 740px;
    font-size: 15.5px;
    color: var(--muted);
    line-height: 1.68;
  }
  .hero-lead strong { color: var(--ink); font-weight: 600; }

  .promises {
    display: flex;
    flex-wrap: wrap;
    gap: 10px 22px;
    margin-top: 18px;
    padding-top: 16px;
    border-top: 1px solid var(--line);
    font-size: 13px;
    color: var(--muted);
  }
  .promise-item {
    display: inline-flex;
    align-items: center;
    gap: 7px;
  }
  .promise-check {
    width: 16px;
    height: 16px;
    border-radius: 50%;
    background: var(--accent-soft);
    color: var(--accent);
    display: inline-grid;
    place-items: center;
    font-size: 10px;
    font-weight: 700;
    flex-shrink: 0;
  }

  /* Unified Bento Metrics Bar */
  .metrics {
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    box-shadow: var(--shadow-sm);
    overflow: hidden;
    margin-bottom: 28px;
  }
  .metric {
    padding: 18px 20px;
    position: relative;
  }
  .metric:not(:last-child) {
    border-inline-end: 1px solid var(--line);
  }
  .metric-val {
    font-size: 26px;
    font-weight: 700;
    letter-spacing: -0.03em;
    font-variant-numeric: tabular-nums;
    line-height: 1.2;
  }
  .metric-lbl {
    font-size: 12.5px;
    color: var(--dim);
    margin-top: 4px;
  }
  .metric-bar {
    margin-top: 10px;
    height: 4px;
    border-radius: 999px;
    background: var(--surface-subtle);
    overflow: hidden;
  }
  .metric-bar-fill {
    height: 100%;
    border-radius: inherit;
    background: var(--st-fixed-dot);
    transition: width 0.4s ease;
  }

  /* Toolbar: Segmented tabs + search + filters */
  .toolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 14px;
    flex-wrap: wrap;
    margin-bottom: 18px;
  }

  .segmented {
    display: inline-flex;
    padding: 4px;
    border-radius: 12px;
    background: var(--surface-subtle);
    border: 1px solid var(--line);
    gap: 4px;
  }
  .seg-btn {
    border: 0;
    background: transparent;
    color: var(--muted);
    padding: 7px 16px;
    border-radius: 9px;
    font-size: 13.5px;
    font-weight: 550;
    cursor: pointer;
    display: inline-flex;
    align-items: center;
    gap: 7px;
    transition: background-color 0.16s ease, color 0.16s ease, box-shadow 0.16s ease;
  }
  .seg-btn:hover:not(.active) { color: var(--ink); }
  .seg-btn.active {
    background: var(--surface-raised);
    color: var(--ink);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.10), 0 0 0 0.5px var(--line);
  }
  .seg-count {
    font-size: 11.5px;
    font-weight: 600;
    padding: 1px 7px;
    border-radius: 999px;
    background: var(--surface-subtle);
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .seg-btn.active .seg-count {
    background: var(--accent-soft);
    color: var(--accent);
  }

  .controls {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
    flex: 1 1 auto;
    justify-content: flex-end;
  }

  .search-wrap {
    position: relative;
    flex: 1 1 210px;
    max-width: 280px;
  }
  .search-icon {
    position: absolute;
    inset-inline-start: 12px;
    top: 50%;
    transform: translateY(-50%);
    color: var(--dim);
    pointer-events: none;
    width: 14px;
    height: 14px;
  }
  .search-input {
    width: 100%;
    height: 36px;
    padding: 0 12px 0 34px;
    border-radius: 10px;
    border: 1px solid var(--line);
    background: var(--surface);
    font-size: 13.5px;
    outline: none;
    transition: border-color 0.15s ease, box-shadow 0.15s ease;
  }
  .search-input::placeholder { color: var(--dim); }
  .search-input:focus {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
  }

  .filter-select {
    height: 36px;
    padding: 0 28px 0 12px;
    border-radius: 10px;
    border: 1px solid var(--line);
    background: var(--surface);
    font-size: 13px;
    color: var(--ink);
    cursor: pointer;
    -webkit-appearance: none;
    appearance: none;
    background-image: linear-gradient(45deg, transparent 50%, var(--dim) 50%), linear-gradient(135deg, var(--dim) 50%, transparent 50%);
    background-position: calc(100% - 14px) 15px, calc(100% - 9px) 15px;
    background-size: 5px 5px, 5px 5px;
    background-repeat: no-repeat;
  }
  .filter-select:hover { border-color: var(--line-strong); }

  .quick-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
    font-size: 12.5px;
    color: var(--dim);
  }
  .reset-link {
    border: 0;
    background: transparent;
    color: var(--accent);
    cursor: pointer;
    padding: 0;
    font-size: 12.5px;
    font-weight: 500;
  }
  .reset-link:hover { text-decoration: underline; }

  /* Issue & Wish Cards */
  .list {
    display: flex;
    flex-direction: column;
    gap: 14px;
  }

  .card {
    position: relative;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    padding: 20px 22px 18px 25px;
    box-shadow: var(--shadow-sm);
    transition: border-color 0.18s ease, box-shadow 0.18s ease;
    overflow: hidden;
  }
  .card::before {
    content: "";
    position: absolute;
    inset-block: 0;
    inset-inline-start: 0;
    width: 3.5px;
    background: var(--card-bar, var(--p3-bar));
  }
  .card:hover {
    border-color: var(--line-strong);
    box-shadow: var(--shadow-md);
  }
  .card.sev-bar-p0 { --card-bar: var(--p0-bar); }
  .card.sev-bar-p1 { --card-bar: var(--p1-bar); }
  .card.sev-bar-p2 { --card-bar: var(--p2-bar); }
  .card.sev-bar-p3, .card.sev-bar-env, .card.sev-bar-pending { --card-bar: var(--p3-bar); }
  .card.wish-card { --card-bar: var(--accent); }

  .card-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    flex-wrap: wrap;
    margin-bottom: 10px;
  }
  .badges {
    display: flex;
    align-items: center;
    gap: 7px;
    flex-wrap: wrap;
  }

  .badge {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    font-size: 11.5px;
    font-weight: 600;
    padding: 3px 9px;
    border-radius: 999px;
    line-height: 1.4;
    letter-spacing: 0.005em;
  }
  .badge-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: currentColor;
    flex-shrink: 0;
  }

  .sev-p0 { background: var(--p0-bg); color: var(--p0-fg); }
  .sev-p1 { background: var(--p1-bg); color: var(--p1-fg); }
  .sev-p2 { background: var(--p2-bg); color: var(--p2-fg); }
  .sev-p3, .sev-env, .sev-pending { background: var(--p3-bg); color: var(--p3-fg); }

  .st-fixed, .st-shipped { background: var(--st-fixed-bg); color: var(--st-fixed-fg); }
  .st-fixing, .st-planned { background: var(--st-fixing-bg); color: var(--st-fixing-fg); }
  .st-triaging, .st-evaluating { background: var(--st-triaging-bg); color: var(--st-triaging-fg); }
  .st-env_or_usage, .st-wontfix, .st-declined, .st-received { background: var(--st-muted-bg); color: var(--st-muted-fg); }
  .cat-badge { background: transparent; border: 1px solid var(--line); color: var(--muted); font-weight: 500; }
  .ver-badge { background: var(--accent-soft); color: var(--accent); border: 1px solid var(--accent-border); }

  .card-id {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    font-size: 12px;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .fp-code {
    font-family: var(--font-mono);
    font-size: 11.5px;
    padding: 2px 7px;
    border-radius: 6px;
    background: var(--surface-subtle);
    color: var(--muted);
  }

  .card-title {
    font-size: 16.5px;
    font-weight: 650;
    letter-spacing: -0.015em;
    line-height: 1.42;
    color: var(--ink);
    word-break: break-word;
  }

  .meta-row {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px 14px;
    margin-top: 8px;
    font-size: 12.5px;
    color: var(--dim);
  }
  .device-chips {
    display: inline-flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px;
  }
  .dev-chip {
    font-size: 11.5px;
    color: var(--muted);
    background: var(--surface-subtle);
    padding: 2px 8px;
    border-radius: 6px;
    font-variant-numeric: tabular-nums;
  }

  /* Developer reply block */
  .reply {
    margin-top: 14px;
    padding: 12px 15px;
    border-radius: var(--radius-md);
    background: var(--surface-subtle);
    border-inline-start: 2.5px solid var(--accent);
    font-size: 13.5px;
    line-height: 1.65;
    color: var(--ink);
  }
  .reply-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 4px;
  }
  .reply-lbl {
    font-size: 11.5px;
    font-weight: 650;
    color: var(--accent);
    letter-spacing: 0.01em;
  }
  .reply-time {
    font-size: 11px;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }

  /* Native details disclosure with smooth modern animation */
  .samples-wrap {
    margin-top: 14px;
    padding-top: 12px;
    border-top: 1px solid var(--line);
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  details.sample-item {
    border: 1px solid var(--line);
    border-radius: var(--radius-sm);
    background: var(--surface-raised);
    overflow: hidden;
  }
  details.sample-item[open] {
    border-color: var(--line-strong);
  }
  details.sample-item > summary {
    list-style: none;
    cursor: pointer;
    padding: 10px 13px;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px 9px;
    font-size: 12.5px;
    color: var(--muted);
    user-select: none;
    transition: background-color 0.14s ease, color 0.14s ease;
  }
  details.sample-item > summary::-webkit-details-marker { display: none; }
  details.sample-item > summary:hover {
    background: var(--surface-subtle);
    color: var(--ink);
  }
  details.sample-item > summary::before {
    content: "";
    width: 6px;
    height: 6px;
    border-inline-end: 1.6px solid currentColor;
    border-block-end: 1.6px solid currentColor;
    transform: rotate(-45deg);
    flex-shrink: 0;
    margin-inline-start: 2px;
    transition: transform 0.18s ease;
  }
  details.sample-item[open] > summary::before {
    transform: rotate(45deg);
  }
  .smp-main { font-weight: 550; color: var(--ink); }
  .smp-sub { color: var(--dim); margin-inline-start: auto; font-size: 11.5px; font-variant-numeric: tabular-nums; }

  details.sample-item::details-content {
    interpolate-size: allow-keywords;
    overflow: clip;
    contain: layout;
  }
  details.sample-item:not([open])::details-content {
    block-size: 0;
  }
  @media (prefers-reduced-motion: no-preference) {
    details.sample-item::details-content {
      transition: block-size 0.24s ease, content-visibility 0.24s ease;
      transition-behavior: allow-discrete;
    }
  }

  .sample-body {
    padding: 12px 14px 14px;
    border-top: 1px solid var(--line);
    background: var(--surface-subtle);
  }
  .kv-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 8px 14px;
    margin-bottom: 12px;
    padding: 10px 12px;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 8px;
    font-size: 12px;
  }
  .kv-k { color: var(--dim); font-size: 11px; }
  .kv-v { color: var(--ink); font-weight: 550; font-family: var(--font-mono); font-size: 11.5px; word-break: break-all; }

  .raw-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 6px;
    font-size: 11.5px;
    color: var(--dim);
  }
  .copy-btn {
    border: 1px solid var(--line);
    background: var(--surface);
    color: var(--muted);
    padding: 3px 10px;
    border-radius: 7px;
    font-size: 11.5px;
    font-weight: 500;
    cursor: pointer;
    transition: border-color 0.14s ease, color 0.14s ease;
  }
  .copy-btn:hover { border-color: var(--line-strong); color: var(--ink); }

  pre.raw-json {
    padding: 12px 14px;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 10px;
    overflow-x: auto;
    max-height: 420px;
    font-size: 11.5px;
    line-height: 1.55;
    color: var(--muted);
    font-family: var(--font-mono);
    white-space: pre-wrap;
    word-break: break-word;
  }

  /* Wish Guide & Empty */
  .callout {
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    padding: 18px 22px;
    margin-bottom: 16px;
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 16px;
    flex-wrap: wrap;
    box-shadow: var(--shadow-sm);
  }
  .callout-title { font-size: 14.5px; font-weight: 650; margin-bottom: 4px; }
  .callout-desc { font-size: 13.5px; color: var(--muted); max-width: 700px; }

  .wish-detail {
    margin-top: 8px;
    font-size: 14px;
    color: var(--muted);
    white-space: pre-wrap;
    line-height: 1.65;
  }

  .empty {
    text-align: center;
    padding: 52px 24px;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    color: var(--muted);
    box-shadow: var(--shadow-sm);
  }
  .empty-title { font-size: 15px; font-weight: 600; color: var(--ink); margin-bottom: 6px; }
  .empty-sub { font-size: 13.5px; color: var(--dim); max-width: 440px; margin-inline: auto; }

  .skeleton {
    height: 118px;
    border-radius: var(--radius-lg);
    background: var(--surface);
    border: 1px solid var(--line);
    opacity: 0.65;
  }

  footer {
    margin-top: 44px;
    padding-top: 22px;
    border-top: 1px solid var(--line);
    font-size: 12.5px;
    color: var(--dim);
    display: flex;
    flex-direction: column;
    gap: 6px;
  }
  .footer-row {
    display: flex;
    justify-content: space-between;
    align-items: center;
    flex-wrap: wrap;
    gap: 8px 18px;
  }

  @media (max-width: 760px) {
    .container { padding: 26px calc(14px + env(safe-area-inset-right, 0px)) calc(56px + env(safe-area-inset-bottom, 0px)) calc(14px + env(safe-area-inset-left, 0px)); }
    .metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
    .metric:not(:last-child) { border-inline-end: 0; }
    .metric { border-bottom: 1px solid var(--line); padding: 14px 16px; }
    .metric:nth-child(odd) { border-inline-end: 1px solid var(--line); }
    .metric:last-child { grid-column: 1 / -1; border-inline-end: 0; border-bottom: 0; }
    .toolbar { align-items: stretch; }
    .segmented { width: 100%; }
    .seg-btn { flex: 1; justify-content: center; }
    .controls { justify-content: stretch; }
    .search-wrap { max-width: none; flex: 1 1 100%; }
    .filter-select { flex: 1 1 calc(50% - 5px); }
    .card { padding: 16px 16px 15px 19px; }
    .smp-sub { display: none; }
    .ro-pill { display: none; }
  }
  @media (max-width: 480px) {
    .brand-sep, .brand-sub { display: none; }
  }

  @media (forced-colors: active) {
    .card, .metrics, .badge, .reply, details.sample-item { border: 1px solid CanvasText; }
    .card::before { forced-color-adjust: none; background: Highlight; }
    .seg-btn.active { outline: 2px solid Highlight; }
  }

  .hidden { display: none !important; }
</style>
</head>
<body>
<header class="topbar">
  <div class="topbar-inner">
    <a class="brand-link" href="https://bako.run" rel="noopener">
      <span class="brand-mark" aria-hidden="true">B</span>
      <span>Bako</span>
      <span class="brand-sep">/</span>
      <span class="brand-sub">公开日志与许愿墙</span>
    </a>
    <nav class="nav-right" aria-label="站点导航">
      <a class="nav-link" href="https://bako.run" rel="noopener">官网</a>
      <a class="nav-link" href="https://github.com/Tiggy-Chan/bako" target="_blank" rel="noopener">GitHub</a>
      <span class="ro-pill"><span class="ro-dot" aria-hidden="true"></span>仅 App 内提交 · 只读公示</span>
    </nav>
  </div>
</header>

<main class="container">
  <section class="hero">
    <div class="hero-kicker">PUBLIC TRANSPARENCY HUB</div>
    <h1>脱敏诊断日志与社区许愿墙</h1>
    <p class="hero-lead">
      <strong>诚挚感谢每一位让 Bako 变得更好的朋友。</strong>
      端侧本地 AI 面对成百上千种芯片、内存与系统驱动组合，每一份自愿上传的脱敏诊断日志与每一条真诚许愿，都在直接推动真机问题的定位与版本迭代。
    </p>
    <div class="promises">
      <span class="promise-item"><span class="promise-check" aria-hidden="true">✓</span>原样展示脱敏后的日志样本，绝不含聊天内容、密钥或序列号</span>
      <span class="promise-item"><span class="promise-check" aria-hidden="true">✓</span>逐条分级并公开开发者答复</span>
      <span class="promise-item"><span class="promise-check" aria-hidden="true">✓</span>可在 Bako App「设置 → 我的反馈与许愿进度」精准同步个人状态</span>
    </div>
  </section>

  <section class="metrics" id="metrics" aria-label="统计概览">
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">已收录脱敏日志</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">当前公示问题</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">覆盖真机机型</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">已修复 / 跟进中</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">已公开许愿</div></div>
  </section>

  <div class="toolbar">
    <div class="segmented" role="tablist" aria-label="视图切换">
      <button type="button" class="seg-btn active" role="tab" aria-selected="true" data-tab="logs">
        <span>诊断日志公示</span>
        <span class="seg-count" id="tab-logs-count">0</span>
      </button>
      <button type="button" class="seg-btn" role="tab" aria-selected="false" data-tab="wishes">
        <span>许愿墙</span>
        <span class="seg-count" id="tab-wishes-count">0</span>
      </button>
    </div>

    <div class="controls" id="logs-controls">
      <div class="search-wrap">
        <svg class="search-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true">
          <circle cx="7" cy="7" r="4.8"></circle>
          <path d="M10.8 10.8L14 14" stroke-linecap="round"></path>
        </svg>
        <input type="search" id="search-input" class="search-input" placeholder="搜索机型、报错关键词或指纹…" aria-label="搜索日志" />
      </div>
      <select id="sev-select" class="filter-select" aria-label="按严重程度筛选">
        <option value="all">全部等级</option>
        <option value="p0">P0 紧急</option>
        <option value="p1">P1 高</option>
        <option value="p2">P2 中</option>
        <option value="p3">P3 低</option>
        <option value="env">环境 / 用法</option>
        <option value="pending">待分级</option>
      </select>
      <select id="st-select" class="filter-select" aria-label="按处理状态筛选">
        <option value="all">全部状态</option>
        <option value="fixed">已修复</option>
        <option value="fixing">修复中</option>
        <option value="triaging">排查中</option>
        <option value="env_or_usage">使用 / 环境问题</option>
        <option value="received">已收录</option>
        <option value="wontfix">暂不处理</option>
      </select>
    </div>
  </div>

  <section id="logs-panel" role="tabpanel">
    <div class="quick-bar">
      <span id="result-summary">正在加载公示记录…</span>
      <button type="button" id="reset-filters" class="reset-link hidden">重置筛选</button>
    </div>
    <div class="list" id="logs-list">
      <div class="skeleton"></div>
      <div class="skeleton"></div>
    </div>
  </section>

  <section id="wishes-panel" role="tabpanel" class="hidden">
    <div class="callout">
      <div>
        <div class="callout-title">如何向 Bako 许愿？</div>
        <div class="callout-desc">
          为防止脚本刷屏，本页面仅作只读展示。请打开手机上的 <strong>Bako App → 设置 → 反馈与许愿</strong> 提交想法；每条许愿都会先经开发者筛选评估，无论采纳与否，都会通过私有回执同步答复到你的 App。
        </div>
      </div>
    </div>
    <div class="list" id="wishes-list"></div>
  </section>

  <footer>
    <div class="footer-row">
      <span id="footer-policy">正在读取留存与归档策略…</span>
      <span id="footer-updated"></span>
    </div>
    <div>本页静态只读 · 正式版日志上传后实时同步，许愿经审核后公开 · 过期记录自动转入离线永久归档</div>
  </footer>
</main>

<script>
const SEV_LABELS = { p0: "P0 紧急", p1: "P1 高", p2: "P2 中", p3: "P3 低", env: "环境/用法", pending: "待分级" };
const ST_LABELS = {
  fixed: "已修复", fixing: "修复中", triaging: "排查中", env_or_usage: "使用/环境说明", wontfix: "暂不处理", received: "已收录",
  evaluating: "评估中", planned: "已采纳", shipped: "已上线", declined: "暂不计划"
};
const CAT_LABELS = {
  chat: "本地对话", llm: "本地对话", image: "图像生成", enhance: "图像增强", music: "音乐生成",
  video: "视频生成", speech: "语音", transcribe: "转写", decision: "决策", kb: "知识库",
  download: "模型下载", runtime: "运行时", crash: "崩溃", feature: "功能建议", ux: "体验优化", model: "模型支持"
};

let DATA = null;
let activeTab = "logs";
let sevFilter = "all";
let stFilter = "all";
let searchQuery = "";

function esc(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}
function safeSev(v) { return Object.prototype.hasOwnProperty.call(SEV_LABELS, v) ? v : "pending"; }
function safeSt(v) { return Object.prototype.hasOwnProperty.call(ST_LABELS, v) ? v : "received"; }

function fmtDate(iso) {
  if (!iso) return "";
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString("zh-CN", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  } catch { return iso; }
}

function fmtFullDate(iso) {
  if (!iso) return "";
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString("zh-CN", { year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", hour12: false });
  } catch { return iso; }
}

function renderMetrics() {
  const s = DATA.stats || {};
  const issues = Array.isArray(DATA.issues) ? DATA.issues : [];
  const totalIssues = Math.max(1, Number(s.active_issues) || issues.length || 0);
  const resolvedCount = issues.filter(i => i.status === "fixed" || i.status === "env_or_usage" || i.status === "wontfix").length;
  const pct = issues.length ? Math.min(100, Math.max(0, Math.round((resolvedCount / totalIssues) * 100))) : 0;

  document.getElementById("tab-logs-count").textContent = s.active_issues ?? 0;
  document.getElementById("tab-wishes-count").textContent = s.public_wishes ?? 0;

  document.getElementById("metrics").innerHTML = `
    <div class="metric">
      <div class="metric-val">${esc(s.total_logs ?? 0)}</div>
      <div class="metric-lbl">已收录脱敏日志</div>
    </div>
    <div class="metric">
      <div class="metric-val">${esc(s.active_issues ?? 0)}</div>
      <div class="metric-lbl">当前公示问题</div>
    </div>
    <div class="metric">
      <div class="metric-val">${esc(s.unique_devices ?? 0)}</div>
      <div class="metric-lbl">覆盖真机机型</div>
    </div>
    <div class="metric">
      <div class="metric-val">${esc(resolvedCount)} <span style="font-size:15px;font-weight:500;color:var(--dim)">/ ${esc(s.active_issues ?? 0)}</span></div>
      <div class="metric-lbl">已闭环（含修复 ${esc(s.fixed_issues ?? 0)} · 跟进 ${esc(s.in_progress_issues ?? 0)} · ${pct}%）</div>
      <div class="metric-bar"><div class="metric-bar-fill" style="width:${pct}%"></div></div>
    </div>
    <div class="metric">
      <div class="metric-val">${esc(s.public_wishes ?? 0)}</div>
      <div class="metric-lbl">已公开许愿</div>
    </div>
  `;
}

function renderSamples(samples) {
  if (!samples || !samples.length) return "";
  return `<div class="samples-wrap">` + samples.map((smp, idx) => {
    const rawJson = JSON.stringify(smp, null, 2);
    const ramStr = smp.total_ram_mb ? `${(smp.total_ram_mb / 1024).toFixed(1)} GB（可用 ${Math.round((smp.avail_ram_mb || 0) / 1024 * 10) / 10} GB）` : "未知";
    const accels = [smp.hexagon_available ? "Hexagon" : "", smp.vulkan_available ? "Vulkan" : "", smp.opencl_available ? "OpenCL" : ""].filter(Boolean).join(" / ") || "CPU";
    return `<details class="sample-item">
      <summary>
        <span class="smp-main">原样脱敏日志 #${idx + 1}</span>
        <span>${esc(smp.device || "Android")} · v${esc(smp.app_version || "?")} · ${esc(smp.trigger || "manual")}</span>
        <span class="smp-sub">${esc(fmtDate(smp.received_at))}</span>
      </summary>
      <div class="sample-body">
        <div class="kv-grid">
          <div><div class="kv-k">机型 / 系统</div><div class="kv-v">${esc(smp.device || "-")} · Android ${esc(smp.android_release || smp.android_sdk || "-")}</div></div>
          <div><div class="kv-k">芯片平台</div><div class="kv-v">${esc(smp.soc_model || "-")}</div></div>
          <div><div class="kv-k">内存状态</div><div class="kv-v">${esc(ramStr)}</div></div>
          <div><div class="kv-k">推理后端 / 能力</div><div class="kv-v">${esc(smp.active_backend || "-")} (${esc(accels)})</div></div>
        </div>
        <div class="raw-bar">
          <span>原样脱敏 JSON（服务端保存原文，未做任何删改）</span>
          <button type="button" class="copy-btn" data-copy-json="1">复制 JSON</button>
        </div>
        <pre class="raw-json">${esc(rawJson)}</pre>
      </div>
    </details>`;
  }).join("") + `</div>`;
}

function renderLogs() {
  const all = Array.isArray(DATA.issues) ? DATA.issues : [];
  const q = searchQuery.trim().toLowerCase();
  const list = all.filter(i => {
    if (sevFilter !== "all" && i.severity !== sevFilter) return false;
    if (stFilter !== "all" && i.status !== stFilter) return false;
    if (q) {
      const hay = [
        i.fingerprint, i.title, i.error, i.reply, i.category,
        ...(i.devices || []).map(d => d.name)
      ].join(" ").toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });

  const filtered = sevFilter !== "all" || stFilter !== "all" || q.length > 0;
  document.getElementById("reset-filters").classList.toggle("hidden", !filtered);
  document.getElementById("result-summary").textContent = filtered
    ? `筛选出 ${list.length} / ${all.length} 项公示问题`
    : `共 ${all.length} 项公示问题，按严重程度与上报频次排序`;

  const el = document.getElementById("logs-list");
  if (!list.length) {
    el.innerHTML = filtered
      ? `<div class="empty"><div class="empty-title">当前筛选条件下暂无记录</div><div class="empty-sub">可以尝试清空搜索词或切换等级与状态筛选。</div></div>`
      : `<div class="empty"><div class="empty-title">当前暂无公示日志</div><div class="empty-sub">有新的脱敏诊断日志上传后会实时展示在这里。</div></div>`;
    return;
  }

  el.innerHTML = list.map(i => {
    const sevKey = safeSev(i.severity);
    const stKey = safeSt(i.status);
    const verHtml = i.fixed_version ? `<span class="badge ver-badge">修复版本 ${esc(i.fixed_version)}</span>` : "";
    const catLabel = CAT_LABELS[i.category] || i.category || "运行时";
    const topDevs = (i.devices || []).slice(0, 3);
    const extraDevCount = Math.max(0, (i.device_count || 0) - topDevs.length);
    const devChips = topDevs.map(d => `<span class="dev-chip">${esc(d.name)} ×${esc(d.count)}</span>`).join("")
      + (extraDevCount > 0 ? `<span class="dev-chip">+${extraDevCount} 款机型</span>` : "");

    const replyHtml = i.reply ? `<div class="reply">
      <div class="reply-head">
        <span class="reply-lbl">开发者答复与排查进展</span>
        ${i.updated_at ? `<span class="reply-time">更新于 ${esc(fmtDate(i.updated_at))}</span>` : ""}
      </div>
      <div>${esc(i.reply)}</div>
    </div>` : "";

    return `<article class="card sev-bar-${sevKey}">
      <div class="card-top">
        <div class="badges">
          <span class="badge sev-${sevKey}">${esc(SEV_LABELS[sevKey])}</span>
          <span class="badge st-${stKey}"><span class="badge-dot" aria-hidden="true"></span>${esc(ST_LABELS[stKey])}</span>
          <span class="badge cat-badge">${esc(catLabel)}</span>
          ${verHtml}
        </div>
        <div class="card-id">
          <span>${esc(i.count)} 次上报 · ${esc(i.device_count)} 台机型</span>
          <span class="fp-code">#${esc(i.fingerprint)}</span>
        </div>
      </div>
      <h2 class="card-title">${esc(i.title)}</h2>
      <div class="meta-row">
        <div class="device-chips">${devChips}</div>
        <span>最近上报 ${esc(fmtDate(i.last_seen))}</span>
        <span>公示剩余约 ${esc(i.remaining_public_days)} 天</span>
      </div>
      ${replyHtml}
      ${renderSamples(i.samples)}
    </article>`;
  }).join("");
}

function renderWishes() {
  const list = Array.isArray(DATA.wishes) ? DATA.wishes : [];
  const el = document.getElementById("wishes-list");
  if (!list.length) {
    el.innerHTML = `<div class="empty">
      <div class="empty-title">许愿墙已就绪，等待首批社区愿望</div>
      <div class="empty-sub">打开真机 Bako App →「设置 → 反馈与许愿」即可提交想法；筛选审核后会在此公开进度并同步至你的 App。</div>
    </div>`;
    return;
  }
  el.innerHTML = list.map(w => {
    const stKey = safeSt(w.status);
    const verHtml = w.fixed_version ? `<span class="badge ver-badge">目标版本 ${esc(w.fixed_version)}</span>` : "";
    const catLabel = CAT_LABELS[w.category] || w.category || "功能建议";
    const replyHtml = w.reply ? `<div class="reply">
      <div class="reply-head">
        <span class="reply-lbl">开发者回应</span>
        ${w.updated_at ? `<span class="reply-time">更新于 ${esc(fmtDate(w.updated_at))}</span>` : ""}
      </div>
      <div>${esc(w.reply)}</div>
    </div>` : "";
    return `<article class="card wish-card">
      <div class="card-top">
        <div class="badges">
          <span class="badge st-${stKey}"><span class="badge-dot" aria-hidden="true"></span>${esc(ST_LABELS[stKey])}</span>
          <span class="badge cat-badge">${esc(catLabel)}</span>
          ${verHtml}
        </div>
        <div class="card-id">
          <span>${esc(fmtDate(w.created_at))}</span>
          <span class="fp-code">#${esc(w.id)}</span>
        </div>
      </div>
      <h2 class="card-title">${esc(w.title)}</h2>
      ${w.detail ? `<p class="wish-detail">${esc(w.detail)}</p>` : ""}
      ${replyHtml}
    </article>`;
  }).join("");
}

function fallbackCopyText(text) {
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.setAttribute("readonly", "");
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try { ok = document.execCommand("copy"); } catch {}
  document.body.removeChild(ta);
  return ok;
}

function flashCopyBtn(btn, label) {
  clearTimeout(btn._copyTimer);
  btn.textContent = label;
  btn._copyTimer = setTimeout(() => { btn.textContent = "复制 JSON"; }, 1400);
}

document.addEventListener("click", e => {
  const copyBtn = e.target.closest("[data-copy-json]");
  if (copyBtn) {
    const pre = copyBtn.closest(".sample-body")?.querySelector("pre.raw-json");
    const txt = pre ? (pre.textContent || "") : "";
    if (!txt) return;
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(txt).then(
        () => flashCopyBtn(copyBtn, "已复制"),
        () => flashCopyBtn(copyBtn, fallbackCopyText(txt) ? "已复制" : "请手动复制")
      );
    } else {
      flashCopyBtn(copyBtn, fallbackCopyText(txt) ? "已复制" : "请手动复制");
    }
    return;
  }
  const tabBtn = e.target.closest("[data-tab]");
  if (tabBtn) {
    activeTab = tabBtn.dataset.tab;
    document.querySelectorAll("[data-tab]").forEach(b => {
      const on = b.dataset.tab === activeTab;
      b.classList.toggle("active", on);
      b.setAttribute("aria-selected", on ? "true" : "false");
    });
    document.getElementById("logs-panel").classList.toggle("hidden", activeTab !== "logs");
    document.getElementById("wishes-panel").classList.toggle("hidden", activeTab !== "wishes");
    document.getElementById("logs-controls").classList.toggle("hidden", activeTab !== "logs");
  }
});

document.getElementById("sev-select").addEventListener("change", e => { sevFilter = e.target.value; if (DATA) renderLogs(); });
document.getElementById("st-select").addEventListener("change", e => { stFilter = e.target.value; if (DATA) renderLogs(); });
document.getElementById("search-input").addEventListener("input", e => { searchQuery = e.target.value; if (DATA) renderLogs(); });
document.getElementById("reset-filters").addEventListener("click", () => {
  sevFilter = "all"; stFilter = "all"; searchQuery = "";
  document.getElementById("sev-select").value = "all";
  document.getElementById("st-select").value = "all";
  document.getElementById("search-input").value = "";
  if (DATA) renderLogs();
});

fetch("/v1/public").then(r => {
  if (!r.ok) throw new Error("http_" + r.status);
  return r.json();
}).then(d => {
  DATA = d || {};
  renderMetrics();
  renderLogs();
  renderWishes();
  const p = (d && d.policy) || {};
  document.getElementById("footer-policy").textContent =
    `公示留存策略：未关闭问题 ${p.open_public_days ?? 60} 天，已解决/已答复记录 ${p.resolved_public_days ?? 30} 天后自动归档；App 状态回执留存 ${p.receipt_retention_days ?? 180} 天。`;
  document.getElementById("footer-updated").textContent = `同步时间 ${fmtFullDate(d && d.generated_at)}`;
}).catch(() => {
  document.getElementById("result-summary").textContent = "加载失败";
  document.getElementById("logs-list").innerHTML = `<div class="empty">
    <div class="empty-title">暂时无法加载公示数据</div>
    <div class="empty-sub">请稍后刷新页面重试。</div>
  </div>`;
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
        if content_type.startswith("text/html"):
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none';",
            )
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
