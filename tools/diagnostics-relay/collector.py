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
<meta name="theme-color" content="#f6f7f9" media="(prefers-color-scheme: light)" />
<meta name="theme-color" content="#08090c" media="(prefers-color-scheme: dark)" />
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; form-action 'none';" />
<link rel="icon" type="image/svg+xml" href="/assets/logo-mark.svg" />
<title>Bako · 公开脱敏日志与许愿墙</title>
<style>
  *, *::before, *::after { box-sizing: border-box; }
  html { -webkit-text-size-adjust: 100%; }
  body, h1, h2, h3, p, ul, ol, pre, figure { margin: 0; }
  button, input, select { font: inherit; color: inherit; }
  img { display: block; max-width: 100%; height: auto; }

  :root {
    color-scheme: light dark;
    --bg: #f6f7f9;
    --bg-grid: rgba(15, 23, 42, 0.045);
    --bg-glow: radial-gradient(60% 40% at 50% 0%, rgba(46, 100, 220, 0.09) 0%, rgba(46, 100, 220, 0) 72%);
    --surface: #ffffff;
    --surface-raised: #ffffff;
    --surface-subtle: #f1f3f7;
    --nav-bg: rgba(246, 247, 249, 0.78);
    --nav-bg-solid: rgba(246, 247, 249, 0.97);
    --ink: #111318;
    --muted: #4b5260;
    --dim: #646c7a;
    --line: rgba(15, 23, 42, 0.085);
    --line-strong: rgba(15, 23, 42, 0.16);
    --shadow-sm: 0 1px 2px rgba(15, 23, 42, 0.04), 0 6px 20px rgba(15, 23, 42, 0.04);
    --shadow-md: 0 2px 6px rgba(15, 23, 42, 0.05), 0 16px 38px rgba(15, 23, 42, 0.07);
    --accent: #2e64dc;
    --accent-soft: rgba(46, 100, 220, 0.10);
    --accent-border: rgba(46, 100, 220, 0.24);

    --p0-fg: #c92a2a; --p0-bg: rgba(201, 42, 42, 0.10); --p0-bar: #e03131;
    --p1-fg: #b45309; --p1-bg: rgba(180, 83, 9, 0.11); --p1-bar: #d97706;
    --p2-fg: #0062cc; --p2-bg: rgba(46, 100, 220, 0.10); --p2-bar: #2e64dc;
    --p3-fg: #4b5260; --p3-bg: rgba(75, 82, 96, 0.09); --p3-bar: #868e9c;

    --st-fixed-fg: #1b7f4b; --st-fixed-bg: rgba(27, 127, 75, 0.10); --st-fixed-dot: #22a06b;
    --st-fixing-fg: #0062cc; --st-fixing-bg: rgba(46, 100, 220, 0.10); --st-fixing-dot: #2e64dc;
    --st-triaging-fg: #9a6700; --st-triaging-bg: rgba(154, 103, 0, 0.11); --st-triaging-dot: #d97706;
    --st-muted-fg: #4b5260; --st-muted-bg: rgba(75, 82, 96, 0.09); --st-muted-dot: #868e9c;

    --jk: #1d57c5; --js: #1c7448; --jn: #a95a07; --jb: #7c3aed; --jred-bg: rgba(46, 100, 220, 0.12); --jred-fg: #1d57c5;

    --radius-xl: 24px;
    --radius-lg: 18px;
    --radius-md: 13px;
    --radius-sm: 10px;
    --font-sans: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
    --font-mono: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, monospace;
    accent-color: var(--accent);
  }

  :root[data-theme="dark"] {
    color-scheme: dark;
    --bg: #08090c;
    --bg-grid: rgba(255, 255, 255, 0.045);
    --bg-glow: radial-gradient(62% 40% at 50% 0%, rgba(72, 128, 245, 0.16) 0%, rgba(72, 128, 245, 0) 72%);
    --surface: #111319;
    --surface-raised: #171a22;
    --surface-subtle: #1b1f29;
    --nav-bg: rgba(8, 9, 12, 0.76);
    --nav-bg-solid: rgba(12, 14, 19, 0.97);
    --ink: #f3f5f9;
    --muted: #a2aab8;
    --dim: #8f98a8;
    --line: rgba(255, 255, 255, 0.09);
    --line-strong: rgba(255, 255, 255, 0.18);
    --shadow-sm: 0 1px 0 rgba(255, 255, 255, 0.05) inset, 0 10px 26px rgba(0, 0, 0, 0.40);
    --shadow-md: 0 1px 0 rgba(255, 255, 255, 0.07) inset, 0 18px 44px rgba(0, 0, 0, 0.56);
    --accent: #5c94ff;
    --accent-soft: rgba(92, 148, 255, 0.14);
    --accent-border: rgba(92, 148, 255, 0.30);

    --p0-fg: #ff6b72; --p0-bg: rgba(255, 107, 114, 0.16); --p0-bar: #ff5c66;
    --p1-fg: #ffb357; --p1-bg: rgba(255, 179, 87, 0.15); --p1-bar: #ff9f2e;
    --p2-fg: #75b4ff; --p2-bg: rgba(117, 180, 255, 0.15); --p2-bar: #5c94ff;
    --p3-fg: #a2aab8; --p3-bg: rgba(162, 170, 184, 0.14); --p3-bar: #636b7a;

    --st-fixed-fg: #5cd697; --st-fixed-bg: rgba(92, 214, 151, 0.15); --st-fixed-dot: #34c759;
    --st-fixing-fg: #75b4ff; --st-fixing-bg: rgba(117, 180, 255, 0.15); --st-fixing-dot: #5c94ff;
    --st-triaging-fg: #f5c451; --st-triaging-bg: rgba(245, 196, 81, 0.15); --st-triaging-dot: #ffd60a;
    --st-muted-fg: #a2aab8; --st-muted-bg: rgba(162, 170, 184, 0.14); --st-muted-dot: #8e96a5;

    --jk: #7db4ff; --js: #7ee2b8; --jn: #f4c97a; --jb: #c4a1ff; --jred-bg: rgba(92, 148, 255, 0.22); --jred-fg: #a8cbff;
  }

  @media (prefers-color-scheme: dark) {
    :root:not([data-theme="light"]) {
      color-scheme: dark;
      --bg: #08090c;
      --bg-grid: rgba(255, 255, 255, 0.045);
      --bg-glow: radial-gradient(62% 40% at 50% 0%, rgba(72, 128, 245, 0.16) 0%, rgba(72, 128, 245, 0) 72%);
      --surface: #111319;
      --surface-raised: #171a22;
      --surface-subtle: #1b1f29;
      --nav-bg: rgba(8, 9, 12, 0.76);
      --nav-bg-solid: rgba(12, 14, 19, 0.97);
      --ink: #f3f5f9;
      --muted: #a2aab8;
      --dim: #8f98a8;
      --line: rgba(255, 255, 255, 0.09);
      --line-strong: rgba(255, 255, 255, 0.18);
      --shadow-sm: 0 1px 0 rgba(255, 255, 255, 0.05) inset, 0 10px 26px rgba(0, 0, 0, 0.40);
      --shadow-md: 0 1px 0 rgba(255, 255, 255, 0.07) inset, 0 18px 44px rgba(0, 0, 0, 0.56);
      --accent: #5c94ff;
      --accent-soft: rgba(92, 148, 255, 0.14);
      --accent-border: rgba(92, 148, 255, 0.30);

      --p0-fg: #ff6b72; --p0-bg: rgba(255, 107, 114, 0.16); --p0-bar: #ff5c66;
      --p1-fg: #ffb357; --p1-bg: rgba(255, 179, 87, 0.15); --p1-bar: #ff9f2e;
      --p2-fg: #75b4ff; --p2-bg: rgba(117, 180, 255, 0.15); --p2-bar: #5c94ff;
      --p3-fg: #a2aab8; --p3-bg: rgba(162, 170, 184, 0.14); --p3-bar: #636b7a;

      --st-fixed-fg: #5cd697; --st-fixed-bg: rgba(92, 214, 151, 0.15); --st-fixed-dot: #34c759;
      --st-fixing-fg: #75b4ff; --st-fixing-bg: rgba(117, 180, 255, 0.15); --st-fixing-dot: #5c94ff;
      --st-triaging-fg: #f5c451; --st-triaging-bg: rgba(245, 196, 81, 0.15); --st-triaging-dot: #ffd60a;
      --st-muted-fg: #a2aab8; --st-muted-bg: rgba(162, 170, 184, 0.14); --st-muted-dot: #8e96a5;

      --jk: #7db4ff; --js: #7ee2b8; --jn: #f4c97a; --jb: #c4a1ff; --jred-bg: rgba(92, 148, 255, 0.22); --jred-fg: #a8cbff;
    }
  }

  body {
    font-family: var(--font-sans);
    background-color: var(--bg);
    background-image: var(--bg-glow), radial-gradient(var(--bg-grid) 1px, transparent 1px);
    background-size: 100% 620px, 24px 24px;
    background-repeat: no-repeat, repeat;
    color: var(--ink);
    line-height: 1.6;
    -webkit-font-smoothing: antialiased;
    text-rendering: optimizeLegibility;
  }

  a { color: var(--accent); text-decoration: none; }
  a:hover { text-decoration: underline; }
  :focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; border-radius: 6px; }

  /* Sticky Glass Topbar */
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
  .scroll-progress {
    position: absolute;
    inset-inline-start: 0;
    bottom: -1px;
    height: 2px;
    width: 0%;
    background: linear-gradient(90deg, var(--accent), #7fb4ff);
    pointer-events: none;
    transition: width 0.08s linear;
  }
  .topbar-inner {
    max-width: 1100px;
    margin-inline: auto;
    padding: 0.55rem calc(1.25rem + env(safe-area-inset-right, 0px)) 0.55rem calc(1.25rem + env(safe-area-inset-left, 0px));
    min-block-size: 3.5rem;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 1rem;
  }
  .brand-link {
    display: inline-flex;
    align-items: center;
    gap: 0.6rem;
    color: var(--ink);
    font-weight: 700;
    font-size: 0.96rem;
    letter-spacing: -0.02em;
  }
  .brand-link:hover { text-decoration: none; opacity: 0.86; }
  .brand-logo-wrap {
    width: 30px;
    height: 30px;
    border-radius: 9px;
    background: var(--surface);
    border: 1px solid var(--line);
    box-shadow: var(--shadow-sm);
    display: inline-grid;
    place-items: center;
    transition: transform 0.22s ease, box-shadow 0.22s ease;
  }
  .brand-link:hover .brand-logo-wrap {
    transform: translateY(-1px) scale(1.06);
    box-shadow: 0 4px 16px rgba(46, 100, 220, 0.22);
  }
  .brand-logo {
    width: 22px;
    height: 22px;
  }
  .brand-sep { color: var(--dim); font-weight: 400; }
  .brand-sub { color: var(--muted); font-weight: 500; font-size: 0.88rem; }

  .nav-right {
    display: flex;
    align-items: center;
    gap: 0.9rem;
    font-size: 0.84rem;
  }
  .nav-link { color: var(--muted); font-weight: 500; }
  .nav-link:hover { color: var(--ink); text-decoration: none; }
  .theme-btn {
    border: 1px solid var(--line);
    background: var(--surface);
    color: var(--muted);
    min-block-size: 1.95rem;
    padding: 0.2rem 0.65rem;
    border-radius: 999px;
    font-size: 0.76rem;
    font-weight: 600;
    cursor: pointer;
  }
  .theme-btn:hover { border-color: var(--line-strong); color: var(--ink); }
  .ro-pill {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    padding: 0.26rem 0.68rem;
    border-radius: 999px;
    background: var(--surface);
    border: 1px solid var(--line);
    color: var(--muted);
    font-size: 0.76rem;
    font-weight: 550;
  }
  .ro-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: var(--st-fixed-dot);
    flex-shrink: 0;
  }

  .container {
    max-width: 1100px;
    margin-inline: auto;
    padding: 2.4rem calc(1.25rem + env(safe-area-inset-right, 0px)) calc(4.8rem + env(safe-area-inset-bottom, 0px)) calc(1.25rem + env(safe-area-inset-left, 0px));
  }

  /* Hero with Bako-chan Duty Card */
  .hero {
    display: grid;
    grid-template-columns: minmax(0, 1.32fr) minmax(240px, 0.68fr);
    gap: 1.8rem;
    align-items: stretch;
    margin-bottom: 1.8rem;
  }
  .hero-kicker {
    font-family: var(--font-mono);
    font-size: 0.74rem;
    font-weight: 650;
    letter-spacing: 0.06em;
    color: var(--accent);
    margin-bottom: 0.55rem;
  }
  .hero h1 {
    font-size: clamp(1.85rem, 1.15rem + 2.2vw, 2.7rem);
    font-weight: 750;
    letter-spacing: -0.035em;
    line-height: 1.15;
    text-wrap: balance;
    margin-bottom: 0.85rem;
  }
  .hero-lead {
    font-size: 0.96rem;
    color: var(--muted);
    line-height: 1.68;
    max-width: 58ch;
    text-wrap: pretty;
  }
  .hero-lead strong { color: var(--ink); font-weight: 650; }

  .flow-steps {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 0.65rem;
    margin-top: 1.35rem;
  }
  .flow-step {
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-md);
    padding: 0.75rem 0.9rem;
    box-shadow: var(--shadow-sm);
  }
  .flow-num {
    font-family: var(--font-mono);
    font-size: 0.7rem;
    font-weight: 700;
    color: var(--accent);
    margin-bottom: 0.2rem;
  }
  .flow-title {
    font-size: 0.83rem;
    font-weight: 650;
    color: var(--ink);
  }
  .flow-sub {
    font-size: 0.74rem;
    color: var(--dim);
    margin-top: 0.15rem;
    line-height: 1.45;
  }

  /* Bako-chan Transparency Duty Card */
  .bako-guard {
    position: relative;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-xl);
    padding: 1.1rem 1.2rem;
    box-shadow: var(--shadow-sm);
    display: flex;
    flex-direction: column;
    justify-content: space-between;
    overflow: hidden;
  }
  .bako-guard::before {
    content: "";
    position: absolute;
    inset: 0 0 auto 0;
    height: 150px;
    background: radial-gradient(circle at 50% 25%, rgba(72, 128, 245, 0.14), transparent 72%);
    pointer-events: none;
  }
  .bako-guard.no-img { display: none; }
  .guard-top {
    position: relative;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    font-size: 0.74rem;
    color: var(--dim);
    font-family: var(--font-mono);
  }
  .guard-badge {
    display: inline-flex;
    align-items: center;
    gap: 0.35rem;
    padding: 0.18rem 0.55rem;
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 650;
  }
  .guard-stage {
    position: relative;
    margin-block: 0.65rem 0.65rem;
    border-radius: var(--radius-md);
    overflow: hidden;
    border: 1px solid var(--line);
    background: #ffffff;
    aspect-ratio: 4 / 4.2;
  }
  .guard-portrait {
    width: 100%;
    height: 100%;
    object-fit: cover;
    object-position: top center;
    transition: transform 0.55s cubic-bezier(0.22, 1, 0.36, 1);
  }
  .bako-guard:hover .guard-portrait { transform: scale(1.028); }
  .guard-sprite {
    position: absolute;
    inset-inline-end: 8px;
    bottom: 8px;
    width: 54px;
    height: 54px;
    padding: 3px;
    border-radius: 14px;
    background: var(--nav-bg);
    backdrop-filter: blur(14px);
    -webkit-backdrop-filter: blur(14px);
    border: 1px solid var(--line-strong);
    object-fit: contain;
    box-shadow: var(--shadow-sm);
  }
  .guard-note {
    position: relative;
    background: var(--surface-subtle);
    border: 1px solid var(--line);
    border-radius: var(--radius-sm);
    padding: 0.55rem 0.75rem;
    font-size: 0.78rem;
    color: var(--muted);
    line-height: 1.5;
  }
  .guard-note strong { color: var(--ink); font-weight: 650; }

  /* Bento Metrics Bar */
  .metrics {
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    box-shadow: var(--shadow-sm);
    overflow: hidden;
    margin-bottom: 1.65rem;
  }
  .metric { padding: 1.05rem 1.2rem; }
  .metric:not(:last-child) { border-inline-end: 1px solid var(--line); }
  .metric-val {
    font-size: 1.6rem;
    font-weight: 720;
    letter-spacing: -0.03em;
    font-variant-numeric: tabular-nums;
    line-height: 1.2;
  }
  .metric-lbl { font-size: 0.77rem; color: var(--dim); margin-top: 0.25rem; }
  .metric-bar {
    margin-top: 0.55rem;
    height: 4px;
    border-radius: 999px;
    background: var(--surface-subtle);
    overflow: hidden;
  }
  .metric-bar-fill {
    height: 100%;
    border-radius: inherit;
    background: var(--st-fixed-dot);
    transition: width 0.35s ease;
  }

  /* Toolbar */
  .toolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.9rem;
    flex-wrap: wrap;
    margin-bottom: 0.9rem;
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
    min-block-size: 2.15rem;
    padding: 0.38rem 0.95rem;
    border-radius: 9px;
    font-size: 0.85rem;
    font-weight: 550;
    cursor: pointer;
    display: inline-flex;
    align-items: center;
    gap: 0.45rem;
    transition: background-color 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
  }
  .seg-btn:hover:not(.active) { color: var(--ink); }
  .seg-btn.active {
    background: var(--surface-raised);
    color: var(--ink);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.10), 0 0 0 0.5px var(--line);
  }
  .seg-count {
    font-size: 0.72rem;
    font-weight: 650;
    padding: 0.08rem 0.45rem;
    border-radius: 999px;
    background: var(--surface-subtle);
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .seg-btn.active .seg-count { background: var(--accent-soft); color: var(--accent); }

  .controls {
    display: flex;
    align-items: center;
    gap: 0.6rem;
    flex-wrap: wrap;
    flex: 1 1 auto;
    justify-content: flex-end;
  }
  .search-wrap {
    position: relative;
    flex: 1 1 220px;
    max-width: 300px;
  }
  .search-icon {
    position: absolute;
    inset-inline-start: 0.75rem;
    top: 50%;
    transform: translateY(-50%);
    color: var(--dim);
    pointer-events: none;
    width: 14px;
    height: 14px;
  }
  .search-kbd {
    position: absolute;
    inset-inline-end: 0.6rem;
    top: 50%;
    transform: translateY(-50%);
    font-family: var(--font-mono);
    font-size: 0.7rem;
    color: var(--dim);
    background: var(--surface-subtle);
    border: 1px solid var(--line);
    border-radius: 5px;
    padding: 0.05rem 0.38rem;
    pointer-events: none;
  }
  .search-input {
    width: 100%;
    min-block-size: 2.3rem;
    padding: 0.35rem 2.2rem 0.35rem 2.1rem;
    border-radius: 10px;
    border: 1px solid var(--line);
    background: var(--surface);
    font-size: 0.84rem;
    outline: none;
    transition: border-color 0.15s ease, box-shadow 0.15s ease;
  }
  .search-input::placeholder { color: var(--dim); }
  .search-input:focus {
    border-color: var(--accent);
    box-shadow: 0 0 0 3px var(--accent-soft);
  }
  .filter-select {
    min-block-size: 2.3rem;
    padding: 0.35rem 1.75rem 0.35rem 0.75rem;
    border-radius: 10px;
    border: 1px solid var(--line);
    background: var(--surface);
    font-size: 0.82rem;
    color: var(--ink);
    cursor: pointer;
    -webkit-appearance: none;
    appearance: none;
    background-image: linear-gradient(45deg, transparent 50%, var(--dim) 50%), linear-gradient(135deg, var(--dim) 50%, transparent 50%);
    background-position: calc(100% - 14px) 52%, calc(100% - 9px) 52%;
    background-size: 5px 5px, 5px 5px;
    background-repeat: no-repeat;
  }
  .filter-select:hover { border-color: var(--line-strong); }

  /* Quick Status Pills Row */
  .quick-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 0.65rem;
    margin-bottom: 1rem;
  }
  .quick-pills {
    display: flex;
    flex-wrap: wrap;
    gap: 0.4rem;
  }
  .q-pill {
    border: 1px solid var(--line);
    background: var(--surface);
    color: var(--muted);
    padding: 0.24rem 0.72rem;
    border-radius: 999px;
    font-size: 0.76rem;
    font-weight: 550;
    cursor: pointer;
    transition: background-color 0.14s ease, color 0.14s ease, border-color 0.14s ease;
  }
  .q-pill:hover { border-color: var(--line-strong); color: var(--ink); }
  .q-pill.active {
    background: var(--accent-soft);
    color: var(--accent);
    border-color: var(--accent-border);
    font-weight: 650;
  }
  .quick-meta {
    display: inline-flex;
    align-items: center;
    gap: 0.75rem;
    font-size: 0.78rem;
    color: var(--dim);
  }
  .reset-link {
    border: 0;
    background: transparent;
    color: var(--accent);
    cursor: pointer;
    padding: 0;
    font-size: 0.78rem;
    font-weight: 600;
  }
  .reset-link:hover { text-decoration: underline; }

  /* Cards */
  .list { display: flex; flex-direction: column; gap: 0.9rem; }
  .card {
    position: relative;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    padding: 1.25rem 1.35rem 1.15rem 1.55rem;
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
  .card:hover { border-color: var(--line-strong); box-shadow: var(--shadow-md); }
  .card.sev-bar-p0 { --card-bar: var(--p0-bar); }
  .card.sev-bar-p1 { --card-bar: var(--p1-bar); }
  .card.sev-bar-p2 { --card-bar: var(--p2-bar); }
  .card.sev-bar-p3, .card.sev-bar-env, .card.sev-bar-pending { --card-bar: var(--p3-bar); }
  .card.wish-card { --card-bar: var(--accent); }

  .card-top {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.65rem;
    flex-wrap: wrap;
    margin-bottom: 0.6rem;
  }
  .badges { display: flex; align-items: center; gap: 0.42rem; flex-wrap: wrap; }
  .badge {
    display: inline-flex;
    align-items: center;
    gap: 0.32rem;
    font-size: 0.73rem;
    font-weight: 620;
    padding: 0.18rem 0.58rem;
    border-radius: 999px;
    line-height: 1.4;
  }
  .badge-dot { width: 6px; height: 6px; border-radius: 50%; background: currentColor; flex-shrink: 0; }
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
    gap: 0.6rem;
    font-size: 0.76rem;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .fp-code {
    font-family: var(--font-mono);
    font-size: 0.72rem;
    padding: 0.12rem 0.45rem;
    border-radius: 6px;
    background: var(--surface-subtle);
    color: var(--muted);
  }

  .card-title {
    font-size: 1.03rem;
    font-weight: 660;
    letter-spacing: -0.015em;
    line-height: 1.45;
    color: var(--ink);
    overflow-wrap: anywhere;
  }
  .meta-row {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.4rem 0.9rem;
    margin-top: 0.55rem;
    font-size: 0.78rem;
    color: var(--dim);
  }
  .device-chips { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 0.35rem; }
  .dev-chip {
    font-size: 0.72rem;
    color: var(--muted);
    background: var(--surface-subtle);
    padding: 0.14rem 0.52rem;
    border-radius: 6px;
    font-variant-numeric: tabular-nums;
  }

  .reply {
    margin-top: 0.9rem;
    padding: 0.78rem 0.95rem;
    border-radius: var(--radius-md);
    background: var(--surface-subtle);
    border-inline-start: 2.5px solid var(--accent);
    font-size: 0.86rem;
    line-height: 1.65;
    color: var(--ink);
  }
  .reply-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    margin-bottom: 0.25rem;
  }
  .reply-lbl { font-size: 0.73rem; font-weight: 680; color: var(--accent); }
  .reply-time { font-size: 0.7rem; color: var(--dim); font-variant-numeric: tabular-nums; }

  /* Native details disclosure */
  .samples-wrap {
    margin-top: 0.9rem;
    padding-top: 0.75rem;
    border-top: 1px solid var(--line);
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }
  details.sample-item {
    border: 1px solid var(--line);
    border-radius: var(--radius-sm);
    background: var(--surface-raised);
    overflow: hidden;
  }
  details.sample-item[open] { border-color: var(--line-strong); }
  details.sample-item > summary {
    list-style: none;
    cursor: pointer;
    padding: 0.62rem 0.85rem;
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.35rem 0.6rem;
    font-size: 0.79rem;
    color: var(--muted);
    user-select: none;
    transition: background-color 0.14s ease, color 0.14s ease;
  }
  details.sample-item > summary::-webkit-details-marker { display: none; }
  details.sample-item > summary:hover { background: var(--surface-subtle); color: var(--ink); }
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
  details.sample-item[open] > summary::before { transform: rotate(45deg); }
  .smp-main { font-weight: 600; color: var(--ink); }
  .smp-sub { color: var(--dim); margin-inline-start: auto; font-size: 0.73rem; font-variant-numeric: tabular-nums; }

  details.sample-item::details-content {
    interpolate-size: allow-keywords;
    overflow: clip;
    contain: layout;
  }
  details.sample-item:not([open])::details-content { block-size: 0; }
  @media (prefers-reduced-motion: no-preference) {
    details.sample-item::details-content {
      transition: block-size 0.24s ease, content-visibility 0.24s ease;
      transition-behavior: allow-discrete;
    }
  }

  .sample-body {
    padding: 0.8rem 0.9rem 0.9rem;
    border-top: 1px solid var(--line);
    background: var(--surface-subtle);
  }
  .kv-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 0.5rem 0.9rem;
    margin-bottom: 0.75rem;
    padding: 0.65rem 0.8rem;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 8px;
    font-size: 0.76rem;
  }
  .kv-k { color: var(--dim); font-size: 0.7rem; }
  .kv-v { color: var(--ink); font-weight: 580; font-family: var(--font-mono); font-size: 0.74rem; overflow-wrap: anywhere; }

  .raw-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
    margin-bottom: 0.45rem;
    font-size: 0.74rem;
    color: var(--dim);
  }
  .copy-btn {
    border: 1px solid var(--line);
    background: var(--surface);
    color: var(--muted);
    padding: 0.2rem 0.65rem;
    border-radius: 7px;
    font-size: 0.73rem;
    font-weight: 550;
    cursor: pointer;
  }
  .copy-btn:hover { border-color: var(--line-strong); color: var(--ink); }

  pre.raw-json {
    padding: 0.8rem 0.9rem;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: 10px;
    overflow-x: auto;
    max-height: 440px;
    font-size: 0.74rem;
    line-height: 1.58;
    color: var(--muted);
    font-family: var(--font-mono);
    white-space: pre-wrap;
    overflow-wrap: anywhere;
  }
  .jk { color: var(--jk); }
  .js { color: var(--js); }
  .jn { color: var(--jn); }
  .jb { color: var(--jb); }
  .jred {
    background: var(--jred-bg);
    color: var(--jred-fg);
    padding: 0 3px;
    border-radius: 4px;
    font-weight: 600;
  }

  /* Callout & Empty */
  .callout {
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    padding: 1.15rem 1.35rem;
    margin-bottom: 1rem;
    display: flex;
    align-items: center;
    gap: 1rem;
    box-shadow: var(--shadow-sm);
  }
  .callout-sprite { width: 54px; height: 54px; object-fit: contain; flex-shrink: 0; }
  .callout-title { font-size: 0.92rem; font-weight: 660; margin-bottom: 0.2rem; }
  .callout-desc { font-size: 0.84rem; color: var(--muted); }
  .wish-detail { margin-top: 0.5rem; font-size: 0.88rem; color: var(--muted); white-space: pre-wrap; line-height: 1.65; }

  .empty {
    text-align: center;
    padding: 3rem 1.5rem;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    color: var(--muted);
    box-shadow: var(--shadow-sm);
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 0.5rem;
  }
  .empty-sprite { width: 72px; height: 72px; object-fit: contain; margin-bottom: 0.2rem; }
  .empty-title { font-size: 0.96rem; font-weight: 650; color: var(--ink); }
  .empty-sub { font-size: 0.84rem; color: var(--dim); max-width: 44ch; }

  .skeleton {
    height: 118px;
    border-radius: var(--radius-lg);
    background: var(--surface);
    border: 1px solid var(--line);
    opacity: 0.65;
  }

  footer {
    margin-top: 2.8rem;
    padding-top: 1.4rem;
    border-top: 1px solid var(--line);
    font-size: 0.78rem;
    color: var(--dim);
    display: flex;
    flex-direction: column;
    gap: 0.4rem;
  }
  .footer-row {
    display: flex;
    justify-content: space-between;
    align-items: center;
    flex-wrap: wrap;
    gap: 0.5rem 1.2rem;
  }

  @media (max-width: 860px) {
    .hero { grid-template-columns: 1fr; }
    .flow-steps { grid-template-columns: 1fr; }
    .bako-guard { flex-direction: row; align-items: center; gap: 1rem; }
    .guard-stage { margin: 0; width: 112px; flex-shrink: 0; aspect-ratio: 3 / 4; }
    .guard-sprite { display: none; }
    .guard-top { display: none; }
  }
  @media (max-width: 760px) {
    .container { padding-block: 1.6rem calc(3.6rem + env(safe-area-inset-bottom, 0px)); }
    .metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
    .metric:not(:last-child) { border-inline-end: 0; }
    .metric { border-bottom: 1px solid var(--line); padding: 0.9rem 1rem; }
    .metric:nth-child(odd) { border-inline-end: 1px solid var(--line); }
    .metric:last-child { grid-column: 1 / -1; border-inline-end: 0; border-bottom: 0; }
    .toolbar { align-items: stretch; }
    .segmented { width: 100%; }
    .seg-btn { flex: 1; justify-content: center; }
    .controls { justify-content: stretch; }
    .search-wrap { max-width: none; flex: 1 1 100%; }
    .filter-select { flex: 1 1 calc(50% - 0.3rem); }
    .card { padding: 1rem 1rem 0.95rem 1.2rem; }
    .smp-sub, .ro-pill, .search-kbd { display: none; }
  }
  @media (max-width: 480px) {
    .brand-sep, .brand-sub { display: none; }
  }
  @media (forced-colors: active) {
    .card, .metrics, .badge, .reply, details.sample-item, .flow-step, .bako-guard { border: 1px solid CanvasText; }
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
      <span class="brand-logo-wrap"><img class="brand-logo" src="/assets/logo-mark.svg" alt="Bako" width="22" height="22" onerror="this.closest('.brand-logo-wrap').style.display='none'" /></span>
      <span>Bako</span>
      <span class="brand-sep">/</span>
      <span class="brand-sub">公开日志与许愿墙</span>
    </a>
    <nav class="nav-right" aria-label="站点导航">
      <a class="nav-link" href="https://bako.run" rel="noopener">官网</a>
      <a class="nav-link" href="https://github.com/Tiggy-Chan/bako" target="_blank" rel="noopener">GitHub</a>
      <button type="button" class="theme-btn" id="theme-toggle" aria-label="切换深浅色主题">自动</button>
      <span class="ro-pill"><span class="ro-dot" aria-hidden="true"></span>只读公示</span>
    </nav>
  </div>
  <div class="scroll-progress" id="scroll-progress" aria-hidden="true"></div>
</header>

<main class="container">
  <section class="hero">
    <div>
      <div class="hero-kicker">PUBLIC TRANSPARENCY HUB</div>
      <h1>脱敏诊断日志与社区许愿墙</h1>
      <p class="hero-lead">
        <strong>诚挚感谢每一位让 Bako 变得更好的朋友。</strong>
        端侧本地 AI 需要面对成百上千种芯片、内存与系统驱动组合。每一份自愿上传的脱敏诊断日志与每一条真诚许愿，都在直接推动真机问题的定位与版本迭代。
      </p>
      <div class="flow-steps">
        <div class="flow-step">
          <div class="flow-num">01 · ON-DEVICE REDACTION</div>
          <div class="flow-title">App 端先剥离隐私</div>
          <div class="flow-sub">上传前自动剥离聊天、密钥、序列号与内网地址</div>
        </div>
        <div class="flow-step">
          <div class="flow-num">02 · REAL-TIME PUBLIC</div>
          <div class="flow-title">正式版原样实时公示</div>
          <div class="flow-sub">不藏问题，逐条分级并公开开发者排查答复</div>
        </div>
        <div class="flow-step">
          <div class="flow-num">03 · PRIVATE RECEIPT</div>
          <div class="flow-title">私有回执精准同步</div>
          <div class="flow-sub">在 App「我的反馈与许愿进度」仅同步本机状态</div>
        </div>
      </div>
    </div>

    <aside class="bako-guard" aria-label="Bako 酱透明执勤">
      <div class="guard-top">
        <span class="guard-badge" id="guard-badge">Bako-chan · 值守中</span>
        <span>logs.bako.run</span>
      </div>
      <div class="guard-stage">
        <img class="guard-portrait" src="/assets/bako-chan/bako-steward.webp" alt="Bako 酱戴银框眼镜手持玻璃诊断清单板" onerror="this.closest('.bako-guard').classList.add('no-img')" />
        <img class="guard-sprite" id="guard-sprite" src="/assets/bako-chan/working.webp" alt="Bako 酱状态精灵" onerror="this.style.display='none'" />
      </div>
      <div class="guard-note" id="guard-note">
        <strong>透明执勤中：</strong>正在协助逐条归类真机脱敏日志，点击任意卡片即可核验服务端原样 JSON。
      </div>
    </aside>
  </section>

  <section class="metrics" id="metrics" aria-label="统计概览">
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">已收录脱敏日志</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">当前公示问题</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">覆盖真机机型</div></div>
    <div class="metric"><div class="metric-val">—</div><div class="metric-lbl">已闭环进度</div></div>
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
        <kbd class="search-kbd" aria-hidden="true">/</kbd>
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
    <div class="quick-row">
      <div class="quick-pills" role="group" aria-label="快速状态筛选">
        <button type="button" class="q-pill active" data-qst="all">全部</button>
        <button type="button" class="q-pill" data-qst="fixed">已修复</button>
        <button type="button" class="q-pill" data-qst="fixing">修复中</button>
        <button type="button" class="q-pill" data-qst="triaging">排查中</button>
        <button type="button" class="q-pill" data-qst="env_or_usage">使用/环境说明</button>
      </div>
      <div class="quick-meta">
        <span id="result-summary">正在加载公示记录…</span>
        <button type="button" id="reset-filters" class="reset-link hidden">重置筛选</button>
      </div>
    </div>
    <div class="list" id="logs-list">
      <div class="skeleton"></div>
      <div class="skeleton"></div>
    </div>
  </section>

  <section id="wishes-panel" role="tabpanel" class="hidden">
    <div class="callout">
      <img class="callout-sprite" src="/assets/bako-chan/happy.webp" alt="Bako 酱" onerror="this.style.display='none'" />
      <div>
        <div class="callout-title">如何向 Bako 许愿？</div>
        <div class="callout-desc">
          为防止网页脚本刷屏，本页面严格只读。请打开手机上的 <strong>Bako App → 设置 → 许愿墙</strong> 提交需求；所有许愿都会先经筛选评估，无论采纳与否，都会通过私有回执精准同步答复到你的 App。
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
    <div>正式版脱敏日志上传后实时公示，许愿经审核后公开；到期记录自动下架并转入离线永久归档。</div>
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
let themeMode = "auto";
try { themeMode = localStorage.getItem("bako_theme") || "auto"; } catch {}

function applyTheme() {
  const root = document.documentElement;
  if (themeMode === "auto") root.removeAttribute("data-theme");
  else root.setAttribute("data-theme", themeMode);
  const map = { auto: "自动", dark: "深色", light: "浅色" };
  document.getElementById("theme-toggle").textContent = map[themeMode] || "自动";
}
applyTheme();
document.getElementById("theme-toggle").addEventListener("click", () => {
  themeMode = themeMode === "auto" ? "dark" : themeMode === "dark" ? "light" : "auto";
  try { localStorage.setItem("bako_theme", themeMode); } catch {}
  applyTheme();
});

function esc(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}
function safeSev(v) { return Object.prototype.hasOwnProperty.call(SEV_LABELS, v) ? v : "pending"; }
function safeSt(v) { return Object.prototype.hasOwnProperty.call(ST_LABELS, v) ? v : "received"; }
function safeCat(v, fallback) { return Object.prototype.hasOwnProperty.call(CAT_LABELS, v) ? CAT_LABELS[v] : (v || fallback); }

function highlightJson(rawText) {
  const safe = esc(rawText);
  return safe.replace(
    /(&quot;(?:\\.|[^&\\]|&(?!quot;))*?&quot;)(\s*:)?|\b(true|false|null)\b|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)/g,
    (m, str, colon, bool, num) => {
      if (str) {
        if (colon) return `<span class="jk">${str}</span>${colon}`;
        const marked = str.replace(/\[REDACTED[A-Z0-9_]*\]/g, r => `<span class="jred">${r}</span>`);
        return `<span class="js">${marked}</span>`;
      }
      if (bool) return `<span class="jb">${bool}</span>`;
      if (num) return `<span class="jn">${num}</span>`;
      return m;
    }
  );
}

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

