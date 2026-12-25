<p align="center">
  <img src="site/bako.run/assets/bako-chan/bako-logo-winter.webp" width="120" height="120" alt="Bako-chan winter portrait" />
</p>

<h1 align="center">Bako</h1>

<p align="center">
  <strong>Agent-First. Eight AI modalities. One local box. Zero cloud.</strong><br />
  An <strong>Agent-First</strong> multimodal AI workbench running 100% on Android (<code>arm64-v8a</code>) — one autonomous Agent orchestrating Chat, Code, Decision, Image &amp; Edit, Music, Video, Voice (TTS), Transcribe (ASR), Scan (OCR), Offline Voice Call, and <strong>Bako-chan</strong> directly on device silicon.
</p>

<p align="center">
  <a href="https://github.com/Tiggy-Chan/bako/releases"><img src="https://img.shields.io/badge/release-v0.2.10-3A6FE0?style=flat-square" alt="Releases" /></a>
  <img src="https://img.shields.io/badge/Paradigm-Agent--First%20Multimodal-2E64DC?style=flat-square" alt="Agent-First Multimodal" />
  <a href="https://bako.run"><img src="https://img.shields.io/badge/Website-bako.run-111318?style=flat-square" alt="Website" /></a>
  <a href="https://logs.bako.run"><img src="https://img.shields.io/badge/Public%20Logs%20%26%20Wishes-logs.bako.run-2E7D32?style=flat-square" alt="Public Transparency Hub" /></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20(arm64--v8a)-1F2328?style=flat-square" alt="Android 9+ arm64-v8a" />
  <img src="https://img.shields.io/badge/Inference-100%25%20On--Device-2E7D32?style=flat-square" alt="100% On-Device" />
  <img src="https://img.shields.io/badge/Languages-14-5B6678?style=flat-square" alt="14 Languages" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-PolyForm--Noncommercial--1.0.0-3A6FE0?style=flat-square" alt="License PolyForm-Noncommercial-1.0.0" /></a>
</p>

<p align="center">
  <a href="README.md"><strong>English</strong></a> · <a href="README_CN.md">简体中文</a> · <a href="https://bako.run">Official Website</a> · <a href="https://logs.bako.run">Public Logs &amp; Wish Wall</a> · <a href="https://github.com/Tiggy-Chan/bako/releases">Download APK</a>
</p>

<p align="center">
  <img src="docs/assets/showcase/hero-en.png" width="100%" alt="Bako — Agent-First Multimodal AI running locally on Android" />
</p>

**Bako** *(formerly Omni Pocket)* is an **Agent-First, 8-modality on-device AI studio** built for Android. Instead of siloing models into isolated toy tabs, Bako puts an autonomous **local Agent** at the center: speak or type your goal once, and it plans multi-step tool loops across all **8 local AI modalities** (Chat &amp; Live Voice, Calibrated Decision, Image &amp; 4× Super-Resolution / Cutout, Uncapped Music, Wan2.2 Video, Streaming TTS, ASR Transcription, and Document OCR), edits sandboxed workspace code with inline HTML/SVG previews, manages app settings &amp; downloads, exposes a **Streamable HTTP MCP server (`POST /mcp`)**, shares compute over **zero-config LAN / NFC peer pairing**, and lives alongside our official companion **Bako-chan**. Every token, probability distribution, image, 48 kHz audio track, and video frame runs directly on your device — **zero cloud lock-in, zero artificial software caps, and 100% Airplane-Mode ready after downloading weights**.

---

## Meet Bako-chan & Companion Ecosystem

