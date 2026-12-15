#!/usr/bin/env node
/**
 * Zero-dependency privacy-safe diagnostics relay for Bako (`POST /v1/diagnostics`).
 *
 * Usage:
 *   PORT=8787 DATA_DIR=./diagnostics_data node tools/diagnostics-relay/server.mjs
 */

import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || "127.0.0.1";
const DATA_DIR = path.resolve(process.env.DATA_DIR || "./diagnostics_data");
const MAX_BODY_BYTES = 256 * 1024;
const RATE_LIMIT_WINDOW_MS = 10 * 60 * 1000;
const RATE_LIMIT_MAX_REQ = 12;
const RETENTION_MS = 30 * 24 * 60 * 60 * 1000;
const MAX_SAMPLES_PER_FP = 3;
const GITHUB_TOKEN = process.env.GITHUB_TOKEN || "";
const GITHUB_PRIVATE_REPO = process.env.GITHUB_PRIVATE_REPO || "";

fs.mkdirSync(DATA_DIR, { recursive: true });
const INDEX_PATH = path.join(DATA_DIR, "index.json");
const SALT = crypto.randomBytes(16).toString("hex");
const rateMap = new Map();

function loadIndex() {
  try {
    return JSON.parse(fs.readFileSync(INDEX_PATH, "utf8"));
  } catch {
    return { fingerprints: {} };
  }
}