function setGuardMood(sprite, badge, htmlNote) {
  const sp = document.getElementById("guard-sprite");
  const bg = document.getElementById("guard-badge");
  const nt = document.getElementById("guard-note");
  if (sp) sp.src = `/assets/bako-chan/${sprite}.webp`;
  if (bg) bg.textContent = badge;
  if (nt) nt.innerHTML = htmlNote;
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
      <div class="metric-val">${esc(resolvedCount)} <span style="font-size:0.95rem;font-weight:500;color:var(--dim)">/ ${esc(s.active_issues ?? 0)}</span></div>
      <div class="metric-lbl">已闭环（修复 ${esc(s.fixed_issues ?? 0)} · 跟进 ${esc(s.in_progress_issues ?? 0)} · ${pct}%）</div>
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
          <span>原样脱敏 JSON（服务端保存原文，高亮标注隐私脱敏位）</span>
          <button type="button" class="copy-btn" data-copy-json="1">复制 JSON</button>
        </div>
        <pre class="raw-json">${highlightJson(rawJson)}</pre>
      </div>
    </details>`;
  }).join("") + `</div>`;
}

function syncQuickPills() {
  document.querySelectorAll("[data-qst]").forEach(btn => {
    btn.classList.toggle("active", btn.dataset.qst === stFilter);
  });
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
    : `共 ${all.length} 项公示问题，按严重程度与频次排序`;

  const el = document.getElementById("logs-list");
  if (!list.length) {
    if (activeTab === "logs") {
      setGuardMood("sleepy", "Bako-chan · 暂无匹配", "<strong>安安静静的：</strong>当前筛选条件下没有命中记录，试试清空关键词吧。");
    }
    el.innerHTML = filtered
      ? `<div class="empty"><img class="empty-sprite" src="/assets/bako-chan/sleepy.webp" alt="" onerror="this.style.display='none'" /><div class="empty-title">当前筛选条件下暂无记录</div><div class="empty-sub">可以尝试清空搜索词或重置等级与状态筛选。</div></div>`
      : `<div class="empty"><img class="empty-sprite" src="/assets/bako-chan/idle.webp" alt="" onerror="this.style.display='none'" /><div class="empty-title">当前暂无公示日志</div><div class="empty-sub">有新的正式版脱敏诊断日志上传后会实时公示在这里。</div></div>`;
    return;
  }

  if (activeTab === "logs") {
    setGuardMood("working", "Bako-chan · 值守中", "<strong>透明执勤中：</strong>正在协助逐条归类真机脱敏日志，点击任意卡片即可核验服务端原样 JSON。");
  }

  el.innerHTML = list.map(i => {
    const sevKey = safeSev(i.severity);
    const stKey = safeSt(i.status);
    const verHtml = i.fixed_version ? `<span class="badge ver-badge">修复版本 ${esc(i.fixed_version)}</span>` : "";
    const catLabel = safeCat(i.category, "运行时");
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
      <img class="empty-sprite" src="/assets/bako-chan/happy.webp" alt="" onerror="this.style.display='none'" />
      <div class="empty-title">许愿墙已就绪，等待首批社区愿望</div>
      <div class="empty-sub">打开真机 Bako App →「设置 → 许愿墙」即可提交想法；筛选审核后会在此公开进度并精准同步至你的 App。</div>
    </div>`;
    return;
  }
  el.innerHTML = list.map(w => {
    const stKey = safeSt(w.status);
    const verHtml = w.fixed_version ? `<span class="badge ver-badge">目标版本 ${esc(w.fixed_version)}</span>` : "";
    const catLabel = safeCat(w.category, "功能建议");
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
  const qstBtn = e.target.closest("[data-qst]");
  if (qstBtn) {
    stFilter = qstBtn.dataset.qst;
    document.getElementById("st-select").value = stFilter;
    syncQuickPills();
    if (DATA) renderLogs();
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
    if (activeTab === "wishes") {
      setGuardMood("happy", "Bako-chan · 收集愿望中", "<strong>欢迎在 App 内许愿：</strong>每条愿望经评估后都会通过私有回执把进度同步回你的手机。");
    } else if (DATA) {
      renderLogs();
    }
  }
});