<table>
  <tr>
    <td align="center" width="32%">
      <img src="app/src/main/assets/pets/bako-chan/portrait.webp" width="210" alt="Bako-chan official mascot portrait" /><br />
      <strong>Bako-chan</strong><br />
      <sub>Official Bako Mascot · Built into all editions</sub>
    </td>
    <td valign="top" width="68%">
      <p><strong>Bako-chan</strong> is Bako's original pocket companion — built natively into both <code>community</code> and <code>playStore</code> editions with full-body portrait art and a 6-state live sprite set that reacts in real time to thinking, tool execution, inline approvals, completions, and rest:</p>
      <p align="center">
        <img src="app/src/main/assets/pets/bako-chan/idle.webp" width="15%" alt="Idle" />
        <img src="app/src/main/assets/pets/bako-chan/thinking.webp" width="15%" alt="Thinking" />
        <img src="app/src/main/assets/pets/bako-chan/working.webp" width="15%" alt="Working" />
        <img src="app/src/main/assets/pets/bako-chan/happy.webp" width="15%" alt="Happy" />
        <img src="app/src/main/assets/pets/bako-chan/approval.webp" width="15%" alt="Approval" />
        <img src="app/src/main/assets/pets/bako-chan/sleepy.webp" width="15%" alt="Sleepy" />
      </p>
      <ul>
        <li><strong>Bako</strong>: dedicated interactive companion space with touch petting, local affinity leveling, editable on-device memories, props, and optional auto local TTS read-aloud.</li>
        <li><strong>In-App Companion, Optional Floating Overlay &amp; Home Widget</strong>: stays synced across foreground chat, background Wan2.2 / YuE2 / Agent tasks, radial quick actions, offline quick-ask ASR, and inline tool approval.</li>
        <li><strong>Extensible Character Packs</strong>: import custom <code>.zip</code> packs or generate your own locally; the <code>community</code> flavor additionally includes community non-commercial AI character packs with full artist attribution, while <code>playStore</code> ships strictly with official Bako-chan.</li>
      </ul>
    </td>
  </tr>
</table>

### Bako-chan Original Generation Prompts

Below are the exact original character design prompts used to create **Bako-chan** (also built into Image Studio and the new-chat quick draw shortcut for local generation testing & fan art):

<details open>
<summary><strong>Prompt 1: Bako-chan Full-Body Character Portrait &amp; Prompt 2: 3×2 6-State Chibi Sprite Sheet</strong></summary>

#### Prompt 1: Bako-chan Full-Body Character Portrait
```text
Full-body anime character design sheet of "Bako-chan", a personified mascot girl for an offline on-device AI studio named Bako (meaning "box" in Japanese). Clean modern Japanese anime cel-shading with crisp fine dark-blue lineart on a pure solid white background (#FFFFFF), matching the clean editorial style of contemporary AI-girl character illustrations.

Visual motifs derived directly from a frosted-glass pocket holding a luminous sapphire orb:
- Hair & Face: Soft silver-white to pale ice-blue shoulder-length bob hair with subtle translucent highlights, gentle intelligent expression, clear sapphire-blue eyes (#366ADE) with crisp white catchlights, wearing two tiny translucent frosted-glass cube hairpins on her left temple.
- Outfit: Minimalist Apple/iOS-inspired quiet high-fashion tech-academic outfit — a tailored frost-white short coat (#F5F7FC) over a pale slate-blue pleated dress (#E2EAF8), clean silver trim, white thigh-high socks, and sleek frost-white Mary Jane shoes. On the front of her coat/apron is a semi-transparent frosted-glass rounded pocket with a softly glowing sapphire-blue core orb (#4880F5) floating gently inside it.
- Prop & Pose: Standing front-facing three-quarter pose, holding a tiny sleek translucent frosted-glass box with a glowing sapphire-blue orb nestled inside near her chest.
- Strict constraints: Quiet, restrained, refined aesthetic; NO neon purple/green/pink glow, NO busy cyberpunk clutter, NO text, NO watermark, pure white background (#FFFFFF).
```

#### Prompt 2: Bako-chan 3×2 6-State Chibi Sprite Sheet
```text
Chibi (2.5-head proportion) companion sprite sheet of "Bako-chan" (silver-white to ice-blue bob hair, two tiny frosted-glass cube hairpins, sapphire-blue eyes, frost-white minimalist coat with a translucent glass pocket holding a tiny glowing blue orb).

Layout: Clean 3x2 grid (6 evenly spaced poses, no overlapping, no grid borders, pure solid white background #FFFFFF) in crisp cel-shaded anime chibi style with clean outlines:
1. Idle: standing peacefully hugging a tiny frosted-glass box with a glowing blue orb, gentle smile.
2. Thinking: tilting head with one finger on chin, small translucent blue orb hovering above her head.
3. Working: focused expression typing on a tiny floating translucent glass tablet.
4. Happy: cheerful wink with both hands raised slightly, tiny blue sparkle inside her glass box.
5. Surprised / Approval Needed: wide curious eyes holding up a tiny polite frosted-glass check card.
6. Sleepy: sitting curled gently beside her frosted-glass box with closed peaceful eyes.

Consistent character proportions and colors (#F5F7FC, #E2EAF8, #366ADE) across all 6 poses. No text, no watermarks.
```

