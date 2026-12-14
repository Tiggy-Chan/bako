# Bako Agent-First Technical Roadmap & Architecture Decisions

> Living engineering roadmap defining Bako's transition from a multi-workspace local AI client to an **Agent-First on-device multimodal operating environment**.

---

## 1. Product Philosophy: Agent-First Unified Entry

- **Single Conversational Entry (Muse / Doubao Style)**: The default interaction is a unified Agent-First conversation (`agent_mode_enabled = true` by default). Users describe what they want in plain language; the active LLM brain (local GGUF/MNN or optional HTTPS cloud brain) autonomously decides whether to reply directly or orchestrate tools.
- **Maximum Safe App Operability**: Beyond the 8 local multimodal engines, SQLite RAG, Decision (Elephant-1), and sandboxed project workspace tools, Bako exposes first-class **App Self-Control Tools** (`AgentAppController`):
  - `inspect_app_settings` / `update_app_settings` (compute backends, KV precision, context budget, threads, mirror source, theme)
  - `list_downloadable_models` / `download_model` (approval-gated verified resumable downloads)
  - `prepare_diagnostics_report` (strictly redacted local diagnostics preview & `.zip` for user review before sharing/submitting)
- **Built-In Harness Self-Awareness (`SKILL.md`)**: Bundled `app/src/main/assets/skills/bako-agent-harness/SKILL.md` is automatically discovered and merged with workspace skills via `AgentSkillLoader`, giving compact local models (3B+) concise upfront awareness without bloating context.
- **Chronological Multi-Step Execution Timeline**: `AgentTimelineEntry` preserves exact step order (`Reasoning -> Prose -> ToolCall(success/error/denied) -> Post-Tool Reasoning -> Final Answer`), persisted across restarts so post-tool thinking never collapses into round 1.

---

## 2. Curated Default Model Strategy (Long-Term HF Frontier Tracking)

Bako maintains a lean, hand-verified default model lineup pinned to exact Hugging Face commit SHAs and SHA-256 digests (`app/src/main/assets/llm_models.json` and modality manifests), retiring legacy models aggressively as stronger open-weight replacements stabilize on mobile:

| Modality | Curated Default / Primary | Notes & Long-Term Frontier Tracking |
| :--- | :--- | :--- |
| **Chat / Agent (Compact)** | **Nanbeige4.3-3B** (`Nanbeige/Nanbeige4.3-3B-GGUF`, QAT `Q4_K_M`, 2.60 GB, Apache-2.0) | Looped Transformer (22×2 = 44 logical layers), 512K context, strong coding/tool-calling; recommend `Q8_0` KV + 16K–32K mobile context cap. Replaces retired `Qwen3.5 0.8B/2B/4B` defaults. |
| **Chat / Vision (Flagship)** | **Inkling-2-Mini** (26B-A4B) & **Qwen4-35B-A3B** (1M ctx, Lazy PLE, MTP) | 16–24 GB flagship local multimodal brains. Track **Gemma 4 E2B/E4B** (Apache-2.0, native audio+vision) and **LFM2.5** (ultra-fast CPU/GPU routing) via Hub. |
| **Image Generation** | **Qwen-Image 2.1** (1-tap default MNN Q4_K_M) + Hub **FLUX.2-klein-4B** / **Z-Image-Turbo** | Retired default MOSS-Image (heavy 9B TE). `FLUX.2-klein-4B` (4-step, Apache-2.0) and `Z-Image-Turbo` (8-step, Apache-2.0) share the same `Qwen3-4B` text encoder GGUF to save storage. Track **Sana** (0.6B/1.6B Linear DiT) for mobile NPU acceleration. |
| **Speech TTS** | **Ming-3.0-tts 0.5B** (MIT, 1.62 GB) | Track **Qwen3-TTS 0.6B** (~97 ms first-chunk), **Fun-CosyVoice3-0.5B** (dialects), **IndexTTS-2** (emotion/duration), **Kokoro-82M** (ultra-light CPU). |
| **Speech ASR** | **SenseVoice-Small** (242 MB, NAR) | Track **Qwen3-ASR 0.6B/1.7B** (52 langs + 22 dialects, Apache-2.0). Note `Parakeet-TDT-0.6B-v3` is European languages only. |
| **Music** | **YuE2-3B** (ABC CoT) & Hub **ACE-Step 1.5 Turbo** (MIT, 2B DiT) / **HeartMuLa-oss-3B** (Apache-2.0) | `ACE-Step 1.5 Turbo` scales cleanly from <4 GB to 16 GB devices. |
| **Video** | **Wan2.2-TI2V-5B-Turbo** (4-step, 480×832, `vae=CPU`) | Track **Sana-Video 2B** & **LTX-Video 2B distilled** as lighter mobile candidates (`LTX-2` 19B–22B remains desktop-class). |
| **Document OCR** | **PaddleOCR-VL 1.5 / 1.8** (0.9B, Apache-2.0) | Hardened with Vulkan `DeviceLostError` C-boundary catch, automatic CPU fallback, and explicit OCR compute backend selector. |

