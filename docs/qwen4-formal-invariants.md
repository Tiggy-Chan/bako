# Qwen4-35B-A3B & Heterogeneous Inference — Formal Invariants, Proofs & Counterexamples

This document catalogs the implicit invariants extracted across Omni Pocket's Qwen4-35B-A3B, Qualcomm Hexagon HTP NPU, Adreno OpenCL GPU, MTP speculative decoding, Hub split-GGUF, and WAV audio stacks, together with either a formal proof or a concrete counterexample that was fixed and encoded into automated property tests.

---

## Verification Artifacts

- **Pure C++17 Core + Compile-Time Bijection Proofs**: [`LlamaRuntimePlan.h`](../app/src/main/cpp/LlamaRuntimePlan.h) and `static_assert` proofs in [`LlamaChatSession.cpp`](../app/src/main/cpp/LlamaChatSession.cpp).
- **Host C++17 Property & Exhaustive Verifier (ASan + UBSan)**: [`LlamaRuntimePlanPropertyTest.cpp`](../app/src/test/cpp/LlamaRuntimePlanPropertyTest.cpp) (70,000+ randomized + exhaustive cases).
- **JVM Kotlin Property-Test Suite**: [`Qwen4AndBugRegressionPropertyTest.kt`](../app/src/test/java/com/tiggy/qwenimage/Qwen4AndBugRegressionPropertyTest.kt).

---

## Invariant Ledger (Proved or Counterexample-Fixed)

### INV-1 — Per-Session Hexagon HTP IOVA Safety Bound
- **Statement**: For every Hexagon HTP virtual session $s \in [0, k)$ with hardware vmem $V_{\text{hw}} = 3192\text{ MiB}$ (Snapdragon 8 Gen 3 v75) and safety ceiling $V_{\text{safe}} = 3000\text{ MiB}$:
  $$\frac{W_{\text{offload}}}{k} + C(\text{n\_ubatch}) + O_{\text{kv+rs+mtp}} \le V_{\text{safe}} < V_{\text{hw}}$$
  and `modelParams.no_host = true` so CPU-resident tables (`token_embd`, 11.52 GB lazy `per_layer_token_embd`) never consume HTP FastRPC IOVA.
- **Original Counterexample (Observed on SM8650)**: With `no_host = false`, `n_ubatch = 512`, and `mtp.n_ubatch = 512`, `sched_reserve` allocated `3457 MiB` compute + `846 MiB` MTP + `1196 MiB` `HTP0-HOST`, triggering `ggml-hex: fastrpc_mmap failed (error 0x1)` and a `noexcept` destructor `SIGABRT`.
- **Fix & Proof**: `PlanHexagonOffload()` in `LlamaRuntimePlan.h` enforces `noHost = true`, caps `mtpBatch <= 64 / mtpUbatch <= 32`, adaptively selects `ubatch = 128` (when $W/k \le 1720\text{ MiB}$) or `ubatch = 64` (when $W/k \le 2620\text{ MiB}$), and bounds `nGpuLayers = floor(blockCount * totalSafeWeightBytes / hexBytes)` otherwise. Verified over **50,000 randomized model/device topologies** with ASan+UBSan and verified on real SM8650 hardware.

### INV-2 — Zero Per-Layer MoE Accelerator Ping-Pong
- **Statement**: For any MoE model (`expertCount > 0`), `PlanHexagonOffload()` never assigns `OpenCL` into the LLM layer-split device array (`!plan.spillDenseToOpenCl`); instead OpenCL is dedicated exclusively to dense FP16 vision encoding (`mmproj-F16.gguf`).
- **Original Counterexample (Observed on Adreno 750)**: Splitting Qwen4-35B-A3B MoE across OpenCL (dense) + CPU (routed experts) induced 80+ GPU↔CPU sync barriers per forward pass, degrading decode **4.26×** (`9.57 → 2.25 tok/s`).
- **Proof**: Direct boolean guard `in.expertCount == 0` in `PlanHexagonOffload()`, asserted across all 50,000 property cases.