</details>

---

## What's New in v0.2.10 & Recent Highlights

- **Winter & Holiday Edition Bako-chan, Instant Theme-Matched Splash & Cleaner Chat UI**: Added three official winter/Christmas outfits (`bako-christmas-santa` default, `bako-christmas-elf`, and `bako-christmas-snow`) with matching Santa launcher/avatar artwork; removed duplicate logo chrome from the sidebar and empty chat; enlarged the static full-body launch splash and deferred heavy ViewModel/native-library loading past Frame 1 while syncing `ThemeMode` with Android 12+ `UiModeManager.setApplicationNightMode` (no dark/light flash mismatch and >2× faster cold launch); defaulted the bottom-right pet to `160%`, tightened the top-left model pill to hug content (`12.5sp`), moved GitHub Star and the 4 starter prompt chips onto empty chats, and refined chat/Markdown typography (`14.5sp` body, full-width shaded tables).
- **Community GUI Automation & Coding Agent Toolkit**: Introduced opt-in community-only Accessibility GUI automation with explicit on-device-only approval per screen read/action, sensitive-screen blocking and a latched emergency stop (isolated from `playStore`); wired the L1 workspace Coding Agent toolkit and L3 remote coding bridge.
- **Smoother Streaming TTS, LFM3-Audio Offline TTS & Default Voice Picker**: Decoupled `StreamingPcmPlayer` with adaptive prebuffering to smooth `Ming-3.0-tts` playback; added `LFM3-Audio 2B` offline TTS support, a default TTS selector in Settings, and automatic fallback when the active voice model is removed. Playback errors before the first PCM write fall back to the saved WAV; partial playback does not auto-replay.
- **Unified Download Queue, Live Telemetry & Runtime Stability**: Routed all built-in model downloads through `ModelDownloadManager` with a unified queue sheet; moved hardware probing off the main thread; added the real-time performance telemetry capsule; introduced lossless `PUP_T2` Pack-of-Pups kernel & 4× Hexagon sessions, Muse Glimmer chat handling, ARMv8.0 lazy-loading guards for `libomni_decision.so`, `MINIMAX_H3_VIDEO_VAE` fp16 default, R8 keep rules for `TtsStreamCallback`, and `ServiceCompat.startForeground` compliance across all foreground services.
- **Official QQ Community in About**: Join the project group directly, copy its group ID, or view the official QR code.
- **Website (`bako.run`) & Transparency Hub (`logs.bako.run`) Winter Refresh**: Simplified bilingual product pages, surfaced issue tracking and wishes with expanded search, refreshed both sites with winter snow Bako-chan artwork and headshot logo, and kept all public logs strictly redacted on-device.

### Core Platform Architecture (v0.2.6+)

<table>
  <tr>
    <td align="center" width="22%">
      <img src="docs/assets/showcase/demo-v026-tour-en.gif" width="100%" alt="Live Bako v0.2.6 interactive walkthrough" /><br />
      <strong>v0.2.6 Live Tour</strong><br />
      <sub>Bako · Peer · MCP</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-companion-room-en.png" width="100%" alt="Bako interactive companion space with Bako-chan" /><br />
      <strong>Bako</strong><br />
      <sub>Bako-chan · Affinity · Memories</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-pet-switcher-en.png" width="100%" alt="Character pack switcher" /><br />
      <strong>Character Packs</strong><br />
      <sub>Bako-chan · Community · DIY</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-local-api-mcp-en.png" width="100%" alt="Local API, MCP snippets, and Peer Pairing QR Code" /><br />
      <strong>Local API &amp; MCP</strong><br />
      <sub>QR Pairing · <code>POST /mcp</code></sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-agent-workbench-en.png" width="100%" alt="Omni Agent Harness with 17 local tools" /><br />
      <strong>Agent Workbench</strong><br />
      <sub>17 Local Tools · Cloud/Offline</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/assets/showcase/ui-peer-connect-en.png" width="22%" alt="Compute Device Switcher with mDNS and NFC/QR pairing" />
  <br />
  <sub><strong>Zero-Config Peer Compute Switcher</strong> — mDNS LAN auto-discovery, NFC tap-to-pair, QR scan, and 1-tap Local / Remote switching</sub>
