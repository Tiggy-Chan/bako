# Bako Architecture Map

Living one-page engineering map for **Bako** (`com.tiggy.bako`) — an offline-first, local-only multimodal AI workstation and on-device agent hub.

---

## 1. Repository Layout

| Path | Ownership & Role |
| :--- | :--- |
| `app/` | Android Jetpack Compose client (`com.tiggy.bako`), JNI C++ bridges (`app/src/main/cpp/`), model manifests & license assets (`app/src/main/assets/`), pure-JVM & C++ unit tests (`app/src/test/`). |
| `runtime/mnn/` | Vendored MNN LLM Android library module (`:runtime:mnn`), patched via `patches/mnn-*.patch` for mobile ARMv8.2+ & OpenCL compatibility. |
| `runtime/core/` | Shared cross-platform C++17 runtime core (`LlamaRuntimePlan`, `LlamaChatSession`, `LlamaEmbeddingSession`, `DecisionSession`, and ASan/UBSan property tests) shared across Android NDK, macOS Metal, and iOS. |
| `desktop/` | Native macOS Apple Silicon Metal / CPU MVP (`bako-desktop`: `--self-test`, interactive `chat`, and OpenAI/MCP `serve`). |
| `ios/` | Native iOS / iPadOS SwiftUI + Metal package skeleton (`CBakoCore` C ABI bridge + `BakoApp`) consuming `runtime/core/`. |
| `tools/` | Host verification harnesses (`tools/llm-host/`, `tools/decision-host/`), model export/conversion utilities (`tools/export/`, `tools/model-convert/`), companion alpha-matting pipeline (`tools/prepare_pet_assets.py`), and localization integrity checks (`tools/check_l10n.py`). |
| `scripts/` | Reproducible native cross-compilation & dependency staging scripts (`prepare_llama.sh`, `build_hexagon_android.sh`, `build_libmnn_android.sh`, `build_sd_android.sh`, `build_yue2_android.sh`). |
| `patches/` | Version-pinned patches applied on top of `third_party/` (`llama.cpp`, `MNN`, `stable-diffusion.cpp`). |
| `docs/` | Living architecture map (`architecture.md`), Agent-First roadmap & research (`agent-first-roadmap.md`), formal Qwen4/Hexagon invariants (`qwen4-formal-invariants.md`), interoperable & built-in agent skills (`docs/skills/`), and showcase media (`docs/assets/`). |

---

## 2. Process & State Ownership Map

```text
+------------------------------------------------------------------------------+
| Main UI Process (com.tiggy.bako)                                             |
|                                                                              |
|  Compose UI  -->  ViewModels (Llm, Decision, Qwen, Speech, Transcribe,       |
|                               Ocr, ImageEnhance, KnowledgeBase, ModelHub)    |
|                        |                                                     |
|                        +---> ComputeTargetManager (Local vs Remote Bako Peer:|
|                        |      NsdManager _bako._tcp., NFC HCE Type 4 NDEF,   |
|                        |      pure-Kotlin QR, revocable PeerPairingManager)  |
|                        |                                                     |
|                        +---> Companion & Pets Subsystem (100% clean-room)    |
|                        |      - PetRepository + PetPackParser (.zip / DIY)   |
|                        |      - InAppPetBar (above Chat composer)            |
|                        |      - FloatingPetService (opt-in overlay + radial  |
|                        |        menu + inline approval + SenseVoice ask bar) |
|                        |      - CompanionRoomScreen + CompanionRoomStore     |
|                        |        + OpenGL ES 3.0 3D Stage (stage3d: GLB/VRM,  |
|                        |          cel-shading, 360° orbit, TTS lip-sync)     |
|                        |      - CompanionAppWidgetProvider (Home Widget)     |
|                        v                                                     |
|           LocalInferenceCoordinator.shared  (single-heavy-engine mutex       |
|                                              + cross-modality evictor)       |
|                        |                                                     |
|      +-----------------+--------------------------+--------------------+     |
|      v                                            v                    v     |
|  In-Process Native Engines             LocalMultimodalRuntime     Agent &    |
|  - libomni_decision.so (llama.cpp:     (LocalApiBackend facade    Workspace  |
|    Chat, Vision, Embedding, Decision)   across all 8 modalities)  - OmniAgent|
|  - :runtime:mnn (LocalLlmEngine)                  |                 Harness  |
|  - ONNX Runtime (BiRefNet cutout,                 v               - Agent    |
|    OrtVoiceTurnDetector VAD+Turn)      LocalApiServerController     Workspace|
|                                        + LocalApiForegroundService  Manager  |
|  Foreground Keep-Alive                 (HTTP/1.1+SSE on :11435:              |
|  - InferenceKeepAliveService            OpenAI, Anthropic, /mcp)             |
|  - ModelDownloadService                                                      |
|    (+ Android 16 LiveUpdate + Xiaomi HyperOS Focus Notification)             |
+---------------------------------------+--------------------------------------+
                                        | Binder Messenger IPC
                                        | (InferenceWorkerClient)
                                        v
+------------------------------------------------------------------------------+
| Isolated Native Worker Process (com.tiggy.bako:engine)                       |
|                                                                              |
|  InferenceWorkerService                                                      |
|  - libsd_jni.so  (stable-diffusion.cpp: Image, Wan2.2 Video, Real-ESRGAN)    |
|  - libyue2_jni.so (YuE2-3B Music generation)                                 |
|  - Full OOM/crash isolation, instant cancel via Process.killProcess(),       |
|    automatic recycle after job completion to reclaim mmap/OpenCL/static RAM. |
+------------------------------------------------------------------------------+
```