### INV-3 — Exact Bijection Between Preload Quant Classifier and `ggml-hexagon`
- **Statement**: `IsHexagonNativeTypeCode(t)` returns `true` iff `ggml-hexagon.cpp` natively accelerates `ggml_type(t)`.
- **Original Counterexample**: Unsloth `UD-IQ2_XXS` contains 72/123 MoE expert tensors in `IQ2_XS / IQ2_S / IQ3_XXS` (~5.71 GiB) unsupported by `ggml-hexagon`, causing misestimation of HTP memory usage and unexpected CPU fallback. Also `GGML_TYPE_Q2_0 = 42` was initially missed before checking `ggml.h`.
- **Proof**: Compile-time `static_assert` bijection in `LlamaChatSession.cpp` checking every supported & excluded `GGML_TYPE_*` enumerator against `IsHexagonNativeTypeCode`.

### INV-4 — MTP Speculative Rollback Bound (`n_rs_seq`)
- **Statement**: Every speculative verify batch has $n_{\text{verify}} = 1 + d \le n_{\text{rs\_seq}}$ so recurrent DeltaNet state rollback (`llama_memory_seq_rm`) can never fail due to insufficient rollback slots, and $pos + 1 + d < n_{\text{ctx}}$, and $\text{generated} + d \le \text{maxNewTokens}$.
- **Original Counterexample**: `LlamaChatSession.cpp` previously checked only `llama_n_rs_seq(ctx) > 0` without bounding `maxStepDrafts <= n_rs_seq - 1`. Raising `kMaxDrafts` beyond `n_rs_seq - 1` or encountering `n_rs_seq == 1` would invalidate recurrent state on the first draft rejection.
- **Fix & Proof**: `ComputeMtpMaxStepDrafts()` explicitly takes `min(maxDrafts, nRsSeq - 1, maxNewTokens - generated, ctxTokens - currentPos - 2)`. Exhaustively verified across the full cross-product of `(maxDrafts, nRsSeq, ctx, pos, maxNew, gen)`.

### INV-5 — Algebraic Equivalence & NaN/Inf Safety of MTP Top-2 Gate
- **Statement**: For any logit vector $z \in \mathbb{R}^V$ and threshold $p_{\min} \in (0, 1)$, if $z_{(1)} - z_{(2)} < \ln\frac{p_{\min}}{1 - p_{\min}}$, then $\text{softmax}(z)_{(1)} < p_{\min}$. Furthermore, any non-finite element ($\text{NaN}, \pm\infty$) causes strict rejection.
- **Proof**:
  $$\text{softmax}(z)_{(1)} = \frac{1}{1 + e^{z_{(2)} - z_{(1)}} + \sum_{k \ge 3} e^{z_{(k)} - z_{(1)}}} \le \frac{1}{1 + e^{z_{(2)} - z_{(1)}}}$$
  When $z_{(1)} - z_{(2)} < \ln\frac{p_{\min}}{1 - p_{\min}}$, $e^{z_{(2)} - z_{(1)}} > \frac{1 - p_{\min}}{p_{\min}}$, hence $\frac{1}{1 + e^{z_{(2)} - z_{(1)}}} < p_{\min}$. Q.E.D. Verified empirically against full double-precision softmax across 5,000 random distributions + adversarial NaN/±Inf vectors.

### INV-6 — KV Cache Token Mirror Consistency Under MTP Stop Markers
- **Statement**: At every loop boundary, `impl_->kvTokens` equals the exact sequence of non-EOG tokens committed into `llama_get_memory(ctx)`.
- **Original Counterexample**: During MTP verification, `nAccepted` was incremented *before* `emitSampledToken` detected string stop markers (`<|im_end|>`, `<|eot_id|>`, etc.), risking committing an unemitted stop token into `kvTokens` and persistent disk KV cache.
- **Fix**: Increment `nAccepted` strictly after `emitToken(tgt)` confirms `!hitEog && !stoppedByCb`.

### INV-7 — OpenCL Vision `mtmd` Initialization Order
- **Statement**: Before `mtmd_model_load()` queries `ggml_backend_buft_get_alignment(buft)` on an accelerator device (e.g. `OpenCL0` when LLM runs on `HTP0..HTP3`), `dev_ctx->backend_ctx` must be non-null.
- **Original Counterexample (Observed on SM8650)**: Upstream `mtmd.cpp:946` called `ggml_backend_opencl_buffer_type_get_alignment` before `ggml_backend_dev_init(OpenCL0)`, dereferencing `NULL + 0x60` (`SIGSEGV`).
- **Fix**: `LlamaChatSession::Load` initializes `visionBackendKeepAlive = ggml_backend_dev_init(visionDev, nullptr)` prior to `mtmd_init_from_file` and frees it strictly after `mtmd_free` in `Impl::Clear()`.

