---
name: bako-local-multimodal
description: Connect external coding agents (Claude Code, Codex, pi, dsh-Go) to Bako's on-device Streamable HTTP MCP server (`POST /mcp`) and OpenAI/Anthropic local API to invoke 8 offline AI modalities (Chat, Decision, Image/Upscale/Cutout, Music, Video, Voice TTS/Clone, ASR, OCR), local SQLite RAG, and sandboxed workspace file tools running directly on an Android phone.
---

# Bako On-Device Multimodal MCP Skill

Use this skill when connecting an external coding or desktop agent to **Bako** (`com.tiggy.bako`) running on an Android phone over USB (`adb forward`) or local LAN.

## 1. Prerequisites & Transport Setup

1. Open **Bako** on the phone -> **Settings** -> **Local API** -> turn on the server (default port `11435`).
2. For USB loopback (recommended, zero LAN exposure):
   ```bash
   adb forward tcp:11435 tcp:11435
   curl -s http://127.0.0.1:11435/health
   ```
3. For LAN access, enable **Allow LAN access** in Bako Local API settings and replace `127.0.0.1` with the phone's LAN IPv4 address. If **Require API token** is enabled, pass `Authorization: Bearer <token>` (or `x-api-key: <token>`).

## 2. One-Line Client Registration

- **Claude Code**:
  ```bash
  claude mcp add --transport http bako http://127.0.0.1:11435/mcp
  ```
- **Codex CLI**:
  ```bash
  codex mcp add bako --url http://127.0.0.1:11435/mcp
  ```
- **pi / dsh-Go / Generic Streamable HTTP MCP Client** (`mcpServers` JSON):
  ```json
  {
    "mcpServers": {
      "bako": {
        "type": "http",
        "url": "http://127.0.0.1:11435/mcp"
      }
    }
  }
  ```

## 3. Available MCP Tools (`POST /mcp` -> `tools/list`)

Always call `list_local_capabilities` first to confirm which offline models are installed and ready on the phone before invoking heavy modalities.

### On-Device Multimodal & Reasoning Tools

| Tool | Local Modality | Key Parameters | Latency / Notes |
| :--- | :--- | :--- | :--- |
| `list_local_capabilities` | Inventory | *(none)* | Instant; returns ready models & saved voice profiles |
| `generate_image` | Diffusion Image (MOSS / Qwen-Image / SD) | `prompt*`, `width`, `height`, `steps` | ~10–60s depending on model |
| `upscale_image` | 4x Super-Resolution (Real-ESRGAN) | `image_path` | Fast (~2–5s) |
| `remove_background` | Transparent Cutout (BiRefNet-lite) | `image_path` | Fast (~1–3s) |
| `synthesize_speech` | Offline TTS & Voice Cloning (Ming-3 / LFM3) | `text*`, `language`, `voice_profile` | Fast (~2–10s) |
| `transcribe_audio` | Offline Speech-to-Text (SenseVoice ASR) | `audio_path*`, `language` | Fast (~1–5s) |
| `scan_document_ocr` | Document / Table / Formula OCR (PaddleOCR-VL) | `image_path*`, `mode` (`markdown`/`table`/`formula`/`chart`/`plain`) | Fast (~2–8s) |
| `run_decision_analysis` | Probability & Decision (Elephant-1) | `state*`, `question*` | ~5–20s |
| `search_knowledge_base` | Offline SQLite RAG | `query*`, `knowledge_base`, `top_k` | Instant (<1s) |
| `compose_music` | Offline Music Generation (YuE2-3B) | `style*`, `lyrics`, `duration_sec` | Heavy (minutes); confirm before calling |
| `generate_video` | Offline Video Generation (Wan2.2 480x832) | `prompt*`, `num_frames` (`9`/`17`/`25`) | Heavy (~3–8 min); confirm before calling |

### Sandboxed Workspace File Tools

Scoped strictly to the active Bako project workspace (`/sdcard/Download/Bako/workspaces/<project>` or app sandbox fallback). Absolute paths, `..`, and symlink escapes are blocked.

| Tool | Purpose | Key Parameters |
| :--- | :--- | :--- |
| `list_files` | List files/directories in workspace | `path`, `recursive`, `max_entries` |
| `read_file` | Read line-numbered text slices | `path*`, `start_line`, `end_line` |
| `write_file` | Create or overwrite UTF-8 text/HTML/SVG/code files | `path*`, `content*`, `overwrite` |
| `edit_file` | Exact search-and-replace with compact unified diff | `path*`, `target*`, `replacement*`, `replace_all` |
| `grep_search` | Search literal or regex across workspace files | `pattern*`, `path`, `is_regex`, `case_sensitive` |
| `delete_file` | Delete a file/directory inside workspace | `path*` (destructive; confirm first) |

## 4. Direct Protocol Smoke Test (`curl`)

```bash
# 1. Initialize MCP session
curl -i -X POST http://127.0.0.1:11435/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl","version":"1.0"}}}'

# 2. Send initialized notification (expects HTTP 202)
curl -i -X POST http://127.0.0.1:11435/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'

# 3. List tools
curl -s -X POST http://127.0.0.1:11435/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 4. Call a tool
curl -s -X POST http://127.0.0.1:11435/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_local_capabilities","arguments":{}}}'
```

## 5. Best Practices for Agents

- Always check `list_local_capabilities` before assuming a specific local model is downloaded.
- Confirm with the user before triggering `generate_video`, `compose_music`, or `delete_file`.
- For pure chat completions / coding inference using the phone's local LLM (e.g., Qwen4 1M NPU), configure the OpenAI (`/v1/chat/completions`) or Anthropic (`/v1/messages`) endpoint on the same `http://127.0.0.1:11435` host.