### State Ownership Rules
- **Single-Heavy-Engine Mutual Exclusion**: `LocalInferenceCoordinator.shared` guarantees only one heavy local engine holds device RAM/GPU/NPU at a time; acquiring a new modality automatically invokes registered evictors (`unload()`) on idle modalities.
- **Unified Multimodal Facade & Remote Peer Routing**: `LocalApiBackend` is implemented both locally by `LocalMultimodalRuntime` and remotely by `RemoteBakoClient`. `ComputeTargetManager.backendFor(context)` switches transparently between on-device execution and a paired LAN Bako peer across all 8 modalities, Agent loops, Embeddings, and RAG—allowing a zero-model client phone to run every workspace identically.
- **Companion State Bus & Foreground Yield**: `PetRepository` acts as the process-wide companion state hub feeding `InAppPetBar`, `FloatingPetService`, `CompanionRoomScreen`, and `CompanionAppWidgetProvider`. `FloatingPetController` tracks `MainActivity` foreground/background lifecycle so the opt-in system overlay automatically hides whenever Bako is foregrounded.
- **Process Isolation Boundary**: Single-run C++ engines with large static allocations or OpenCL/Vulkan driver state (`libsd_jni.so`, `libyue2_jni.so`) ALWAYS execute in `:engine` (`InferenceWorkerService`) and recycle the process upon unbind.
- **Sandboxed Workspaces**: `AgentWorkspaceManager` (`WorkspaceFileOps`) enforces canonical-path + segment-by-segment symlink containment inside `/sdcard/Download/Bako/workspaces/<project>` (when granted) or `<appFiles>/workspaces/<project>`.

---

## 3. Performance & Memory Invariants

1. **16 KB ELF Page Alignment & Pure JNI Packaging**:
   - Every bundled `.so` is linked with `p_align = 0x4000` for Android 15/16 16 KB page-size compatibility and loaded strictly via `System.loadLibrary` (zero `ProcessBuilder` / executable binaries in `jniLibs`).
   - `packaging.jniLibs.useLegacyPackaging = true` compresses native libraries inside the APK (~45 MB vs ~145 MB uncompressed).
2. **CPU Compilation Floor & KleidiAI Dispatch**:
   - `app/src/main/cpp/CMakeLists.txt` forces `-O3` and `armv8.2-a+dotprod+fp16` on `ggml-base`, `ggml-cpu`, `ggml`, and `llama` even in Debug builds (preventing 10-minute unoptimized passes).
   - Arm KleidiAI micro-kernels dispatch dynamically across `dotprod` / `i8mm` / `SVE` / `SME2` via `getauxval(AT_HWCAP)`.