---

## 3. On-Device Memory Lease & Cross-Modality KV Cache Retention

- **Hardware Reality**: Mobile RAM is shared across CPU, GPU, and NPU. Calling `generate_image`, `compose_music`, or `generate_video` while a 3B–35B LLM is loaded requires full weight eviction (`llama_free` + `llama_model_free`) — `madvise(MADV_DONTNEED)` alone cannot reclaim `CPU_REPACK` heap buffers, OpenCL/Vulkan/Hexagon device allocations, or context scratchpads.
- **Verified Fast-Resume Solution (`llama.cpp`)**:
  - Before/after each turn, `LlamaChatSession` serializes active sequence KV state to app-private UFS cache via `llama_state_seq_save_file()` (cap raised to `256 MiB`, LRU-pruned at `384 MiB`), isolated per conversation via `sessionKey`.
  - With quantized KV (`Q8_0`), a 4K-token conversation is ~76–306 MiB (~0.35–0.60 s UFS 4.0 save+load vs 10–200 s full re-prefill — **7×–65× faster** resume after image/music tool execution).
- **MNN Status**: Upstream MNN `setPrefixCacheFile` is static prefill-only (CPU/OpenCL only, no Hexagon) and clears live `kvcache_mmap` on destroy; live cross-eviction KV snapshots therefore standardize on `llama.cpp` as the primary Agent LLM runtime.

---

## 4. Inference Engine & Mobile NPU Architecture

- **Core Triple-GGML Backbone**: Keep `llama.cpp` (Hexagon HTP + Vulkan + OpenCL + KleidiAI) + `stable-diffusion.cpp` (OpenCL + Vulkan + `--mmap`) + `audio.cpp` (NEON + Vulkan) as the portable cross-SoC foundation across Snapdragon, MediaTek Dimensity, and Xiaomi XRing.
- **Qualcomm GenieX (`qualcomm/GenieX`) Evaluation**: GenieX is Qualcomm's 2026 open-source successor to closed GENIE / NexaSDK. Its GGUF path wraps `llama.cpp` (`ggml-hexagon`) — duplicating Bako's direct integration — while its `qairt` plugin is Qualcomm-only, carries proprietary QAIRT redistribution terms, and lacks Diffusion/TTS/Music/Video support. Bako therefore tracks upstream `ggml-hexagon` directly rather than migrating its core to GenieX.
- **Future NPU Fast-Lanes**:
  - **Cross-Vendor LLM NPU (P2)**: Evaluate `LiteRT-LM` (`CompiledModel` API) as an optional fast-lane for curated fixed small models — the only unified official NPU runtime covering both **Qualcomm QNN** and **MediaTek NeuroPilot**.
  - **Snapdragon NPU Image Gen (P2)**: Explore `MNN-QNN` (`-DMNN_QNN=ON`) with **Sana** (Linear DiT, W4A8 ~66 ms/step on 8 Elite HTP) or lightweight QNN Context Binaries (SDXL/Sana), while keeping `stable-diffusion.cpp` for flexible community GGUFs (`FLUX.2-klein-4B` / `Z-Image-Turbo`).

