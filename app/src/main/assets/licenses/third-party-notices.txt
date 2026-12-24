# Notices & Third-Party Open-Source Licenses

Required Notice: Copyright 2026 Tiggy-Chan (https://github.com/Tiggy-Chan/bako)

Bako (formerly Omni Pocket)'s original code, modifications, and integrated application are licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE) (`PolyForm-Noncommercial-1.0.0`).
For commercial licensing, app store or hardware redistribution, or other commercial inquiries,
please contact the copyright holder (`Tiggy-Chan`).

Bako incorporates, builds against, or adapts the following third-party components.
Each third-party component remains governed by its own upstream copyright and license terms,
and nothing in Bako's root [`LICENSE`](LICENSE) restricts or modifies the rights granted
by these upstream licenses.

---

## 1. Core Native Runtimes & Upstream Repositories

### scsonic/libQwenImage21 — Apache-2.0
- **Source**: <https://github.com/scsonic/libQwenImage21>
- **Copyright**: Copyright 2026 scsonic
- **License**: Apache License 2.0 (<https://www.apache.org/licenses/LICENSE-2.0>)
- **Scope & Modifications**: The `runtime/mnn/` Android library module (formerly `qwenimage21/`) and initial conversion utilities under `tools/export/` (formerly `export/`) originated from `scsonic/libQwenImage21` and have been modified and extended in Bako (including 16 KB ELF page alignment, Turbo conversion support, and JNI updates).

### Alibaba MNN — Apache-2.0
- **Source**: <https://github.com/alibaba/MNN> (forked branch `scsonic/MNN` `qwen-image-21`)
- **Copyright**: Copyright 2018 Alibaba Group Holding Limited
- **License**: Apache License 2.0 (full text bundled in `third_party/MNN/LICENSE.txt` and `app/src/main/assets/llm_runtime_license.txt`)
- **Modifications**: Built with Bako patches under `patches/mnn-*.patch` (`mnn-qwen-image-official-turbo.patch`, `mnn-elephant-decision.patch`, `mnn-362-llm-compat.patch`).

### llama.cpp & ggml — MIT
- **Source**: <https://github.com/ggml-org/llama.cpp>
- **Copyright**: Copyright (c) 2023-2026 The ggml authors
- **License**: MIT License (full text bundled in `third_party/llama.cpp/LICENSE`, `app/src/main/assets/llama_runtime_license.txt`, and `app/src/main/assets/licenses/ggml.txt`)
- **Bundled Vendor Libraries**: `nlohmann/json` (MIT), `stb` (MIT / Public Domain), `miniaudio` (Unlicense / MIT-0).
- **Modifications**: Built with Bako patches under `patches/llama-*.patch` (`llama-elephant-decision.patch`, `llama-qwen4-tokenizer.patch`, `llama-offload-kqv-flash-attn.patch`).

### stable-diffusion.cpp — MIT
- **Source**: <https://github.com/leejet/stable-diffusion.cpp>
- **Copyright**: Copyright (c) 2023 leejet
- **License**: MIT License (full text bundled in `third_party/stable-diffusion.cpp/LICENSE` and `app/src/main/assets/licenses/stable-diffusion.cpp.txt`)
- **Modifications**: Built with Bako patches under `patches/sd-*.patch` (`sd-opencl-conv3d-bias.patch`, `sd-piflow-h3.patch` referencing the Apache-2.0 scheduler design from [Lakonik/ComfyUI-piFlow](https://github.com/Lakonik/ComfyUI-piFlow)).
- **Transitive Libraries**:
  - `libwebm` — BSD-3-Clause (Copyright (c) 2010, Google Inc.)
  - `libwebp` — BSD-3-Clause (Copyright (c) 2010, Google Inc.)
  - `oniguruma` — BSD-2-Clause (Copyright (c) 2002-2021 K.Kosako; `app/src/main/assets/licenses/oniguruma.txt`)
  - `utf8proc` — MIT + Unicode Data License (`app/src/main/assets/licenses/utf8proc.txt`)
  - `darts_clone` — BSD-2-Clause
  - `zip` / `miniz` — Unlicense / MIT

### audio.cpp — Apache-2.0
- **Source**: <https://github.com/0xShug0/audio.cpp>
- **Copyright**: Copyright 2026 ShugoAI LLC
- **License**: Apache License 2.0 (full text & bundled notices in `app/src/main/assets/licenses/audio.cpp.txt`)
- **Transitive Libraries**: `ggml` (MIT), `sentencepiece` (Apache-2.0), `cJSON` (MIT), `libyaml` (MIT), `utf8proc` (MIT), `cpp-httplib` (MIT), `miniaudio` (Unlicense / MIT-0), `earshot_vad` (MIT).

### Arm KleidiAI — Apache-2.0
- **Source**: <https://github.com/ARM-software/kleidiai>
- **License**: Apache License 2.0

### Khronos OpenCL / Vulkan / SPIR-V Headers & OpenCL ICD Loader — Apache-2.0 / MIT
- **Sources**: `KhronosGroup/OpenCL-Headers`, `KhronosGroup/OpenCL-ICD-Loader`, `KhronosGroup/Vulkan-Headers`, `KhronosGroup/SPIRV-Headers`
- **License**: Apache License 2.0 / MIT

---

## 2. Android / JVM Dependencies

- **AndroidX, Jetpack Compose, Lifecycle, DocumentFile** — Apache-2.0 (Google / AOSP)
- **Kotlin & kotlinx.coroutines** — Apache-2.0 (JetBrains)
- **ONNX Runtime Android (`com.microsoft.onnxruntime:onnxruntime-android`)** — MIT (Microsoft Corporation)
- **Silero VAD v6.2 (`silero_vad.onnx`)** — MIT (Copyright (c) 2020-present Silero Team, <https://github.com/snakers4/silero-vad>; bundled in `app/src/main/assets/speech/silero_vad.onnx`)
- **Smart-Turn v3.2 (`smart-turn-v3.2-cpu.onnx`)** — BSD-2-Clause (Copyright (c) 2024-2025 Daily, <https://github.com/pipecat-ai/smart-turn>; bundled in `app/src/main/assets/speech/smart-turn-v3.2-cpu.onnx`)
- **Haze (`dev.chrisbanes.haze:haze`)** — Apache-2.0 (Chris Banes)
- **JUnit 4 (`junit:junit`, test only)** — Eclipse Public License 1.0
- **org.json (`org.json:json`, test only)** — Public Domain / JSON License

---

## 3. Qualcomm Hexagon HTP NPU Toolchain Note

The optional Hexagon DSP skeleton binaries (`app/src/main/assets/hexagon/libggml-htp-*.so`) are
compiled from `llama.cpp`'s `ggml-hexagon` backend using the Qualcomm Snapdragon Android toolchain
image (`ghcr.io/snapdragon-toolchain/arm64-android`). No Qualcomm Hexagon SDK development tools or
headers are redistributed in this repository. Use or commercial redistribution of binaries built with
the Qualcomm Hexagon SDK remains subject to applicable Qualcomm Hexagon SDK license terms.

---

## 4. Model Weights

Bako does **not** bundle any large generative LLM, image, music, video, ASR, TTS, OCR, or decision
model weights in its source repository or APK releases.
Only two lightweight open-source speech turn-detection ONNX utilities (`silero_vad.onnx` under MIT
and `smart-turn-v3.2-cpu.onnx` under BSD-2-Clause) are bundled under `app/src/main/assets/speech/`
for offline voice activity and end-of-turn detection.
All generative model weights (e.g., Qwen, Inkling-2, Elephant-1, OneJev, MOSS-Image, Wan2.2, MiniMax-H3,
YuE2, Ming-3.0-tts, SenseVoice, PaddleOCR-VL, BiRefNet-lite, Real-ESRGAN) are downloaded
independently by users and remain governed by their respective publishers' licenses.

---

## 5. Community Companion Character Artwork (`community` Flavor Only)

The `community` (non-commercial GitHub) distribution flavor optionally bundles curated community fan-art
companion packs under `app/src/community/assets/pets/`. These third-party non-commercial illustrations are
**physically excluded** from the `playStore` commercial flavor (which ships only Bako's own `bako-chan`
and seasonal official Bako-chan outfits plus user-imported `.zip` packs and local DIY character generation).

- **DeepSeek 鲸娘 (`deepseek-chan`)** — Original Character Design by **上善无形** under **CC BY-NC-SA 4.0** (<https://creativecommons.org/licenses/by-nc-sa/4.0/>); derivative illustration remix by **ZipZipPipe** (non-commercial, attribution required). Reference sources: <https://github.com/shuaizenge/ai-girls>, <https://www.pixiv.net/artworks/148186519>, <https://www.bilibili.com/video/BV1tE9XBbErS>.
- **Community AI-Girl Series (`gemini-chan`, `claude-chan`, `gpt-chan`, `kimi-chan`, `glm-chan`, `minimax-chan`, `qwen-chan`, `jev-chan`)** — Illustrations by **ZipZipPipe**, curated via `shuaizenge/ai-girls` (<https://github.com/shuaizenge/ai-girls>, Pixiv <https://www.pixiv.net/artworks/148186519>, Bilibili <https://www.bilibili.com/video/BV1tE9XBbErS>). Strictly non-commercial community fan-art with artist attribution required; not affiliated with or endorsed by any AI vendor.
