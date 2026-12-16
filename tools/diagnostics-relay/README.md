# Bako Privacy-Safe Diagnostics & Transparency Hub (`logs.bako.run`)

Zero-dependency Python 3 (`collector.py`) backend and read-only public transparency page for Bako diagnostics and the community Wish Wall.

## Security & Privacy Guarantees
- **Read-only public web page (`GET /`)**: Displays redacted logs verbatim alongside severity/status badges and developer replies, with **no web upload forms** to prevent browser/script spam.
- **App-only submission with anti-spam defenses**:
  - `POST /v1/diagnostics` (`<= 128 KiB`) and `POST /v1/wishes` (`<= 16 KiB`) enforce **16-bit SHA-256 Hashcash PoW** (`X-Bako-Pow-Ts`, `X-Bako-Pow-Nonce`), device metadata validation, and salted hourly IP-hash rate limits.
  - Hard disk quota circuit breaker (**150 MiB** diagnostics / **20 MiB** wishes) protects server storage from exhaustion.
  - Nginx sets `access_log off;` and keeps `/v1/admin/*` strictly localhost-only.
- **Per-device private receipt sync (`POST /v1/status`)**: Each upload returns a unique `id` + 128-bit `receipt_token` stored only on that phone (server stores only `SHA-256(receipt_token)`). Devices only sync status & replies for their own verified receipts — zero cross-device leakage.
- **Defense-in-depth redaction**: Strips API keys, Bearer/HF/GitHub/Google/local tokens, PEM private keys, emails, home/workspace paths, RFC1918 & RFC2544 (`198.18/15`) private IPs, and non-allowlisted private socket hostnames.
- **Public expiration & local archival (`archive_local.py`)**: Open issues display publicly for 60 days; resolved/replied issues display for 30 days before automatically retiring from the web listing (metadata receipts remain 180 days for returning apps). `archive_local.py` mirrors all logs additively to a local archive directory, organizes by release version (`manifest.json`, `summary.md`, `.tar.gz`), and separates internal dev logs.

## Quick Commands

```bash
# Run server locally
BAKO_DIAG_PORT=19876 BAKO_DIAG_DATA_DIR=./diagnostics_data python3 tools/diagnostics-relay/collector.py

# Mirror & organize release archives locally (optional --baidu-dir for cloud backup)
python3 tools/diagnostics-relay/archive_local.py --archive-dir ~/Archives/bako-diagnostics
```
