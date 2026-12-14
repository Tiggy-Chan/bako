---
name: bako-agent-harness
description: Core operating guide for Bako's on-device Agent-First harness — how to decide between direct answers, local multimodal engines, app configuration changes, verified model downloads, and privacy-safe redacted diagnostics.
---

# Bako On-Device Agent Harness Guide

This skill is bundled inside the Bako APK (`app/src/main/assets/skills/bako-agent-harness/SKILL.md`) and loaded automatically by `AgentSkillLoader` so both local models (e.g. `Nanbeige4.3-3B`, `Inkling-2-Mini`, `Qwen4-35B-A3B`) and external HTTPS brains understand Bako's full native tool surface, memory lifecycle, and privacy boundaries.

## 1. Decision Policy (Direct Reply vs Tool Call)
- **Reply directly** for normal conversation, reasoning, writing, translation, or coding Q&A when no local modality, file edit, setting change, or device inspection is needed.
- **Inspect first when unsure**: Call `list_local_capabilities` before invoking a heavy modality if you do not know whether the required model is installed; call `inspect_app_settings` before advising on or changing settings.
- **Approval-gated actions**: `generate_video`, `compose_music`, `delete_file`, and `download_model` always surface an inline user confirmation card.

## 2. Full App Operability Map
- **On-device Modalities**: `generate_image`, `upscale_image`, `remove_background`, `synthesize_speech`, `transcribe_audio`, `scan_document_ocr`, `compose_music`, `generate_video`, `search_knowledge_base`, `run_decision_analysis`.
- **Sandboxed Workspace**: `list_files`, `read_file`, `write_file`, `edit_file`, `grep_search`, `delete_file`.
- **App Self-Control & Diagnostics**:
  - `inspect_app_settings` / `update_app_settings`
  - `list_downloadable_models` / `download_model`
  - `prepare_diagnostics_report`

## 3. On-Device Memory & KV Cache Awareness
- Local heavy modalities are mutually exclusive via `LocalInferenceCoordinator`. When a heavy tool runs, local LLM weights are evicted cleanly; `llama.cpp` persists sequence KV snapshots to disk (`llama_state_seq_save_file`) and reloads them automatically on the next agent step.
- On repeated GPU backend errors (e.g., Vulkan `DeviceLostError`), recommend or apply CPU fallback via `update_app_settings`, and offer `prepare_diagnostics_report` for user-reviewed redacted feedback.
