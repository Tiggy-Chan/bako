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
<meta name="theme-color" content="#f6f8fc" media="(prefers-color-scheme: light)" />
<meta name="theme-color" content="#0c1019" media="(prefers-color-scheme: dark)" />
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:; object-src 'none'; base-uri 'none'; form-action 'none';" />
<link rel="icon" type="image/png" href="/assets/bako-chan/bako-favicon-winter.png?v=20261225-logo" />
<meta name="description" content="查询 Bako 的脱敏诊断日志、开发者回复和许愿进度。请在手机上的 Bako 设置中提交反馈。" />
<title>反馈与许愿 · Bako</title>
<style>
  *, *::before, *::after { box-sizing: border-box; }
  html { -webkit-text-size-adjust: 100%; }
  body, h1, h2, h3, p, ul, ol, pre, figure { margin: 0; }
  button, input, select { font: inherit; color: inherit; }
  img { display: block; max-width: 100%; height: auto; }

  :root {
    color-scheme: light dark;
    --bg: #f6f8fc;

    --surface: #ffffff;
    --surface-raised: #ffffff;
    --surface-subtle: #f1f3f7;
    --nav-bg: rgba(246, 247, 249, 0.78);
    --nav-bg-solid: rgba(246, 247, 249, 0.97);
    --ink: #121e32;
    --muted: #47556b;
    --dim: #5d6a7e;
    --line: rgba(15, 23, 42, 0.085);
    --line-strong: rgba(15, 23, 42, 0.16);
    --shadow-sm: 0 1px 3px rgba(19, 41, 76, 0.03), 0 8px 28px rgba(19, 41, 76, 0.025);
    --shadow-md: 0 6px 24px rgba(19, 41, 76, 0.06);
    --accent: #235dcc;
    --accent-soft: rgba(46, 100, 220, 0.10);
    --accent-border: rgba(46, 100, 220, 0.24);

    --p0-fg: #c92a2a; --p0-bg: rgba(201, 42, 42, 0.10);
    --p1-fg: #964608; --p1-bg: rgba(180, 83, 9, 0.11);
    --p2-fg: #135ab8; --p2-bg: rgba(46, 100, 220, 0.10);
    --p3-fg: #47556b; --p3-bg: rgba(75, 82, 96, 0.09);

    --st-fixed-fg: #126b41; --st-fixed-bg: rgba(27, 127, 75, 0.10);
    --st-fixing-fg: #135ab8; --st-fixing-bg: rgba(46, 100, 220, 0.10);
    --st-triaging-fg: #875500; --st-triaging-bg: rgba(154, 103, 0, 0.11);
    --st-muted-fg: #47556b; --st-muted-bg: rgba(75, 82, 96, 0.09);

    --jk: #1d57c5; --js: #1c7448; --jn: #a95a07; --jb: #7c3aed; --jred-bg: rgba(46, 100, 220, 0.12); --jred-fg: #1d57c5;

    --radius-xl: 24px;
    --radius-lg: 18px;
    --radius-md: 13px;
    --radius-sm: 10px;
    --font-sans: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
    --font-mono: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, monospace;
    accent-color: var(--accent);
  }

  :root[data-theme="light"] { color-scheme: light; }
  :root[data-theme="dark"] {
    color-scheme: dark;
    --bg: #0c1019;

    --surface: #151b27;
    --surface-raised: #1b2231;
    --surface-subtle: #202839;
    --nav-bg: rgba(8, 9, 12, 0.76);
    --nav-bg-solid: rgba(12, 14, 19, 0.97);
    --ink: #f3f5f9;
    --muted: #a2aab8;
    --dim: #8f98a8;
    --line: rgba(255, 255, 255, 0.09);
    --line-strong: rgba(255, 255, 255, 0.18);
    --shadow-sm: 0 1px 3px rgba(19, 41, 76, 0.03), 0 8px 28px rgba(19, 41, 76, 0.025);
    --shadow-md: 0 6px 24px rgba(19, 41, 76, 0.06);
    --accent: #8bb5ff;
    --accent-soft: rgba(92, 148, 255, 0.14);
    --accent-border: rgba(92, 148, 255, 0.30);

    --p0-fg: #ff6b72; --p0-bg: rgba(255, 107, 114, 0.16);
    --p1-fg: #ffb357; --p1-bg: rgba(255, 179, 87, 0.15);
    --p2-fg: #75b4ff; --p2-bg: rgba(117, 180, 255, 0.15);
    --p3-fg: #a2aab8; --p3-bg: rgba(162, 170, 184, 0.14);

    --st-fixed-fg: #5cd697; --st-fixed-bg: rgba(92, 214, 151, 0.15);
    --st-fixing-fg: #75b4ff; --st-fixing-bg: rgba(117, 180, 255, 0.15);
    --st-triaging-fg: #f5c451; --st-triaging-bg: rgba(245, 196, 81, 0.15);
    --st-muted-fg: #a2aab8; --st-muted-bg: rgba(162, 170, 184, 0.14);

    --jk: #7db4ff; --js: #7ee2b8; --jn: #f4c97a; --jb: #c4a1ff; --jred-bg: rgba(92, 148, 255, 0.22); --jred-fg: #a8cbff;
  }

  @media (prefers-color-scheme: dark) {
    :root:not([data-theme="light"]) {
      color-scheme: dark;
      --bg: #0c1019;

      --surface: #151b27;
      --surface-raised: #1b2231;
      --surface-subtle: #202839;
      --nav-bg: rgba(8, 9, 12, 0.76);
      --nav-bg-solid: rgba(12, 14, 19, 0.97);
      --ink: #f3f5f9;
      --muted: #a2aab8;
      --dim: #8f98a8;
      --line: rgba(255, 255, 255, 0.09);
      --line-strong: rgba(255, 255, 255, 0.18);
      --shadow-sm: 0 1px 3px rgba(19, 41, 76, 0.03), 0 8px 28px rgba(19, 41, 76, 0.025);
      --shadow-md: 0 6px 24px rgba(19, 41, 76, 0.06);
      --accent: #8bb5ff;
      --accent-soft: rgba(92, 148, 255, 0.14);
      --accent-border: rgba(92, 148, 255, 0.30);

      --p0-fg: #ff6b72; --p0-bg: rgba(255, 107, 114, 0.16);
      --p1-fg: #ffb357; --p1-bg: rgba(255, 179, 87, 0.15);
      --p2-fg: #75b4ff; --p2-bg: rgba(117, 180, 255, 0.15);
      --p3-fg: #a2aab8; --p3-bg: rgba(162, 170, 184, 0.14);

      --st-fixed-fg: #5cd697; --st-fixed-bg: rgba(92, 214, 151, 0.15);
      --st-fixing-fg: #75b4ff; --st-fixing-bg: rgba(117, 180, 255, 0.15);
      --st-triaging-fg: #f5c451; --st-triaging-bg: rgba(245, 196, 81, 0.15);
      --st-muted-fg: #a2aab8; --st-muted-bg: rgba(162, 170, 184, 0.14);

      --jk: #7db4ff; --js: #7ee2b8; --jn: #f4c97a; --jb: #c4a1ff; --jred-bg: rgba(92, 148, 255, 0.22); --jred-fg: #a8cbff;
    }
  }

  body {
    font-family: var(--font-sans);
    background-color: var(--bg);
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
    width: 100%;
    transform: scaleX(0);
    transform-origin: left;
    background: linear-gradient(90deg, var(--accent), #7fb4ff);
    pointer-events: none;
  }
  .topbar-inner {
    max-width: 1100px;
    margin-inline: auto;
    padding: 0.55rem calc(1.25rem + env(safe-area-inset-right, 0px)) 0.55rem calc(1.25rem + env(safe-area-inset-left, 0px));
    min-block-size: 4rem;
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
    font-size: 1.22rem;
    letter-spacing: -0.02em;
  }
  .brand-link:hover { text-decoration: none; opacity: 0.86; }
  .brand-logo { width: 38px; height: 38px; border-radius: 10px; object-fit: cover; }
  .brand-sep { color: var(--dim); font-weight: 400; }
  .brand-sub { color: var(--muted); font-weight: 500; font-size: 0.88rem; }

  .nav-right {
    display: flex;
    align-items: center;
    gap: clamp(0.8rem, 2.4vw, 1.75rem);
    font-size: 0.88rem;
  }
  .nav-link { color: var(--muted); font-weight: 500; }
  .nav-link:hover { color: var(--ink); text-decoration: none; }
  .theme-btn {
    border: 1px solid var(--line);
    background: var(--surface);
    color: var(--muted);
    min-block-size: 2.25rem;
    display: inline-flex;
    align-items: center;
    gap: 0.36rem;
    padding: 0.2rem 0.65rem;
    border-radius: 999px;
    font-size: 0.76rem;
    font-weight: 600;
    cursor: pointer;
  }
  .theme-btn:hover { border-color: var(--line-strong); color: var(--ink); }
  .theme-btn svg { width: 16px; height: 16px; }
  .container {
    max-width: 1100px;
    margin-inline: auto;
    padding: 0 calc(1.25rem + env(safe-area-inset-right, 0px)) calc(4rem + env(safe-area-inset-bottom, 0px)) calc(1.25rem + env(safe-area-inset-left, 0px));
  }
  .hero {
    position: relative;
    isolation: isolate;
    background: var(--bg);
    display: flex;
    align-items: center;
    min-height: 236px;
    padding-block: 2.2rem;
  }
  .hero h1 {
    font-size: clamp(2rem, 4vw, 3rem);
    line-height: 1.2;
    font-weight: 740;
    letter-spacing: -0.04em;
  }
  .hero-lead { margin-top: 0.78rem; color: var(--muted); font-size: 1rem; }
  .guard-portrait {
    position: absolute;
    z-index: -1;
    right: 2.5%;
    bottom: -1px;
    width: 25%;
    max-height: 100%;
    height: 218px;
    object-fit: cover;
    object-position: center top;
    mix-blend-mode: multiply;
    mask-image: linear-gradient(#000 82%, transparent);
  }
  :root[data-theme="dark"] .guard-portrait { mix-blend-mode: normal; height: auto; width: min(34%, 178px); aspect-ratio: 1; border-radius: 50%; mask-image: none; top: 50%; transform: translateY(-50%); right: var(--portrait-right, 6%); filter: brightness(0.88); }
  @media (prefers-color-scheme: dark) {
    :root:not([data-theme="light"]) .guard-portrait { mix-blend-mode: normal; height: auto; width: min(34%, 178px); aspect-ratio: 1; border-radius: 50%; mask-image: none; top: 50%; transform: translateY(-50%); right: var(--portrait-right, 6%); filter: brightness(0.88); }
  }
  .policy { margin-top: 1rem; max-width: 37rem; color: var(--muted); font-size: 0.88rem; }
  .policy summary {
    display: inline-flex;
    align-items: center;
    gap: 0.4rem;
    min-height: 34px;
    cursor: pointer;
    color: var(--accent);
    font-weight: 550;
  }
  .policy summary::-webkit-details-marker { display: none; }
  .policy summary::after {
    content: "";
    width: 0.4rem;
    height: 0.4rem;
    margin: -0.2rem 0 0 0.15rem;
    border: solid currentColor;
    border-width: 0 1.5px 1.5px 0;
    transform: rotate(45deg);
  }
  .policy[open] summary::after { transform: rotate(225deg); margin-top: 0.15rem; }
  .policy p { margin-top: 0.48rem; line-height: 1.7; }
  .policy strong { color: var(--ink); }
  .metrics {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    align-items: center;
    background: var(--surface);
    border: 1px solid var(--line);
    border-radius: var(--radius-lg);
    box-shadow: var(--shadow-sm);
    padding-block: 1.3rem;
    margin-bottom: 2rem;
  }
  .metric {
    display: grid;
    align-items: center;
    grid-template-columns: auto 1fr;
    column-gap: 0.95rem;
    padding-inline: clamp(1.2rem, 3.2vw, 2.65rem);
    font-variant-numeric: tabular-nums;
  }
  .metric + .metric { border-inline-start: 1px solid var(--line); }
  .metric svg {
    grid-row: span 2;
    width: 42px;
    height: 42px;
    padding: 10px;
    border-radius: 14px;
    color: var(--accent);
    background: var(--accent-soft);
  }
  .metric-val { font-size: 1.7rem; font-weight: 650; line-height: 1.18; letter-spacing: -0.035em; }
  .metric-lbl { color: var(--muted); font-size: 0.82rem; margin-top: 0.1rem; }

  /* Toolbar */
  .toolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 0.9rem;
    flex-wrap: wrap;
    margin-bottom: 0.9rem;
  }
  .segmented { display: inline-flex; gap: 1.6rem; }
  .seg-btn {
    position: relative;
    display: inline-flex;
    align-items: center;
    gap: 0.5rem;
    background: transparent;
    border: 0;
    padding: 0.65rem 0;
    color: var(--muted);
    font-weight: 580;
    font-size: 1.04rem;
    cursor: pointer;
  }
  .seg-btn:hover, .seg-btn.active { color: var(--ink); }
  .seg-btn.active::after {
    content: "";
    position: absolute;
    bottom: 0;
    inset-inline: 0;
    height: 2.5px;
    border-radius: 2px;
    background: var(--accent);
  }
  .seg-count {
    font-size: 0.78rem;
    font-weight: 600;
    padding: 0.04rem 0.45rem;
    border-radius: 99px;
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
    min-block-size: 2.62rem;
    padding: 0.35rem 2.2rem 0.35rem 2.1rem;
    border-radius: 10px;
    border: 1px solid var(--line-strong);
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
    min-block-size: 2.62rem;
    padding: 0.35rem 1.75rem 0.35rem 0.75rem;
    border-radius: 10px;
    border: 1px solid var(--line-strong);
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

  #st-select { display: none; }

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
    background: transparent;
    border: 1px solid transparent;
    border-radius: 99px;
    min-height: 34px;
    padding: 0.18rem 0.78rem;
    font-size: 0.84rem;
    font-weight: 530;
    color: var(--muted);
    cursor: pointer;
  }
  .q-pill:hover { color: var(--ink); background: var(--surface); }
  .q-pill.active { background: var(--accent-soft); color: var(--accent); }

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
    padding: 1.45rem 1.6rem 1.05rem;
    overflow-wrap: anywhere;
    box-shadow: var(--shadow-sm);
    transition: border-color 0.18s ease, box-shadow 0.18s ease;
    overflow: hidden;
  }
  .card:hover { border-color: var(--line-strong); box-shadow: var(--shadow-md); }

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
  .cat-badge { color: var(--muted); font-weight: 500; padding-inline: 0.25rem; }
  .ver-badge { background: var(--accent-soft); color: var(--accent); border: 1px solid var(--accent-border); }

  .card-id {
    display: inline-flex;
    flex-wrap: wrap;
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
    font-size: 1.14rem;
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
    padding: 0.9rem 1.1rem;
    border-radius: var(--radius-md);
    background: var(--surface-subtle);
    background: color-mix(in srgb, var(--accent) 5%, var(--surface));
    overflow-wrap: anywhere;
    font-size: 0.86rem;
    line-height: 1.65;
    color: var(--ink);
  }
  .reply > div:last-child { white-space: pre-line; }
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
    margin-top: 0.65rem;
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }
  details.sample-item {
    border: 1px solid transparent;
    border-radius: var(--radius-sm);
    background: var(--surface);
    overflow: hidden;
  }
  details.sample-item[open] { border-color: var(--line-strong); }
  details.sample-item > summary {
    list-style: none;
    cursor: pointer;
    padding: 0.6rem 0.35rem;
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
    flex-shrink: 0;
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
  .empty-title { font-size: 1.22rem; font-weight: 650; color: var(--ink); }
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

  @media (max-width: 920px) {
    .hero > div { max-width: 66%; }
    .guard-portrait { width: 31%; right: 0; }
    .hero { --portrait-right: 0%; }
    .metric { padding-inline: 1rem; column-gap: 0.6rem; }
    .metric svg { width: 36px; height: 36px; padding: 8px; border-radius: 11px; }
    .quick-pills { gap: 0.12rem; }
    .q-pill { padding-inline: 0.62rem; }
    .quick-meta { margin-inline-start: auto; }
  }
  @media (max-width: 760px) {
    .topbar-inner { min-height: 3.5rem; padding-block: 0.35rem; }
    .brand-link { gap: 0.32rem; font-size: 1.06rem; }
    .brand-logo { width: 32px; height: 32px; }
    .hero { padding-block: 1.7rem 1.25rem; min-height: 186px; }
    .hero h1 { font-size: 1.95rem; }
    .hero-lead { font-size: clamp(0.8rem, 3.6vw, 0.92rem); margin-top: 0.62rem; text-wrap: pretty; }
    .policy { margin-top: 0.55rem; font-size: 0.82rem; }
    .policy summary { gap: 0.28rem; }
    .policy summary svg { width: 16px; }
    .hero:has(.policy[open]) > div { max-width: 100%; }
    .hero:has(.policy[open]) .guard-portrait { visibility: hidden; }
    .guard-portrait { width: 35%; height: auto; max-height: 180px; right: 0; }
    .metrics { padding-block: 1rem; border-radius: 16px; margin-bottom: 1.15rem; }
    .metric { display: block; text-align: center; padding: 0; }
    .metric svg { display: none; }
    .metric-val { font-size: 1.33rem; overflow-wrap: anywhere; }
    .metric-lbl { font-size: 0.72rem; }
    .toolbar { align-items: stretch; margin-bottom: 0.6rem; }
    .segmented { width: 100%; gap: 1.35rem; }
    .controls { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0.55rem; }
    .search-wrap { max-width: none; grid-column: 1 / -1; }
    .search-kbd, .smp-sub, .quick-pills { display: none; }
    .search-input { padding-inline-end: 0.6rem; font-size: 16px; }
    .search-input::placeholder { font-size: 0.9rem; }
    #st-select { display: block; }
    .filter-select { width: 100%; font-size: 0.88rem; }
    .quick-meta { justify-content: space-between; width: 100%; }
    .card { padding: 1rem 1rem 0.65rem; border-radius: 16px; }
    .card-title { font-size: 1.05rem; }
    .reply { padding: 0.8rem; }
    .card-id { font-size: 0.73rem; justify-content: space-between; width: 100%; }
    .meta-row { font-size: 0.74rem; }
    .callout { gap: 0.65rem; padding: 0.9rem; }
    .callout-sprite { width: 42px; height: 42px; }
    .reply-head { flex-wrap: wrap; }
    .kv-grid { grid-template-columns: 1fr; }
  }
  @media (max-width: 540px) {
    .brand-sep, .brand-sub { display: none; }
    .nav-right { font-size: 0.82rem; }
    .container, .topbar-inner { padding-inline: calc(1rem + env(safe-area-inset-left, 0px)) calc(1rem + env(safe-area-inset-right, 0px)); }
  }
  @media (forced-colors: active) {
    .card, .metrics, .badge, .reply, details.sample-item { border: 1px solid CanvasText; }
    .seg-btn.active, .q-pill.active { outline: 2px solid Highlight; }
  }
  .hidden { display: none !important; }
</style>
</head>
<body>
<header class="topbar">
  <div class="topbar-inner">
    <a class="brand-link" href="https://bako.run" rel="noopener">
      <img class="brand-logo" src="/assets/bako-chan/bako-logo-winter.webp?v=20261225-logo" alt="" width="38" height="38" onerror="this.hidden=true" />
      <span>Bako</span>
      <span class="brand-sep">/</span>
      <span class="brand-sub">社区</span>
    </a>
    <nav class="nav-right" aria-label="站点导航">
      <a class="nav-link" href="https://bako.run" rel="noopener">官网</a>
      <a class="nav-link" href="https://github.com/Tiggy-Chan/bako" target="_blank" rel="noopener">GitHub</a>
      <button type="button" class="theme-btn" id="theme-toggle" aria-label="切换深浅色主题">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true"><circle cx="8" cy="8" r="5.5"/><path d="M8 2.5a5.5 5.5 0 0 1 0 11z" fill="currentColor" stroke="none"/></svg>
        <span id="theme-label">自动</span>
      </button>
    </nav>
  </div>
  <div class="scroll-progress" id="scroll-progress" aria-hidden="true"></div>
</header>

<main class="container">
  <section class="hero">
    <div>
      <h1>反馈与许愿</h1>
      <p class="hero-lead">感谢每一位上传日志的朋友。</p>
      <details class="policy">
        <summary><svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M12 22s8-3 8-11V5l-8-3-8 3v6c0 8 8 11 8 11ZM8.5 11.5l2.5 2.5 4.5-4.5"/></svg>哪些信息会公开？</summary>
        <p>你同意上传后，Bako 会先在手机上脱敏。公开的诊断日志可能包含机型、系统版本、错误信息和你填写的备注。请别在备注里留下个人信息。</p>
        <p>相同问题按指纹合并。许愿经审核后公开。这个页面仅供查看，你可以在 Bako 的设置里提交反馈，在「我的反馈进度」查看本机的记录和回复。</p>
      </details>
    </div>
    <img class="guard-portrait" src="/assets/bako-chan/bako-steward.webp?v=20261225-winter" alt="拿着记录板的 Bako 酱" width="1000" height="1333" onerror="this.hidden=true" />
  </section>

  <section class="metrics" id="metrics" aria-label="统计概览">
    <div class="metric">
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M6 3h8l5 5v13H5V3h1Zm8 0v6h5M9 13h6M9 17h4"/></svg>
      <div class="metric-val" data-stat="total_logs">—</div>
      <div class="metric-lbl">日志总数</div>
    </div>
    <div class="metric">
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M8 2.5h8A2 2 0 0 1 18 4.5v15a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2v-15a2 2 0 0 1 2-2ZM11 18.5h2"/></svg>
      <div class="metric-val" data-stat="unique_devices">—</div>
      <div class="metric-lbl">涉及机型</div>
    </div>
    <div class="metric">
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M21 12a9 9 0 1 1-9-9m4 1 1.2.7m2.3 2.2.6 1.1M12 7.5V12l3 2"/></svg>
      <div class="metric-val" data-stat="in_progress_issues">—</div>
      <div class="metric-lbl" title="排查中和修复中的问题">跟进中</div>
    </div>
    <div class="metric">
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM8 12l3 3 5-6"/></svg>
      <div class="metric-val" data-stat="fixed_issues">—</div>
      <div class="metric-lbl">已修复</div>
    </div>
  </section>

  <div class="toolbar">
    <div class="segmented" role="tablist" aria-label="视图切换">
      <button type="button" class="seg-btn active" role="tab" aria-selected="true" id="logs-tab" aria-controls="logs-panel" data-tab="logs">
        <span>问题追踪</span>
        <span class="seg-count" id="tab-logs-count">—</span>
      </button>
      <button type="button" class="seg-btn" role="tab" aria-selected="false" tabindex="-1" id="wishes-tab" aria-controls="wishes-panel" data-tab="wishes">
        <span>许愿墙</span>
        <span class="seg-count" id="tab-wishes-count">—</span>
      </button>
    </div>

    <div class="controls" id="logs-controls">
      <div class="search-wrap">
        <svg class="search-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true">
          <circle cx="7" cy="7" r="4.8"></circle>
          <path d="M10.8 10.8L14 14" stroke-linecap="round"></path>
        </svg>
        <input type="search" id="search-input" class="search-input" placeholder="搜索机型、报错或指纹" aria-label="搜索日志" />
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
      <select id="st-select" class="filter-select" aria-label="按处理状态筛选"></select>
    </div>
  </div>

  <section id="logs-panel" role="tabpanel" aria-labelledby="logs-tab">
    <div class="quick-row">
      <div class="quick-pills" role="group" aria-label="快速状态筛选">
        <button type="button" class="q-pill active" aria-pressed="true" data-qst="all">全部</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="received">已收到</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="triaging">排查中</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="fixing">修复中</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="fixed">已修复</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="env_or_usage">环境与用法</button>
        <button type="button" class="q-pill" aria-pressed="false" data-qst="wontfix">暂不处理</button>
      </div>
      <div class="quick-meta">
        <span id="result-summary" role="status">正在加载…</span>
        <button type="button" id="reset-filters" class="reset-link hidden">清除筛选</button>
      </div>
    </div>
    <div class="list" id="logs-list">
      <div class="skeleton"></div>
      <div class="skeleton"></div>
    </div>
  </section>

  <section id="wishes-panel" role="tabpanel" aria-labelledby="wishes-tab" class="hidden">
    <div class="callout">
      <img class="callout-sprite" src="/assets/bako-chan/happy.webp?v=20261225-winter" alt="Bako 酱" onerror="this.style.display='none'" />
      <div>
        <div class="callout-title">有想加的功能？</div>
        <div class="callout-desc">打开 Bako 设置里的反馈页面，点「提交许愿」。审核通过后，愿望会出现在这里。</div>
      </div>
    </div>
    <div class="list" id="wishes-list"></div>
  </section>

  <footer>
    <div class="footer-row">
      <span id="footer-policy"></span>
      <span id="footer-updated"></span>
    </div>
    <div>这里展示正式版的脱敏日志和已审核的愿望。过期记录不再公开。</div>
  </footer>
</main>

<script>
const SEV_LABELS = { p0: "P0 紧急", p1: "P1 高", p2: "P2 中", p3: "P3 低", env: "环境/用法", pending: "待分级" };
const ST_LABELS = {
  fixed: "已修复", fixing: "修复中", triaging: "排查中", env_or_usage: "环境与用法", wontfix: "暂不处理", received: "已收到",
  evaluating: "评估中", planned: "已采纳", shipped: "已上线", declined: "暂不计划"
};
const CAT_LABELS = {
  chat: "本地对话", llm: "本地对话", image: "图像生成", enhance: "图像增强", music: "音乐生成",
  video: "视频生成", speech: "语音", transcribe: "转写", decision: "决策", kb: "知识库",
  download: "模型下载", runtime: "运行时", crash: "崩溃", crash_exit: "异常退出", settings: "设置", feature: "功能建议", ux: "体验优化", model: "模型支持"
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
  document.getElementById("theme-label").textContent = map[themeMode] || "自动";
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
  return rawText.replace(/("(?:\\.|[^"\\])*")(:)?|\b(true|false|null)\b|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)|[<>&]/g,
    (value, str, colon, bool, num) => {
      if (!str && !bool && !num) return esc(value);
      if (colon) return `<span class="jk">${esc(str)}</span>:`;
      if (str) {
        const marked = esc(str).replace(/\[REDACTED[A-Z0-9_]*\]/g, r => `<span class="jred">${r}</span>`);
        return `<span class="js">${marked}</span>`;
      }
      return `<span class="${bool ? "jb" : "jn"}">${esc(value)}</span>`;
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

function renderMetrics() {
  const stats = DATA.stats || {};
  document.querySelectorAll("[data-stat]").forEach(el => {
    el.textContent = stats[el.dataset.stat] ?? "—";
  });
  document.getElementById("tab-logs-count").textContent = DATA.issues.length;
  document.getElementById("tab-wishes-count").textContent = DATA.wishes.length;
}

// Index by the original issue, never by the filtered list position.
function renderSamples(issueIndex) {
  const samples = DATA.issues[issueIndex].samples;
  if (!Array.isArray(samples) || !samples.length) return "";
  const triggers = { manual: "手动提交", auto_exit: "异常退出", auto_runtime: "运行报错" };
  return '<div class="samples-wrap">' + samples.map((smp, idx) => `<details class="sample-item" data-issue="${issueIndex}" data-sample="${idx}">
    <summary>
      <span class="smp-main">脱敏日志 #${idx + 1}</span>
      <span>${esc(smp.device || "Android")} · v${esc(smp.app_version || "?")} · ${esc(triggers[smp.trigger] || smp.trigger || "未知")}</span>
      <span class="smp-sub">${esc(fmtDate(smp.received_at))}</span>
    </summary>
  </details>`).join("") + "</div>";
}

// Defer JSON formatting and highlighting until the reader opens a sample.
document.getElementById("logs-list").addEventListener("toggle", event => {
  const item = event.target;
  if (!item.matches("details.sample-item") || !item.open || item.querySelector(".sample-body")) return;
  const smp = DATA.issues[item.dataset.issue].samples[item.dataset.sample];
  const ramStr = smp.total_ram_mb ? `${(smp.total_ram_mb / 1024).toFixed(1)} GB（可用 ${Math.round((smp.avail_ram_mb || 0) / 1024 * 10) / 10} GB）` : "未知";
  const accels = [smp.hexagon_available ? "Hexagon" : "", smp.vulkan_available ? "Vulkan" : "", smp.opencl_available ? "OpenCL" : ""].filter(Boolean).join(" / ") || "CPU";
  item.insertAdjacentHTML("beforeend", `<div class="sample-body">
        <div class="kv-grid">
          <div><div class="kv-k">机型 / 系统</div><div class="kv-v">${esc(smp.device || "-")} · Android ${esc(smp.android_release || smp.android_sdk || "-")}</div></div>
          <div><div class="kv-k">芯片平台</div><div class="kv-v">${esc(smp.soc_model || "-")}</div></div>
          <div><div class="kv-k">内存状态</div><div class="kv-v">${esc(ramStr)}</div></div>
          <div><div class="kv-k">推理后端 / 能力</div><div class="kv-v">${esc(smp.active_backend || "-")} (${esc(accels)})</div></div>
        </div>
        <div class="raw-bar">
          <span>脱敏后的 JSON</span>
          <button type="button" class="copy-btn" data-copy-json="1">复制 JSON</button>
        </div>
        <pre class="raw-json">${highlightJson(JSON.stringify(smp, null, 2))}</pre>
      </div>`);
}, true);

const statusSelect = document.getElementById("st-select");
document.querySelectorAll("[data-qst]").forEach(btn => {
  const value = btn.dataset.qst;
  statusSelect.add(new Option(value === "all" ? "全部状态" : btn.textContent, value));
});
statusSelect.addEventListener("change", () => {
  stFilter = statusSelect.value;
  syncQuickPills();
  if (DATA) renderLogs();
});

function syncQuickPills() {
  statusSelect.value = stFilter;
  document.querySelectorAll("[data-qst]").forEach(btn => {
    const active = btn.dataset.qst === stFilter;
    btn.classList.toggle("active", active);
    btn.setAttribute("aria-pressed", String(active));
  });
}

function renderLogs() {
  const all = Array.isArray(DATA.issues) ? DATA.issues : [];
  const q = searchQuery.trim().toLowerCase();
  const list = all.map((_, idx) => idx).filter(idx => {
    const i = all[idx];
    if (sevFilter !== "all" && i.severity !== sevFilter) return false;
    if (stFilter !== "all" && i.status !== stFilter) return false;
    if (q) {
      const hay = [
        i.fingerprint, "#" + i.fingerprint, i.title, i.error, i.reply, safeCat(i.category, ""), i.category,
        ...(i.versions || []).map(v => "v" + v),
        ...(i.devices || []).map(d => d.name),
        // The feed lists only the most frequent devices. Recent samples can include others.
        ...(i.samples || []).flatMap(s => [s.device, s.error, "v" + (s.app_version || "")])
      ].join(" ").toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });

  const filtered = sevFilter !== "all" || stFilter !== "all" || q.length > 0;
  document.getElementById("reset-filters").classList.toggle("hidden", !filtered);
  document.getElementById("result-summary").textContent = filtered
    ? `${list.length} / ${all.length} 个问题`
    : "按严重程度和上报次数排序";

  const el = document.getElementById("logs-list");
  if (!list.length) {
    el.innerHTML = filtered
      ? `<div class="empty"><img class="empty-sprite" src="/assets/bako-chan/sleepy.webp?v=20261225-winter" alt="" onerror="this.style.display='none'" /><div class="empty-title">没找到匹配的问题</div><div class="empty-sub">试试其他关键词，或清除筛选。</div></div>`
      : `<div class="empty"><img class="empty-sprite" src="/assets/bako-chan/idle.webp?v=20261225-winter" alt="" onerror="this.style.display='none'" /><div class="empty-title">暂无公开日志</div><div class="empty-sub">新的脱敏日志会显示在这里。</div></div>`;
    return;
  }

  el.innerHTML = list.map(idx => {
    const i = all[idx];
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
        <span class="reply-lbl">开发者回复</span>
        ${i.updated_at ? `<span class="reply-time">更新于 ${esc(fmtDate(i.updated_at))}</span>` : ""}
      </div>
      <div>${esc(i.reply)}</div>
    </div>` : "";

    return `<article class="card">
      <div class="card-top">
        <div class="badges">
          <span class="badge sev-${sevKey}">${esc(SEV_LABELS[sevKey])}</span>
          <span class="badge st-${stKey}"><span class="badge-dot" aria-hidden="true"></span>${esc(ST_LABELS[stKey])}</span>
          <span class="badge cat-badge">${esc(catLabel)}</span>
          ${verHtml}
        </div>
        <div class="card-id">
          <span>${esc(i.count)} 份日志 · ${esc(i.device_count)} 款机型</span>
          <span class="fp-code">#${esc(i.fingerprint)}</span>
        </div>
      </div>
      <h2 class="card-title">${esc(i.title)}</h2>
      <div class="meta-row">
        <div class="device-chips">${devChips}</div>
        <span>最近收到 ${esc(fmtDate(i.last_seen))}</span>
        <span>还将公开约 ${esc(i.remaining_public_days)} 天</span>
      </div>
      ${replyHtml}
      ${renderSamples(idx)}
    </article>`;
  }).join("");
}

function renderWishes() {
  const list = Array.isArray(DATA.wishes) ? DATA.wishes : [];
  const el = document.getElementById("wishes-list");
  if (!list.length) {
    el.innerHTML = `<div class="empty">
      <img class="empty-sprite" src="/assets/bako-chan/happy.webp?v=20261225-winter" alt="" onerror="this.style.display='none'" />
      <div class="empty-title">暂无公开的愿望</div>
    </div>`;
    return;
  }
  el.innerHTML = list.map(w => {
    const stKey = safeSt(w.status);
    const verHtml = w.fixed_version ? `<span class="badge ver-badge">目标版本 ${esc(w.fixed_version)}</span>` : "";
    const catLabel = safeCat(w.category, "功能建议");
    const replyHtml = w.reply ? `<div class="reply">
      <div class="reply-head">
        <span class="reply-lbl">开发者回复</span>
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
      b.tabIndex = on ? 0 : -1;
      b.setAttribute("aria-selected", on ? "true" : "false");
    });
    document.getElementById("logs-panel").classList.toggle("hidden", activeTab !== "logs");
    document.getElementById("wishes-panel").classList.toggle("hidden", activeTab !== "wishes");
    document.getElementById("logs-controls").classList.toggle("hidden", activeTab !== "logs");
  }
});

document.querySelector('[role="tablist"]').addEventListener("keydown", e => {
  if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(e.key)) return;
  e.preventDefault();
  const tabs = [...e.currentTarget.querySelectorAll("[role=tab]")];
  const next = e.key === "Home" ? tabs[0] : e.key === "End" ? tabs[1] : tabs.find(t => t !== e.target);
  next.click();
  next.focus();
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
document.getElementById("search-input").addEventListener("input", e => { searchQuery = e.target.value; if (DATA) renderLogs(); });
document.getElementById("reset-filters").addEventListener("click", () => {
  sevFilter = "all"; stFilter = "all"; searchQuery = "";
  document.getElementById("sev-select").value = "all";
  document.getElementById("search-input").value = "";
  syncQuickPills();
  if (DATA) renderLogs();
});

const progEl = document.getElementById("scroll-progress");
if (progEl) {
  window.addEventListener("scroll", () => {
    const max = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    progEl.style.transform = `scaleX(${Math.max(0, Math.min(1, window.scrollY / max))})`;
  }, { passive: true });
}

async function loadFeed() {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 15000);
  try {
    const response = await fetch("/v1/public", { signal: controller.signal });
    if (!response.ok) throw new Error("Unavailable");
    const d = await response.json();
    if (!Array.isArray(d?.issues) || !Array.isArray(d?.wishes)) throw new Error("Unexpected feed");
    DATA = d;
    renderMetrics();
    renderLogs();
    renderWishes();
    const p = d.policy || {};
    document.getElementById("footer-policy").textContent =
      `未关闭的问题公开 ${p.open_public_days ?? 60} 天，已关闭的问题公开 ${p.resolved_public_days ?? 30} 天。App 回执保留 ${p.receipt_retention_days ?? 180} 天。`;
    document.getElementById("footer-updated").textContent = `更新于 ${fmtFullDate(d.generated_at)}`;
  } catch {
    DATA = null;
    document.getElementById("result-summary").textContent = "";
    for (const name of ["logs", "wishes"]) {
      const list = document.getElementById(name + "-list");
      list.innerHTML = `<div class="empty" role="alert">
        <div class="empty-title">暂时无法加载，稍后再试。</div>
        <button type="button" class="copy-btn">重新加载</button>
      </div>`;
      list.querySelector("button").addEventListener("click", () => {
        document.querySelectorAll(".list").forEach(el => el.innerHTML = '<div class="skeleton" role="status">正在加载…</div>');
        loadFeed();
      });
    }
  } finally {
    clearTimeout(timeout);
  }
}

loadFeed();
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
