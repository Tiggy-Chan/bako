# Bako Desktop (macOS Apple Silicon MVP)

Native C++17 macOS command-line chat runtime and local OpenAI + Streamable HTTP MCP server built directly on top of [`runtime/core/`](../runtime/core/) (`bako_core`) and `third_party/llama.cpp` with Apple Metal GPU acceleration (`GGML_METAL=ON`, `GGML_METAL_EMBED_LIBRARY=ON`).

## Build (macOS Apple Silicon)

Ensure the `third_party/llama.cpp` submodule is initialized (`git submodule update --init third_party/llama.cpp`), then configure and build out-of-tree:

```bash
cmake -S desktop -B /tmp/bako-desktop-build -DCMAKE_BUILD_TYPE=Release
nice -n 19 cmake --build /tmp/bako-desktop-build -j4 --target bako-desktop bako_core_plan_test
```

> If building from a git worktree without checked-out submodules, pass `-DBAKO_LLAMA_CPP_DIR=<path/to/third_party/llama.cpp>`.

## Modes

### 1. Self-Test

Verifies Apple Metal / CPU runtime detection, `omni::plan` invariants, and all 6 sandboxed workspace tools (including path-traversal and symlink-escape rejection):

```bash
/tmp/bako-desktop-build/bako-desktop --self-test
```

### 2. Local GGUF Chat CLI

Streams tokens to `stdout` using `omni::LlamaChatSession` (auto-offloads to Apple Metal on macOS):

```bash
/tmp/bako-desktop-build/bako-desktop chat \
  --model /path/to/model.gguf \
  --prompt "Summarize C++17 move semantics in 3 bullet points." \
  --effort medium \
  --ctx 8192
```

Supported `--effort` levels: `off`, `low`, `medium`, `high`, `xhigh`.

### 3. Local API + Streamable HTTP MCP Server

Starts an HTTP/1.1 server using pure POSIX sockets and `nlohmann::json` (zero external dependencies):

```bash
/tmp/bako-desktop-build/bako-desktop serve \
  --port 11435 \
  --workspace /path/to/workspace \
  [--model /path/to/model.gguf]
```

Endpoints:
- `GET /health` — service status, platform, active backend (`metal` / `cpu`), GPU device name, loaded model, and canonical workspace root.
- `GET /v1/models` — OpenAI-compatible list of loaded GGUF models.
- `POST /v1/chat/completions` — OpenAI-compatible local chat completions backed by `omni::LlamaChatSession` (returns HTTP 400 if started without `--model`).
- `POST /mcp` — Streamable HTTP MCP JSON-RPC 2.0 (`2025-03-26` & `2024-11-05`):
  - `initialize` (issues `Mcp-Session-Id` & `MCP-Protocol-Version`)
  - `notifications/initialized` (HTTP `202 Accepted`)
  - `ping`
  - `tools/list`
  - `tools/call`: `list_local_capabilities`, `list_files`, `read_file`, `write_file`, `edit_file`, `grep_search`, `delete_file` (all file operations enforce canonical-path + symlink containment inside `--workspace`).
- `DELETE /mcp` — closes an active MCP session (HTTP `204 No Content`).
