# Historical Bug-to-Property-Test Ledger

Every bug ever fixed in the repository's git history (all 38 `fix(...)` commits + embedded bugfixes + 17 newly discovered Z3/audit counterexamples `CE-1..CE-17`) is mapped below to an automated randomized/exhaustive property test or contract verifier.

## Automated Property & Formal Suites

- **Kotlin Historical Bug & Counterexample Property Suite**: [`HistoricalBugPropertyTest.kt`](../app/src/test/java/com/tiggy/bako/HistoricalBugPropertyTest.kt)
- **Kotlin Qwen4 / Hub / WAV / Reasoning Property Suite**: [`Qwen4AndBugRegressionPropertyTest.kt`](../app/src/test/java/com/tiggy/bako/Qwen4AndBugRegressionPropertyTest.kt)
- **C++17 ASan+UBSan Property & Exhaustive Verifier**: [`LlamaRuntimePlanPropertyTest.cpp`](../runtime/core/tests/LlamaRuntimePlanPropertyTest.cpp)
- **Z3 4.15.3 Machine-Checked SMT Proofs & Counterexamples**: [`tools/verify/verify_invariants.py`](../tools/verify/verify_invariants.py)
- **14-Locale & Flavor Integrity Checks**: [`L10nIntegrityTest.kt`](../app/src/test/java/com/tiggy/bako/L10nIntegrityTest.kt), [`FlavorContractTest.kt`](../app/src/test/java/com/tiggy/bako/FlavorContractTest.kt), [`tools/check_l10n.py`](../tools/check_l10n.py)

---

## Complete Git History Mapping (38/38 `fix` Commits + Embedded Fixes)