3. **Qualcomm Hexagon HTP NPU IOVA Ceiling (`LlamaRuntimePlan.h`)**:
   - Per-session HTP v75 virtual memory budget is capped at **`<= 3000 MiB`** (`192 MiB` safety margin below the ~3192 MiB hardware window across up to 4 sessions) so `fastrpc_mmap` never overflows.
   - `ShouldOffloadKqvToHexagon`: keeps KV on HTP for `n_ctx <= 65,536`, moves KV + flash-attention to host LPDDR5X RAM above `65,536` (`128K..1M`).
   - `ResolveUltraLongContextUbatch`: caps `ubatch <= 64` at `>= 256K` context; at `>= 512K..1M`, MTP is disabled and KV quantization floors at `Q4_0`.
4. **OpenCL & Diffusion Safety Invariants**:
   - `llama.cpp` OpenCL loads through `opencl_dlopen_loader.c` (no hard `DT_NEEDED: libOpenCL.so`) with `GGML_OPENCL_USE_ADRENO_KERNELS=OFF` to avoid Adreno 750 KGSL GPU hangs; `GGML_OPENCL_KERNEL_CACHE_DIR` targets app-writable cache.
   - Wan2.2 video generation locks `vae=CPU` (`vae=GPUOpenCL` causes purple chroma corruption), `480x832`, 4 steps, Euler, `flow-shift = 5.0`, `-t 6` text encoding.
   - `LocalLlamaChatEngine.recordFailedBackend()` poisons failing GPU/NPU backends for the remainder of the process and falls back transparently to CPU.
5. **Live Voice Turn Latency Budget (`OrtVoiceTurnDetector`)**:
   - Silero VAD v6.2 (`intraOpNumThreads = 1`) processes 512-sample (32 ms) 16 kHz frames with a 64-sample context tail (`[1, 576]`) in ~1–2 ms/chunk.
   - Onset hysteresis rejects noise bursts `< 160 ms`; barge-in during assistant playback requires higher confidence (`>= 0.72`) sustained for `>= 192 ms`.
   - Smart-Turn v3.2 CPU ONNX (`[1, 80, 800]` Whisper log-mel, exact `n_fft = 400` mixed-radix FFT, Slaney mel filterbank) runs once at `400 ms` trailing silence (~20–40 ms latency): completes immediately when `p >= 0.50`, otherwise waits up to `1400 ms` max silence.
6. **Foreground Service Promote-First Contract**:
   - `InferenceKeepAliveService`, `ModelDownloadService`, and `LocalApiForegroundService` always call `startForeground()` immediately inside `onStartCommand()` before inspecting state and self-stop on terminal state—eliminating `ForegroundServiceDidNotStartInTimeException` races.
   - Status notifications upgrade natively to Android 16 `Notification.ProgressStyle` (`LiveUpdateNotificationHelper`) and Xiaomi HyperOS Focus Island (`XiaomiFocusHelper`), paired with vendor whitelist guidance (`OemBackgroundGuide`).

---

## 4. Ecosystem & Agent Boundaries