---

## 5. Privacy-Safe Diagnostics & Feedback Pipeline

- **Zero Silent Telemetry**: Every diagnostic capture runs strictly on-device with allowlist structured telemetry + `DiagnosticsRedactor` (stripping API keys, PATs, auth headers, PEM keys, emails, home/workspace paths, LAN IPs, chat prompts, and device serials) + Android 11+ `ApplicationExitInfo` LMK/Native crash summaries.
- **Phased Submission Architecture**:
  - **Phase 1 (Shipped)**: In-app transparent redacted preview dialog (`DiagnosticsFeedbackDialog`) reachable from Chat errors, Scan errors, Settings, and the Agent's `prepare_diagnostics_report` tool — supports bounded pre-filled GitHub Issue drafts (capped below HTTP 414), local `.zip` export, and an opt-in HTTPS-only structured submission client (`<= 256 KB`).
  - **Phase 2 (Zero-Login Private Relay)**: Deploy a free-tier Cloudflare Worker + R2 (30-day TTL) + D1 fingerprint deduplicator that creates **private GitHub repo issues** only for new crash fingerprints (avoiding GitHub REST secondary rate limits and eliminating public privacy exposure).
  - **Phase 3 (NDK Symbolication at Scale)**: Self-host **Bugsink** (lightweight Sentry-protocol server with native Minidump/DWARF symbolication) if C++ crash triage volume grows.

---

## 6. Agent Harness Strategy, Mobile GUI Agent & Coding Agent Evolution

- **Custom Lightweight Harness vs `zeroclaw` / `koog`**: Retain Bako's native Kotlin/Coroutine `OmniAgentHarness` so memory-lease eviction, JNI token-level cancellation, and deterministic small-model tool-call repair stay tightly coupled without Rust+UniFFI dual-FFI overhead (`zeroclaw`) or cloud-centric HTTP/reflection abstractions (`koog`). Continue adopting best patterns: Pi's minimal toolset & tree sessions, ZeroClaw's hybrid SQLite memory & tiered approval, and standard MCP interoperability.
- **Mobile GUI Automation Roadmap (Community Flavor Only)**:
  - **Models**: Track **GUI-Owl-1.5** (`2B`/`4B`/`8B`, AndroidWorld 67.9%–71.6%) and **MAI-UI** (`2B`/`8B`, AndroidWorld 76.7%, native GUI + MCP hybrid).
  - **Execution & Store Policy**: Google Play strictly prohibits autonomous third-party app control via `AccessibilityService`. Keep GUI automation strictly isolated to the `community` sideload flavor (or companion APK), preferring **Shizuku** + `AccessibilityService.takeScreenshot()` with visible red-frame overlays, hardware-key emergency stop, and mandatory confirmation on sensitive screens.
- **Productivity Coding Agent Roadmap (`dsh` / `dsh-go` / `pi` / `codex`)**:
  - **L1 (Built-In, Play-Safe)**: Zero-PRoot native sandbox (`WorkspaceFileOps` + optional `nativeLibraryDir/lib*.so` static tools respecting Android 10+ `W^X`).
  - **L2 (Optional Local Linux)**: Integrate via Termux `RUN_COMMAND` intent or an optional companion APK rather than bundling multi-hundred-MB PRoot rootfs into Bako's main APK.
  - **L3 (Remote Workstation Bridge)**: Connect Bako over encrypted SSH / LAN / Tailscale to desktop **`codex app-server`** (bidirectional JSON-RPC with approval handshake), **`pi` RPC**, or **`dsh`**, pairing mobile voice/vision UX with zero-overhead desktop builds.