### INV-8 — Split-GGUF Path Parser & Hub Grouping Invariants
- **Statement**: A split GGUF filename is valid iff $2 \le \text{total} \le 64$, $1 \le \text{idx} \le \text{total}$, and prefix is non-empty. A grouped Hub option is downloadable (`splitWarning == null`) iff its sorted indices equal $[1, 2, \dots, N]$.
- **Original Counterexample**: Native `IsSplitGgufPath` previously omitted checking `shardIndex`, accepting `-00000-of-00002.gguf` and `-00099-of-00002.gguf`.
- **Fix & Proof**: `ParseSplitGgufPath()` enforces `1 <= idx <= total` and `2 <= total <= 64`, exhaustively verified over all $\binom{65}{2} - 1 = 2079$ valid pairs plus 10,000 fuzz strings and 250 Kotlin split-group permutations.

### INV-9 — Multimodal `mmproj` Filename-Only Precision Ordering
- **Statement**: Vision projector selection strictly prefers `Q8_0 < F16/FP16 < BF16 < F32` based on the basename only, invariant to parent directory names.
- **Original Counterexample**: Checking `fullPath.contains("bf16")` misclassified `BF16/mmproj-F16.gguf` as BF16; earlier `"bf16".contains("f16")` misclassified `mmproj-BF16.gguf` as F16.
- **Fix & Proof**: Match strictly on `path.substringAfterLast('/')`, verified across 200 randomized adversarial directory/filename permutations.

### INV-10 — Prompt-Lookup N-gram Soundness
- **Statement**: Any token sequence $D = [d_0, \dots, d_{m-1}]$ drafted by `LookupPromptNgramDraft(H, maxDrafts, n)` satisfies $|D| \le \text{maxDrafts}$ and $\exists\, i < |H| - n$ such that $H[i..i+n) = H[|H|-n..|H|)$ and $H[i+n..i+n+m) = D$.
- **Proof**: Verified by explicit witness check across 5,000 randomized histories in `LlamaRuntimePlanPropertyTest.cpp`.

### INV-11 — Qwen4 Prompt `<think>` Tag Balance
- **Statement**: For any conversation history (including assistant turns echoing prior `<think>...</think>` blocks and `developer` roles), `FormatQwen4Prompt(msgs, thinking)` produces `#(<think>) == #(</think>)` when `thinking == false`, `#(<think>) == #(</think>) + 1` when `thinking == true`, and zero unmapped `developer` role headers.
- **Original Counterexample**: Echoed assistant messages starting with `<think>...</think>` caused double `<think></think><think>...</think>` blocks.
- **Fix & Proof**: `StripLeadingThinkBlock()` normalizes assistant history; verified in `LlamaRuntimePlanPropertyTest.cpp`.

### INV-12 — Pure-Kotlin WAV Resampler Totality & Duration Preservation
- **Statement**: For any valid RIFF/WAVE PCM16 or IEEE-Float32 file (including `data`-before-`fmt`, 0-byte `JUNK` chunks, and non-finite `NaN`/`±Inf` Float32 samples), `resamplePcmWavToMono16k()` either returns `false` without throwing or writes a valid 16 kHz mono 16-bit PCM WAV preserving duration within 10 ms.
- **Original Counterexamples**: (a) `maxDurationSec <= 0` threw `IllegalArgumentException` inside `coerceIn(1L, maxOutSamples)`; (b) `data` before `fmt ` aborted prematurely; (c) 0-byte chunks stopped scanning via `nextPos <= payloadPos`; (d) non-finite Float32 samples propagated `NaN`/`±Inf`.
- **Fix & Proof**: All 4 counterexamples fixed in [`AudioRecorderHelper.kt`](../app/src/main/java/com/tiggy/qwenimage/engine/AudioRecorderHelper.kt) and verified across 80 randomized adversarial WAV inputs in `Qwen4AndBugRegressionPropertyTest.kt`.
