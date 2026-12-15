# Bako Privacy-Safe Diagnostics Relay (`logs.bako.run`)

Zero-dependency Node.js (Node 20+) receiver for `POST https://logs.bako.run/v1/diagnostics`.

## Security & Privacy Guarantees
- **256 KB** strict payload cap and schema allowlist (`schema_version = 1`).
- **No raw IP storage**: rate-limiting uses an in-memory salted hourly hash (`12 req / 10 min`).
- **Defense-in-depth redaction**: strips API keys, tokens, emails, and user home paths on the server even though the Android client already redacts them.
- **Fingerprint deduplication**: groups repeat errors by `fingerprint`, keeps at most 3 samples per fingerprint, and prunes samples older than 30 days.
- **Optional private GitHub relay**: set `GITHUB_TOKEN` + `GITHUB_PRIVATE_REPO` to open a private issue **only once per new fingerprint**.

## Quick Deployment

```bash
PORT=8787 DATA_DIR=/var/lib/bako-diagnostics node tools/diagnostics-relay/server.mjs
```

### Nginx Reverse Proxy Snippet
```nginx
location = /v1/diagnostics {
    client_max_body_size 256k;
    proxy_pass http://127.0.0.1:8787/v1/diagnostics;
    proxy_set_header X-Forwarded-For $remote_addr;
}
```