function saveIndex(index) {
  const tmp = `${INDEX_PATH}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(index, null, 2), "utf8");
  fs.renameSync(tmp, INDEX_PATH);
}

function redactText(input) {
  if (typeof input !== "string" || !input) return "";
  return input
    .replace(/-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g, "[REDACTED_KEY]")
    .replace(/(Authorization\s*[:=]\s*Bearer\s+)([^\s"'`,;]+)/gi, "$1[REDACTED]")
    .replace(/(x-api-key\s*[:=]\s*)([^\s"'`,;]+)/gi, "$1[REDACTED]")
    .replace(/(?<![A-Za-z0-9_-])sk-ant-[A-Za-z0-9_-]{12,}/g, "[REDACTED]")
    .replace(/(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{12,}/g, "[REDACTED]")
    .replace(/(?<![A-Za-z0-9_])hf_[A-Za-z0-9]{12,}/g, "[REDACTED]")
    .replace(/(?<![A-Za-z0-9_])(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})/g, "[REDACTED]")
    .replace(/(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{20,}/g, "[REDACTED]")
    .replace(/\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g, "[REDACTED_EMAIL]")
    .replace(/\/(?:Users|home)\/[^/\s"'<>`]+\//g, "/[REDACTED]/");
}

function checkRateLimit(req) {
  const ip = String(req.headers["x-forwarded-for"] || req.socket.remoteAddress || "unknown").split(",")[0].trim();
  const hourBucket = Math.floor(Date.now() / (60 * 60 * 1000));
  const key = crypto.createHash("sha256").update(`${SALT}:${hourBucket}:${ip}`).digest("hex").slice(0, 16);
  const now = Date.now();
  const arr = (rateMap.get(key) || []).filter((ts) => now - ts < RATE_LIMIT_WINDOW_MS);
  if (arr.length >= RATE_LIMIT_MAX_REQ) return false;
  arr.push(now);
  rateMap.set(key, arr);
  if (rateMap.size > 4096) rateMap.clear();
  return true;
}

function pruneExpiredSamples() {
  const cutoff = Date.now() - RETENTION_MS;
  try {
    for (const name of fs.readdirSync(DATA_DIR)) {
      if (!name.startsWith("sample_") || !name.endsWith(".json")) continue;
      const full = path.join(DATA_DIR, name);
      if (fs.statSync(full).mtimeMs < cutoff) fs.unlinkSync(full);
    }
  } catch {}
}

async function createPrivateGitHubIssue(entry, sample) {
  if (!GITHUB_TOKEN || !GITHUB_PRIVATE_REPO) return;
  try {
    const resp = await fetch(`https://api.github.com/repos/${GITHUB_PRIVATE_REPO}/issues`, {
      method: "POST",
      headers: {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${GITHUB_TOKEN}`,
        "Content-Type": "application/json",
        "User-Agent": "Bako-Diagnostics-Relay/1",
      },
      body: JSON.stringify({
        title: `[${sample.category}] ${sample.title.slice(0, 96)} (#${entry.fingerprint})`,
        body: `${sample.summary_markdown}\n\n---\nFingerprint: \`${entry.fingerprint}\` · Trigger: \`${sample.trigger}\``,
        labels: ["auto-diagnostics", sample.category].slice(0, 4),
      }),
    });
    if (resp.ok) {
      const created = await resp.json();
      entry.github_issue_url = created.html_url || "";
    }
  } catch {}
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Content-Length": Buffer.byteLength(body) });
  res.end(body);
}

const server = http.createServer((req, res) => {
  if (req.method === "GET" && req.url === "/health") {
    return sendJson(res, 200, { ok: true, service: "bako-diagnostics-relay" });
  }
  if (req.method !== "POST" || req.url !== "/v1/diagnostics") {
    return sendJson(res, 404, { error: "not_found" });
  }
  if (!checkRateLimit(req)) {
    return sendJson(res, 429, { error: "rate_limited" });
  }

  let total = 0;
  const chunks = [];
  req.on("data", (chunk) => {
    total += chunk.length;
    if (total > MAX_BODY_BYTES) {
      res.writeHead(413, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ error: "payload_too_large" }));
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });

  req.on("end", async () => {
    if (res.writableEnded) return;
    let body;
    try {
      body = JSON.parse(Buffer.concat(chunks).toString("utf8"));
    } catch {
      return sendJson(res, 400, { error: "invalid_json" });
    }
    if (!body || typeof body !== "object" || Number(body.schema_version) !== 1) {
      return sendJson(res, 400, { error: "unsupported_schema" });
    }

    const fp = String(body.fingerprint || "").replace(/[^0-9a-f]/gi, "").slice(0, 32) ||
      crypto.createHash("sha256").update(`${body.app_version}|${body.category}|${body.error}`).digest("hex").slice(0, 16);

    const sanitized = {
      received_at: new Date().toISOString(),
      fingerprint: fp,
      trigger: String(body.trigger || "manual").slice(0, 24),
      app_version: String(body.app_version || "unknown").slice(0, 32),
      app_version_code: Number(body.app_version_code || 0),
      android_sdk: Number(body.android_sdk || 0),
      android_release: String(body.android_release || "").slice(0, 24),
      device_brand: String(body.device_brand || "").slice(0, 48),
      device_model: String(body.device_model || "").slice(0, 64),
      soc_model: String(body.soc_model || "").slice(0, 64),
      primary_abi: String(body.primary_abi || "").slice(0, 24),
      total_ram_mb: Number(body.total_ram_mb || 0),
      avail_ram_mb: Number(body.avail_ram_mb || 0),
      active_backend: String(body.active_backend || "").slice(0, 32),
      category: String(body.category || "runtime").replace(/[^a-z0-9_-]/gi, "").slice(0, 32) || "runtime",
      title: redactText(String(body.title || "Diagnostics Report")).slice(0, 140),
      error: redactText(String(body.error || "")).slice(0, 500),
      note: redactText(String(body.note || "")).slice(0, 800),
      summary_markdown: redactText(String(body.summary_markdown || "")).slice(0, 8000),
      exit_reasons: Array.isArray(body.exit_reasons) ? body.exit_reasons.slice(0, 3) : [],
    };

    const index = loadIndex();
    const isNew = !index.fingerprints[fp];
    const entry = index.fingerprints[fp] || {
      fingerprint: fp,
      first_seen: sanitized.received_at,
      last_seen: sanitized.received_at,
      count: 0,
      category: sanitized.category,
      title: sanitized.title,
      samples: [],
    };
    entry.count += 1;
    entry.last_seen = sanitized.received_at;

    const sampleFile = `sample_${fp}_${Date.now()}.json`;
    fs.writeFileSync(path.join(DATA_DIR, sampleFile), JSON.stringify(sanitized, null, 2), "utf8");
    entry.samples.push(sampleFile);
    while (entry.samples.length > MAX_SAMPLES_PER_FP) {
      const oldest = entry.samples.shift();
      try { fs.unlinkSync(path.join(DATA_DIR, oldest)); } catch {}
    }

    if (isNew) await createPrivateGitHubIssue(entry, sanitized);
    index.fingerprints[fp] = entry;
    saveIndex(index);
    pruneExpiredSamples();

    return sendJson(res, 200, { ok: true, fingerprint: fp, count: entry.count, deduplicated: !isNew });
  });
});

server.listen(PORT, HOST, () => {
  console.log(`[bako-diagnostics-relay] listening on http://${HOST}:${PORT}/v1/diagnostics`);
});