</p>

- **Streamable HTTP MCP Server (`POST /mcp`) & Unified Local API**: expose all 8 on-device modalities plus sandboxed workspace tools directly to external MCP clients (alongside OpenAI `/v1/*` and Anthropic `/v1/messages` SSE) with 1-line setup snippets, `Origin` CSRF protection, and revocable peer tokens. See [`docs/skills/bako-local-multimodal/SKILL.md`](docs/skills/bako-local-multimodal/SKILL.md).
- **Agent-First Code & Multimodal Workbench (Zero PRoot)**: sandboxed workspace file tools (`list_files`, `read_file`, `write_file`, `edit_file`, `grep_search`, `delete_file`), inline approval cards for destructive/long-running actions, compact diffs, offline HTML/SVG/JS WebView sandbox preview, built-in `SKILL.md` loader, external HTTP MCP client, and streaming external providers (Anthropic / OpenAI Compatible / Gemini) with 1-tap offline switch back to local `Qwen4-35B-A3B` (1M native context) or `Inkling-2-Mini`.
- **Zero-Config Remote Bako Device Sharing**: let a zero-model phone transparently invoke all 8 modalities on another Bako phone over LAN via **NsdManager mDNS auto-discovery**, **NFC tap-to-pair (HCE Type 4 NDEF)**, or **QR / `bako://connect`**, backed by revocable per-peer tokens and a quiet `Local / Remote` compute-target switcher.
- **Neural Offline Voice Call & Mobile UX Polish**: upgraded live voice call with **Silero VAD v6.2 + Smart-Turn v3.2** semantic turn detection, plus prompt steering/queueing, HyperOS focus notifications, tablet dual-pane layout, share cards, and redacted diagnostics ZIP export.
- **Dual Flavors & Multi-Platform Core**: clean `community` vs `playStore` product flavors, shared C++17 [`runtime/core/`](runtime/core/), macOS Metal [`desktop/`](desktop/) MVP, and [`ios/`](ios/) SwiftUI skeleton. See [`docs/architecture.md`](docs/architecture.md).
- **Hot-Path Performance, Formal Proofs & Security Hardening**: up to **227×** faster C++ N-gram speculative drafting (`PromptNgramIndex`), **116×** faster local RAG lexical search (`CorpusIndex` with exact substring & vector equivalence), **27/27** Z3 SMT formal invariant proofs ([`docs/formal-invariants.md`](docs/formal-invariants.md)), property tests covering all 38 historical bug fixes ([`docs/bug-property-ledger.md`](docs/bug-property-ledger.md)), and Snapdragon 8 Gen 3 HTP per-session KV IOVA budgeting.

---

## Real On-Device Demos

Every screenshot, animation, image, and video clip below was captured live on a retail Android phone (`arm64-v8a`, Snapdragon 8 Gen 3, 24 GB RAM) running Bako completely locally.

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-chat-en.gif" width="100%" alt="Live on-device streaming chat demo" /><br />
      <strong>Streaming Local Chat</strong><br />
      <sub><code>Qwen3-0.6B GGUF</code> · live <code>&lt;think&gt;</code> trace · ~26–30 tok/s</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/output-qwen-image.jpg" width="100%" alt="On-device Qwen-Image 2.1 generated artwork" /><br />
      <strong>On-Device Artwork</strong><br />
      <sub><code>Qwen-Image 2.1</code> · 512×512 rendered locally via OpenCL</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-video-wan22.gif" width="100%" alt="On-device Wan2.2-TI2V-5B generated sunset ocean video" /><br />
      <strong>On-Device Video</strong><br />
      <sub><code>Wan2.2-TI2V-5B</code> · 480×832 · 25 frames rendered on phone</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-hub-en.gif" width="100%" alt="Live Model Hub and Artificial Analysis Leaderboards walkthrough" /><br />
      <strong>Model Hub &amp; Leaderboards</strong><br />
      <sub>Live Artificial Analysis rankings &amp; 1-tap HF downloads</sub>
    </td>
  </tr>
</table>

---

## Eight Local Modalities, One Unified Studio