document.addEventListener("keydown", e => {
  const input = document.getElementById("search-input");
  if (!input || activeTab !== "logs") return;
  if ((e.key === "/" && !/INPUT|TEXTAREA|SELECT/.test(document.activeElement?.tagName || "")) || ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k")) {
    e.preventDefault();
    input.focus();
    input.select();
  } else if (e.key === "Escape" && document.activeElement === input) {
    if (searchQuery) {
      searchQuery = "";
      input.value = "";
      if (DATA) renderLogs();
    }
    input.blur();
  }
});

document.getElementById("sev-select").addEventListener("change", e => { sevFilter = e.target.value; if (DATA) renderLogs(); });
document.getElementById("st-select").addEventListener("change", e => { stFilter = e.target.value; syncQuickPills(); if (DATA) renderLogs(); });
document.getElementById("search-input").addEventListener("input", e => { searchQuery = e.target.value; if (DATA) renderLogs(); });
document.getElementById("reset-filters").addEventListener("click", () => {
  sevFilter = "all"; stFilter = "all"; searchQuery = "";
  document.getElementById("sev-select").value = "all";
  document.getElementById("st-select").value = "all";
  document.getElementById("search-input").value = "";
  syncQuickPills();
  if (DATA) renderLogs();
});

const progEl = document.getElementById("scroll-progress");
if (progEl) {
  window.addEventListener("scroll", () => {
    const max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    progEl.style.width = `${Math.min(100, (window.scrollY / max) * 100)}%`;
  }, { passive: true });
}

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

    def _send_bytes(self, code, content_type, body_bytes, cors_public=False, head_only=False):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body_bytes)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        if cors_public:
            self.send_header("Vary", "Origin")
            origin = (self.headers.get("Origin") or "").strip()
            if origin in ("https://bako.run", "https://www.bako.run"):
                self.send_header("Access-Control-Allow-Origin", origin)
        if content_type.startswith("text/html"):
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none';",
            )
        self.end_headers()
        if not head_only:
            self.wfile.write(body_bytes)

    def _send_json(self, code, payload, cors_public=False, head_only=False):
        self._send_bytes(
            code,
            "application/json; charset=utf-8",
            json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            cors_public=cors_public,
            head_only=head_only,
        )

    def _health_payload(self):
        log_bytes = dir_size_bytes(DATA_DIR, skip_dirs=("_meta", "_debug_quarantine"))
        return {
            "ok": True,
            "service": "bako-diagnostics-hub",
            "log_disk_mb": round(log_bytes / (1024 * 1024), 2),
            "log_quota_mb": MAX_LOG_DISK_BYTES // (1024 * 1024),
        }

    def do_HEAD(self):
        path = self.path.split("?", 1)[0].rstrip("/") or "/"
        if path == "/":
            self._send_bytes(200, "text/html; charset=utf-8", PUBLIC_HTML.encode("utf-8"), head_only=True)
            return
        if path in ("/health", "/v1/diagnostics/health", "/v1/bako/diagnostics/health"):
            self._send_json(200, self._health_payload(), head_only=True)
            return
        if path == "/v1/public":
            self._send_json(200, get_cached_public_payload(), cors_public=True, head_only=True)
            return
        self._send_bytes(404, "application/json; charset=utf-8", b'{"ok":false}', head_only=True)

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
            self._send_json(200, self._health_payload())
            return
        if path == "/v1/public":
            if not check_rate_limit(self, "public", 60, 60):
                self._send_json(429, {"ok": False, "error": "rate_limited"}, cors_public=True)
                return
            self._send_json(200, get_cached_public_payload(), cors_public=True)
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