| ID | Commit | Root Cause Fixed | Property / Contract Test |
| :--- | :--- | :--- | :--- |
| BUG-01 | `de6fbac` | Tiny VAE missing from conversion pipeline | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-02 | `17b1178` | Cleartext config, FileProvider, nested scroll | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-03 | `67e49b9` | Video UI starvation & WebM generation args | `HistoricalBugPropertyTest.propertyVideoAndImageCommandsHoldMmapVaeTilingAndRamBudgetInvariants` |
| BUG-04 | `9a065a1` | Video/music CLI args (`vae=CPU` on OpenCL) & progress parser | `HistoricalBugPropertyTest.propertyVideoAndImageCommands...` + `propertySdCliProgressParser...` |
| BUG-05 | `c1fec63` | Image capability bounds & cancellation lifecycle | `ImageCapabilitiesTest` + `HistoricalBugPropertyTest` |
| BUG-06 | `f1d6da5` | Conversion & deployment hardening | `tools/export/test_conversion_utils.py` (`python3 -m unittest`) |
| BUG-07 | `872bc37` | GGUF `<think>` handling, stop markers, context clamp, single-file SD loading | `Qwen4AndBugRegressionPropertyTest.propertySplitReasoning...` + `HistoricalBugPropertyTest.propertySdCliProgressParser...` |
| BUG-08 | `3bb9cb3` | MNN `tokenizer.mtok` bundles, 401/403/404 no-retry, HF token host scoping | `HistoricalBugPropertyTest.propertyHubAuthScopingMnnMtokAndH3MobileRanking` + `ResumableHttpDownloaderTest` |
| BUG-09 | `fa333b5` | Model search, chip ellipsis, decision defaults | `DecisionProtocolTest` + `HistoricalBugPropertyTest.propertyLocaleChatArchiveOrganizerAndDecisionInvariants` |
| BUG-10 | `252df50` | OpenCL 3.0 dlopen with CPU fallback & capability lattice | `Qwen4AndBugRegressionPropertyTest.propertyBackendPrefBijectionAndCapabilityLattice` |
| BUG-11 | `d73cccd` | Light/dark adaptive brand launcher icons | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-12 | `7fb1ec3` | UTF-16 JNI strings & multi-byte UTF-8 boundary guards | `HistoricalBugPropertyTest.propertyUtf8StreamDecoderPreservesUnicodeUnderArbitraryByteCuts` + `LlamaRuntimePlanPropertyTest` |
| BUG-13 | `026764b` | Privacy hardening, Android 15 FGS types, 14-locale i18n, chat archive | `HistoricalBugPropertyTest.propertyLocaleChatArchiveOrganizerAndDecisionInvariants` + `L10nIntegrityTest` |
| BUG-14 | `19d8688` | Clean default Decision choice options | `DecisionProtocolTest` + `HistoricalBugPropertyTest.propertyLocaleChatArchiveOrganizerAndDecisionInvariants` |
| BUG-15 | `6b9d170` | Cross-backend inplace bias add after CPU Conv3D in OpenCL Wan2.2 | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-16 | `115c372` | Shallow submodule `git describe` & NDK path expansion in CI | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-17 | `efd8017` | Recursive submodule init (`libwebp`/`libwebm`) in CI | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| BUG-18 | `29c5191` | Mobile-first MiniMax-H3 ranking, AA HTTP retry, clean labels | `HuggingFaceHubClientTest` + `LiveLeaderboardParserTest` |
| BUG-19 | `9dc8638` | Reset download retry budget on forward progress & `fetchText` retries | `ResumableHttpDownloaderTest` + `HistoricalBugPropertyTest.propertyHubAuthScopingMnnMtokAndH3MobileRanking` |
| BUG-20 | `5c52ddf` | Reshaped Qwen3-VL vision tensor guard, H3 audio VAE progress, sub-second duration | `HistoricalBugPropertyTest.propertySdCliProgressParserInvariantUnderArbitraryChunkSplits` |
| BUG-21 | `81a2166` | Android 15/16 FGS cold-start crash & keep-alive | `ModelDownloadServiceContractTest` + `HistoricalBugPropertyTest.propertyRepoPatches...` |
| BUG-22 | `67e0fe6` | MiniMax-H3 disk streaming enabled & remove QQ QR from APK | `HistoricalBugPropertyTest.propertyVideoAndImageCommands...` + `propertyRepoPatches...` |
| BUG-23 | `5f7a798` | Preserve MiniMax-H3 native 256×256 ViT RoPE tiling (omit `--vae-tiling`) | `HistoricalBugPropertyTest.propertyVideoAndImageCommandsHoldMmapVaeTilingAndRamBudgetInvariants` |
| BUG-24 | `c77b725` | Composer prompt reset & state reducer invariants | `QwenUiStateTest` |
| BUG-25 | `3ef9814` | MNN 3.6.2 chat compat, GGUF OOM fallback, Hexagon multi-session safety | `LlamaRuntimePlanPropertyTest.ProveHexagonIovaInvariants` (50,000 cases) + Z3 `INV-1` |
| BUG-26 | `2aa308f` | Universal `--mmap`, `--params-backend disk`, monotonic 12/16/24GB RAM budgets | `HistoricalBugPropertyTest.propertyVideoAndImageCommands...` + Z3 `INV-26` |
| BUG-27 | `b56535a` | Sidebar pin-bucket ordering & scroll/search state | `HistoricalBugPropertyTest.propertyLocaleChatArchiveOrganizerAndDecisionInvariants` |
| BUG-28 | `e36901e` | GPU fallback, lazy SSE commit before first token, 16kHz WAV resampler (all 4 CEs) | `Qwen4AndBugRegressionPropertyTest.propertyWavResampler...` + `LocalApiServerIntegrationTest` |
| BUG-29 | `d09478f` | Long model chip ellipsis & localized API modality badges | `L10nIntegrityTest` + `tools/check_l10n.py` |
| BUG-30 | `5f5907f` | `SO_REUSEADDR` & hot-reload runtime config without socket restart | `LocalApiServerIntegrationTest` |
| BUG-31 | `f694d59` | Process-wide failed GPU backend blacklist (never blacklists CPU/Auto) | `HistoricalBugPropertyTest.propertyGpuBlacklistNeverPoisonsCpuOrAuto` |
| BUG-32..35 | `8235b1b`, `2278a62`, `4f99534`, `9ff0926` | Single-use `:engine` worker lifecycle, recycle race, DeadObjectException retry, reap cooldown | `InferenceWorkerProtocolTest` + `HistoricalBugPropertyTest.propertyUtf8StreamDecoder...` |
| BUG-36 | `f45f46f` | Exclude lazy PLE shard from Qwen4 RAM estimate, prefer F16 mmproj over BF16, mobile quant sort | `Qwen4AndBugRegressionPropertyTest.propertySplitGgufGrouping...` & `propertyMmprojPreference...` |
| BUG-37 | `4918052` | Qwen4 pre-tokenizer & official Qwen4 chat template (`<think>` balance) | `LlamaRuntimePlanPropertyTest.ProveNgramAndTemplateInvariants` |
| BUG-38 | `82cedab` | Cross-backend inplace ops causing Adreno OpenCL `dst->extra` crash | `HistoricalBugPropertyTest.propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts` |
| EMB-01..05 | `186006d`, `5613d3c`, `0634ac3`, `2e58416`, `f14a54f` | 1M Hexagon IOVA/QSA/MTP, thinking-budget non-starvation, live XML/bare tool-call SSE, peer token revocation, dual-flavor isolation | `LlamaRuntimePlanPropertyTest` + `LocalApiServerIntegrationTest` + `RemotePeerIntegrationTest` + `FlavorContractTest` |
| CE-01..17 | `exp/repo-100x-slim-prove` | 17 newly discovered Z3 & audit counterexamples (SSRF host bypass, expired peer approval, 32-bit chunked HTTP overflow, >2GB Content-Length, zip dir bomb, DOCX bomb, GGUF nested-array DoS & dup keys, cosine NaN, ABC duration/VLQ overflow, off-screen floating pet, affinity Int overflow, first-shake cooldown drop, NFC EOF/1024B cap, diff truncation count, Hexagon `fitted==0` clamp, UTF-8 OOB underflow, chunker `lastIndexOf` > `hardEnd`) | `HistoricalBugPropertyTest` + `LlamaRuntimePlanPropertyTest` + `tools/verify/verify_invariants.py` (23/23 Z3 checks) |