| Modality | Built-in & Community Models | Local Runtime & Acceleration | Key Capabilities |
| :--- | :--- | :--- | :--- |
| **Chat & Live Voice** | Built-in **Nanbeige4.3-3B** (Hexagon NPU default), **Qwen4-35B-A3B** (1M ctx + Vision + HTP), `Inkling-2-Mini` (MoE + Vision), **LFM3-Audio 2B** (Native S2S) + any single-file **GGUF** (`Qwen3.5`, `Qwen3-VL`, `MiniCPM5`, `Gemma 4`, `Qwen3`, `Llama 3`, `DeepSeek-R1`) with paired **`mmproj`**, MNN bundles, and GGUF Embeddings | `libMNN.so` + `llama.cpp` (`mtmd` vision + **Arm KleidiAI**, 4× Hexagon HTP NPU / Vulkan / OpenCL) + `libyue2_jni.so` (`audio.cpp`) + `Silero VAD v6.2` / `Smart-Turn v3.2` | Streaming replies, `<think>` trace, **Agent-First Code & Multimodal Workbench** (sandboxed files + offline HTML/SVG preview + MCP client + unified Cloud/Local picker), **Offline Live Voice Call**, **Local RAG**, Markdown / PDF / share-card export |
| **Decision** | Built-in [`baselabs/elephant-1`](https://huggingface.co/baselabs/elephant-1) 9B (`Q4_K_M`) + community **OneJev 1.6 (0.8B / 4B / 9B)** & **Elephant-1** GGUFs (`qev-labels-v2`) | `llama.cpp` + Arm KleidiAI (block-bidirectional full-attention, ARMv8.2 dotprod+fp16, configurable threads) | Single-pass calibrated probabilities & confidence scores for **Choice**, **Yes/No**, and **Score** prompts, Markdown / PDF export |
| **Image & Edit** | **Qwen-Image 2.1**, **MOSS-Image SFT**, **Real-ESRGAN 4×** (17 MB), **BiRefNet-lite** (109 MB, MIT), plus community **FLUX.3/2-Klein**, **ERNIE-Image-Turbo**, **Z-Image-Turbo**, and **SD 1.5 / SDXL** | MNN + unified 16KB-aligned `libsd_jni.so` (`stable-diffusion.cpp` OpenCL + `--mmap` + disk streaming + ESRGAN) + 16KB-aligned `onnxruntime-android` | Text-to-image, img2img & reference editing, **4× Super-Resolution**, **Hair-level Smart Cutout (transparent PNG)**, **Finger-Paint Inpaint Mask**, **ControlNet Canny**, JSON layouts |
| **Music** | Built-in **YuE2-3B** + downloadable **ACE-Step 1.5 Turbo/Base**, **HeartMuLa 3B**, and **Stable Audio 3 Small/Medium** GGUFs | Unified 16KB-aligned `libyue2_jni.so` ([audio.cpp](https://github.com/0xShug0/audio.cpp), `armv8.2-a+dotprod` CPU + **Vulkan GPU** in `:engine` process) | 48 kHz stereo WAV synthesis, vocals/instrumentals/SFX, **zero artificial software duration cap**, melody CoT with readable **ABC musical notation**, **`.abc` & Standard MIDI (`.mid`) export** for DAWs, native `MediaCodec` `.m4a` export |
| **Video** | Built-in **Wan2.2-TI2V-5B-Turbo** + community **MiniMax-H3 (pi-H3 2/4-step AV)**, **Wan2.2-5B**, and **Wan2.1-1.3B** GGUF DiT weights | Unified 16KB-aligned `libsd_jni.so` (`SD_WEBM=ON`, `pi-Flow` scheduler, **universal `--mmap` + disk weight streaming** with 12 GB / 16 GB RAM budgets, `diffusion=GPUOpenCL, te=CPU, vae=CPU` in `:engine` process) | Text-to-video, first-frame / reference-image video (`FL2VA` / `Ref2VA`), joint audio+video (24 fps WebM), native `MediaCodec` H.264/AAC `.mp4` sharing, VAE tiling |
| **Voice (TTS)** | Built-in **Ming-3.0-tts 0.5B** (MIT, 44.1 kHz, Q8_0 1.62 GB) + downloadable **MOSS-TTS-Nano 100M** (184 MB), **Breeze TTS 2**, **VoxCPM2**, **Qwen3-TTS 12Hz**, and **Phonon 31M (EN, 81 MB)** single-file GGUFs | Unified 16KB-aligned `libyue2_jni.so` ([audio.cpp](https://github.com/0xShug0/audio.cpp), `armv8.2-a+dotprod` CPU + **Vulkan GPU** in `:engine` process, zero `espeak-ng`/Python deps) | Offline text-to-speech, **zero-shot voice cloning** (WAV/MP3/M4A auto-decoded via `MediaCodec`), **natural-language voice design**, 14 paralinguistic vocal tags, emotion/speed/Cantonese/Sichuanese controls, **1-tap Chat read-aloud**, and `.wav` / `.m4a` export |
| **Transcribe (ASR)** | Built-in **SenseVoice-Small** (Apache-2.0, 242 MB, 23 langs) + downloadable **Qwen3-ASR 0.6B/1.7B**, **MOSS-Transcribe-Diarize** (speaker labels + timestamps), **Parakeet-TDT 0.6B v3**, **Nemotron 3.5 ASR**, and **Fun-ASR-Nano** GGUFs | Unified 16KB-aligned `libyue2_jni.so` (`audio.cpp`, CPU NEON + Vulkan GPU in `:engine` process) + native `AudioRecord` & `MediaCodec` audio/video decoder | Real-time offline recording, audio/video import to text & **SRT subtitles**, speaker diarization, **1-tap Meeting Notes via local Chat LLM**, `.txt` / `.srt` / `.md` export |
| **Scan (OCR)** | Built-in **PaddleOCR-VL 1.5** (0.9B, Q8_0 + FP16, 1.28 GB, Apache-2.0, 109 langs) + downloadable **PaddleOCR-VL 1.8**, **DeepSeek-OCR-2**, or any installed `mmproj` Vision LLM | Reuses bundled `llama.cpp` (`mtmd` vision projector + Vulkan GPU / CPU auto-fallback, zero extra binary) + Android native `PdfRenderer` | Offline camera scan, photo & **PDF page OCR** into clean **Markdown, Tables, LaTeX Formulas, and Charts**, **1-tap Ask in Chat**, and **1-tap index into local RAG Knowledge Base** |

---

## Interface & Open Ecosystem

<p align="center">
  <img src="docs/assets/showcase/ui-decision-en.png" width="19%" alt="Decision workspace with Elephant-1 9B calibrated probabilities" />
  <img src="docs/assets/showcase/ui-music-score-en.png" width="19%" alt="Music workspace with YuE2-3B ABC musical score" />
  <img src="docs/assets/showcase/ui-leaderboard-en.png" width="19%" alt="Live Artificial Analysis Leaderboards" />
  <img src="docs/assets/showcase/ui-discover-en.png" width="19%" alt="Model Discovery for Decision GGUFs" />
  <img src="docs/assets/showcase/ui-dark-en.png" width="19%" alt="Dark Mode Settings and 14 Languages" />
</p>

- **Live Multi-Modality Leaderboards (`Reference`)**: pulls live public rankings from [Artificial Analysis](https://artificialanalysis.ai/) across 9 tracks (`Open Weights LLMs`, `Decision Index v2.1`, `Image T2I` & `Image Editing`, `Video T2V`, `Music Vocals / Instrumental`, `Text-to-Speech Controlled / Provider Voice`, `Speech-to-Speech Arena`, and `Speech-to-Text AA-WER`), plus [Jev Decision Index](https://huggingface.co/spaces/multimodalart/jev-decision-index) and [Hugging Face Open LLM Leaderboard (≤10B)](https://huggingface.co/spaces/open-llm-leaderboard/open_llm_leaderboard) — with transparent source attribution, local disk caching, offline curated fallback, real-time device RAM suitability checks, and 1-tap Hugging Face discovery.
- **Hugging Face & `hf-mirror` Model Hub**: switch seamlessly between `https://huggingface.co`, `https://hf-mirror.com` (default for China locales), or any custom HTTPS mirror, with optional gated-repo Access Token and latency test. Multi-GB weights download in the background via `ModelDownloadService` with HTTP `Range` resume, strict `Content-Range` validation, and SHA-256 / LFS OID verification.
- **Shared Model Storage, Zero-Copy Mounting & Native Sharing**: stays zero-permission in app-private storage by default, or switch to `/sdcard/Download/Bako/models` / a custom directory (survives uninstall, with automatic read compatibility for legacy `Download/OmniPocket/models`) and **zero-copy mount** shared external model folders (e.g. IRIDIS, Nightmare, Local Dream) with automatic sibling `mmproj` pairing; also supports SAF local import, on-device RAG, document summary, and native sharing as `.mp4` (H.264/AAC), `.m4a`, `.abc`, Standard MIDI (`.mid`), Markdown, or PDF.
- **Clean 16KB-Aligned Native Architecture, Dual Flavors & Android 16 Live Updates**: all native runtimes are packaged as 16 KB ELF-aligned JNI shared libraries with zero shell/subprocess execution, isolated inside a private `:engine` worker process, R8-shrunk (~70 MB Community / ~68 MB Play Store signed APK), signed with APK Signature Schemes v1 + v2 + v3, with background keep-alive notifications supporting Android 16+ Live Updates and Xiaomi HyperOS focus capsules.
- **Calm Glass UI, Tabbed Settings & 14 Languages**: restrained Light & Dark themes with translucent backdrop blur (gracefully degraded on older Android versions), modality-tabbed Settings, and live switching across **14 languages** (`English`, `简体中文`, `繁體中文`, `日本語`, `한국어`, `Deutsch`, `Français`, `Español`, `Italiano`, `Português (Brasil)`, `Русский`, `Nederlands`, `Polski`, `Türkçe`).

---

## Quick Start

1. Download the signed `bako-<version>-arm64-v8a.apk` and install it on an `arm64-v8a` Android 9+ phone:
   - **Official GitHub Releases**: [GitHub Releases](https://github.com/Tiggy-Chan/bako/releases/latest)
2. Open **Models → Local** to pick 1-tap starter recommendations matched to your phone's RAM (8 GB / 12 GB / 16 GB+), or tap **Storage** to link existing shared weights under `/sdcard/Download/`.
3. Switch to Airplane Mode whenever you like — every workspace runs 100% offline.

> **Upgrading from Omni Pocket (`v0.2.5`)**: Bako uses the new package ID `com.tiggy.bako` and installs alongside legacy `com.tiggy.omnipocket`. Before uninstalling `v0.2.5`, move your downloaded weights into `/sdcard/Download/OmniPocket/models` (or `/sdcard/Download/Bako/models`) — Bako automatically detects both directories without re-downloading models.

---

## Build from Source

Requirements: JDK 17+, Android SDK 35, Android NDK `28.2.13676358`, CMake, Ninja.

```bash
git submodule update --init --depth 1 third_party/stable-diffusion.cpp third_party/llama.cpp
git -C third_party/stable-diffusion.cpp submodule update --init --depth 1 ggml thirdparty/libwebp thirdparty/libwebm

# Build unified stable-diffusion.cpp (Wan2.2 + MOSS + generic SD) and audio.cpp (Music + TTS)
ANDROID_HOME=<sdk> JOBS=4 bash scripts/build_sd_android.sh
ANDROID_HOME=<sdk> JOBS=4 bash scripts/build_yue2_android.sh

# Run dual-flavor unit/property tests and assemble Community Debug APK
./gradlew :app:testCommunityDebugUnitTest :app:testPlayStoreDebugUnitTest :app:assembleCommunityDebug
adb install -r app/build/outputs/apk/community/debug/app-community-debug.apk
```

### Signed Release Build & GitHub Actions

Before creating any release tag, follow the [release notes contract](docs/releases/README.md). The bilingual in-app summary must pass the CI gate (1–6 bullets, at most 600 UTF-16 units per language); keep detailed changelogs below it.

```bash
OMNI_KEYSTORE_PATH=/path/to/release.jks \
OMNI_KEYSTORE_PASSWORD='...' \
OMNI_KEY_ALIAS='...' \
OMNI_KEY_PASSWORD='...' \
./gradlew :app:testCommunityDebugUnitTest :app:testPlayStoreDebugUnitTest \
  :app:assembleCommunityRelease :app:bundlePlayStoreRelease
```

On every `v*` tag push, [`.github/workflows/build.yml`](.github/workflows/build.yml) compiles all native runtimes from pinned commits, executes C++17 ASan/UBSan property tests, l10n checks, and dual-flavor Android unit tests, signs `bako-<tag>-arm64-v8a.apk` (Community) and the Play Store AAB using repository secrets (`RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`), generates `SHA256SUMS.txt`, and publishes the community APK to the GitHub Release.

<details>
<summary><strong>Optional: Desktop USB Model Push &amp; Host Verification Scripts</strong></summary>

All models can be downloaded inside the app, or prepared on desktop and pushed over USB (set `HF_ENDPOINT=https://hf-mirror.com` when downloading from Mainland China):

```bash
HF_ENDPOINT=https://hf-mirror.com bash scripts/download_llm_models.sh qwen35-0.8b
bash scripts/push_llm_models.sh qwen35-0.8b

HF_ENDPOINT=https://hf-mirror.com bash scripts/download_moss_models.sh
bash scripts/push_moss_models.sh <serial>

HF_ENDPOINT=https://hf-mirror.com bash scripts/push_music_models.sh <serial>
bash scripts/push_video_models.sh <serial>
```

Host verification:

```bash
python3 tools/verify/verify_invariants.py
python3 tools/check_l10n.py
python3 -m unittest discover -s tools/export -p 'test_conversion_utils.py'
clang++ -std=c++17 -O2 -Wall -Wextra -Werror -fsanitize=address,undefined \
  -I runtime/core/include runtime/core/tests/LlamaRuntimePlanPropertyTest.cpp \
  -o /tmp/bako_core_plan_test && /tmp/bako_core_plan_test
bash scripts/test_llm_host.sh
bash scripts/test_decision_host.sh
```

</details>

---

## Upstream & Licenses

- [MNN](https://github.com/alibaba/MNN) — Apache-2.0 (`24c6cb21`)
- [Qwen-Image runtime](https://github.com/scsonic/libQwenImage21) — Apache-2.0
- [MOSS-Image](https://github.com/OpenMOSS/MOSS-Image) — Apache-2.0
- [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) & [ggml](https://github.com/leejet/ggml) — MIT (`95ff7623` + `patches/sd-opencl-conv3d-bias.patch` + `patches/sd-piflow-h3.patch` for [pi-Flow / pi-H3](https://github.com/Lakonik/ComfyUI-piFlow))
- [llama.cpp](https://github.com/ggml-org/llama.cpp) — MIT (`6d8a8886` + `patches/llama-elephant-decision.patch`) & [Arm KleidiAI](https://github.com/ARM-software/kleidiai) — Apache-2.0 (`v1.32.0`)
- [audio.cpp](https://github.com/0xShug0/audio.cpp) — Apache-2.0 (`3a0dd44`); [Ming-3.0-tts](https://github.com/inclusionAI/Ming-3.0-tts) weights — MIT; [YuE2](https://github.com/multimodal-art-projection/YuE) weights — CC-BY-NC-4.0
- [Elephant-1](https://huggingface.co/baselabs/elephant-1) — MIT; [OneJev](https://github.com/OmniJev/OneJev) protocol — Apache-2.0
- [Haze](https://github.com/chrisbanes/haze) — Apache-2.0; [ONNX Runtime](https://github.com/microsoft/onnxruntime) — MIT
- **Bako** application code — **[PolyForm Noncommercial License 1.0.0](LICENSE)** (`PolyForm-Noncommercial-1.0.0`): source-available and free for personal, research, educational, and noncommercial use; commercial use requires a separate written license from the author.
  - `Required Notice: Copyright 2026 Tiggy-Chan (https://github.com/Tiggy-Chan/bako)`
  - See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for full upstream open-source copyright and license notices, and [ASSETS.md](ASSETS.md) for brand name and visual asset terms.
  - Note: Releases published prior to this license change under Apache-2.0 remain under their original release terms.

---

## Support the Project

If Bako helps you run AI freely on your own device, please give this repository a **Star** on GitHub ([`Tiggy-Chan/bako`](https://github.com/Tiggy-Chan/bako)) — it means a lot and helps more developers find the project.

---

## Community

Join the Bako QQ community for release updates, on-device testing, model compatibility notes, and user discussion.

<p align="center">
  <img src="docs/assets/community-qr.jpg" width="280" alt="Bako QQ group QR code — Bako酱的小盒子, group 1128661823" />
</p>

<p align="center">
  <strong><a href="https://qm.qq.com/q/NdwB1f1muq">QQ group: Bako酱的小盒子 · 1128661823</a></strong><br />
  Scan the QR code to join the discussion.
</p>