| Boundary | Contract & Security Posture |
| :--- | :--- |
| **Local HTTP/SSE API** | `LocalApiServer` binds `127.0.0.1:11435` by default (optional LAN bind with token auth `Authorization: Bearer` / `x-api-key`). Exposes OpenAI (`/v1/chat/completions`, `/v1/embeddings`, `/v1/models`), Anthropic Messages (`/v1/messages` for Claude Code), and multimodal endpoints. |
| **Streamable HTTP MCP** | `McpServerHandler` (`POST /mcp`) implements MCP JSON-RPC 2.0 (`2025-03-26` & `2024-11-05`) with `Mcp-Session-Id`, `initialize`, `notifications/initialized` (HTTP 202), `ping`, `tools/list`, and `tools/call` across all 8 local modalities, SQLite RAG, Decision, and sandboxed workspace tools. |
| **Agent-First Native Harness** | `OmniAgentHarness` (enabled by default) executes multi-step chronological timeline loops (`AgentTimelineEntry`) directly in Kotlin/JNI without Termux/PRoot, spanning all 8 local modalities, sandboxed workspace & L1 coding tools (`CodingAgentToolkit`: plan/symbols/static checks), L3 workstation coding bridge (`RemoteCodingBridge`: `dsh`/`codex`/`pi` RPC over HTTPS/LAN/Tailscale), App self-control (`AgentAppController`: settings, model downloads, diagnostics), community-only opt-in phone GUI automation (`BakoGuiAccessibilityService`, strictly excluded from `playStore`), and bundled `bako-agent-harness` `SKILL.md`. |
| **`SKILL.md` Interoperability** | Ships standard `SKILL.md` descriptors (`docs/skills/bako-local-multimodal/SKILL.md`) for zero-friction onboarding of external coding agents (Claude Code, Codex CLI, MCP clients) over USB `adb forward` or LAN. |
| **Hybrid Cloud Brain + Offline Fallback** | `ExternalLlmProvider` supports optional HTTPS-only cloud brains (Anthropic, OpenAI-compatible, Gemini; plaintext `http://` rejected; keys stored in Android Keystore via `EncryptedSecretStore`) with 1-tap offline fallback to local GGUF/MNN models while all multimodal tool execution stays strictly on-device. |
| **Zero-Config Bako Peer Sharing** | `LocalApiServer` exposes `/v1/peer/info` and `/v1/peer/pair` (LAN owner-approval popup or single-use 3-minute code via NFC HCE Type 4 NDEF `bako://connect?...` / pure-Kotlin QR). Per-peer revocable tokens (`bako-peer-*`) are stored in Android Keystore (`EncryptedSecretStore`) and enforced immediately on revocation; plaintext `http://` is strictly restricted to loopback/RFC1918/link-local/`.local`. |
| **Companion & Overlay Privacy** | Companion assets, editable local memories (`CompanionRoomStore`), and affinity stay 100% on-device with zero network traffic. `.zip` PetPack import blocks Zip-Slip traversal and enforces size/count limits. `SYSTEM_ALERT_WINDOW` floating overlay is strictly opt-in (default OFF) with OEM Android 13+ restricted-settings guidance. |
| **Privacy-Safe Diagnostics** | `DiagnosticsExporter` strips API keys, PATs, auth headers, PEM keys, emails, local home/workspace paths, and LAN IPs via `DiagnosticsRedactor`, collects Android 11+ `ApplicationExitInfo` crash/LMK summaries, never exports chat transcripts or device serials, caps logcat at `<= 128 KB`, and shows a transparent preview dialog (`DiagnosticsFeedbackDialog`) before any GitHub draft or `.zip` export. |

---

## 5. Distribution & Cross-Platform Boundaries

- **Flavor Split (`community` vs `playStore`)**:
  - `community`: GitHub/direct APK channel with Hexagon HTP NPU (`assets/hexagon/`), in-app self-update (`REQUEST_INSTALL_PACKAGES`), optional shared model storage (`MANAGE_EXTERNAL_STORAGE`), opt-in phone GUI automation (`BIND_ACCESSIBILITY_SERVICE`, `ENABLE_GUI_AUTOMATION = true`), sponsor QR codes, and curated non-commercial community AI-girl packs under `app/src/community/assets/pets/` (`ENABLE_COMMUNITY_PETS = true`).
  - `playStore`: Commercial store channel physically excluding Hexagon DSP binaries, sponsor QR codes, sideload self-update, broad storage permissions, Accessibility GUI automation (`ENABLE_GUI_AUTOMATION = false`), and all third-party non-commercial community AI-girl art (`ENABLE_COMMUNITY_PETS = false`, shipping Bako's own 2D + 3D `bako-chan` plus open `.zip`/`.glb`/`.vrm` import and on-device DIY character generation), while reserving `BillingContract` for Play Billing.
- **Licensing & Commercial Separation**:
  - Source code in this repository is governed by **PolyForm Noncommercial License 1.0.0** (`LICENSE`), permitting personal, educational, research, and noncommercial use with full source auditability while maintaining a clean boundary for official commercial store distributions.
  - Third-party model/engine notices and media provenance are tracked in `THIRD_PARTY_NOTICES.md`, `ASSETS.md`, and `app/src/main/assets/licenses/`.
- **Cross-Platform Shared Core**:
  - Hardware-specific UI and OS lifecycle glue remain in `app/` (Android), `desktop/` (macOS), and `ios/` (iOS), while inference planning (`LlamaRuntimePlan.h`), backend fallbacks, and tool/MCP schemas converge inside `runtime/core/` so every platform shares one reproducible local AI contract.
