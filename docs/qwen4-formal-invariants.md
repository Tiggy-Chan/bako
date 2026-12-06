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

### INV-13 — Ultra-Long 1M (`1,048,576`) Context Hexagon IOVA & CPU-Pinned QSA/Flash-Attention Invariant
- **Statement**: For any Hexagon HTP session with `n_ctx > 65,536` (up to `1,048,576`), `ShouldOffloadKqvToHexagon(ctxLen, true) == false` places the KV + QSA indexer caches in host LPDDR5X RAM; every KV/QSA/flash-attention op (`ggml_flash_attn_ext`, `cpy_k`/`cpy_v`, `kpool` gather/mean/norm/RoPE/scatter, `ggml_top_k_mask`) stays pinned to `backend_cpu`; `CPU` compute buffers do not steal `HTP0-HOST` IOVA; and at `n_ctx >= 524,288`, `ResolvePreferredKvQuantMode()` enforces `Q4_0` (`kv=2`) while `ShouldEnableMtpForContext()` disables the secondary MTP context and `ResolveUltraLongContextUbatch()` caps `n_ubatch <= 64`.
- **Original Counterexamples (Observed on SM8650 @ 256K–1M)**:
  1. Upstream `llama-graph.cpp` (`build_attn_mha`) omitted `ggml_backend_sched_set_tensor_backend(sched, cur, backend_cpu)` on the `use_flash_attn` branch, and `llama-context.cpp` (`resolve_fused_ops`) compared CPU `fused top-k mask` against `model.dev_layer(il)` (`HTP0`), disabling `ggml_top_k_mask`.
  2. In `qwen4exp.cpp` (`build_qsa_sel`), `rows = [128, 16, n_ctx/16]` (`128 MiB` @ 256K, `512 MiB` @ 1M) had its k-pool mean/norm/RoPE loop scheduled onto `HTP0..HTP3`, causing the scheduler to stage multi-hundred-MiB copies on every HTP session (`HTP0=657.80`, `HTP1=1177.18`, `HTP2=1177.54`, `HTP3=1177.53 MiB` = `4.26 GiB` compute) and breach `3,192 MiB` HTP IOVA (`fastrpc_mmap failed`, error `0x1`).
- **Fix & Proof**: [`patches/llama-offload-kqv-flash-attn.patch`](../patches/llama-offload-kqv-flash-attn.patch) + pure C++17 policies in `LlamaRuntimePlan.h` (verified in `LlamaRuntimePlanPropertyTest.cpp`). On real SM8650 hardware at **`n_ctx = 1,048,576` (1M)** with 100% HTP-offloaded `Qwen4-35B-A3B-HEX-IQ2_XXS` + OpenCL Vision (`mmproj-F16.gguf`), HTP compute scratchpads dropped **118×** (`4,361.39 MiB → 36.95 MiB` @ `ubatch=16`, `116.05 MiB` @ `ubatch=64`), completing cold load in `29.6–31.8s`, 1M prefill at **`38.0–55.2 tok/s`**, and sustained 11,276-token `xhigh` Anthropic `/v1/messages` generation at **`5.5 tok/s`** (`finish=eog`, zero LMKD kills).

### INV-14 — Thinking-Budget Non-Starvation & Live Anthropic SSE Tool-Call Streaming
- **Statement**: For any reasoning tier `effort != Off` and `maxNewTokens > 64`, `ComputeEffectiveThinkingBudget(maxNewTokens, requestedBudget, effort)` satisfies $64 \le B < \text{maxNewTokens}$ and always reserves $\ge \min(\text{maxNewTokens}/2, \text{clamp}(\text{maxNewTokens}/4, 512, 4096))$ tokens for the post-`</think>` response/tool call. In `LocalApiServer`, every `<think>`, prose, JSON `<tool_call>`, wrapped Qwen XML `<tool_call><function=...>`, and bare `<function=...>` token streams live via Anthropic `thinking_delta` / `text_delta` / `input_json_delta` events without buffering multi-minute tool payloads.
- **Original Counterexamples (Observed via live Claude Code v2.1.319 on SM8650)**:
  1. Unconstrained `xhigh` reasoning on open-ended SVG geometry consumed 100% of `max_tokens = 16,384` inside `<think>`, leaving an empty post-think response.
  2. Buffering `<tool_call>` payloads for 10+ minutes triggered Claude Code's content-idle stream watchdog even with 8s `ping` events.
  3. `Qwen4-35B-A3B` emitted bare `<function=Bash><parameter=command>...</parameter></function>` without the outer `<tool_call>` wrapper.
- **Fix & Proof**: `ComputeEffectiveThinkingBudget()` + non-BOS `TokenizeFragment("\n</think>\n\n")` injection (maintaining INV-6 KV mirror consistency) in `LlamaChatSession.cpp`, plus live JSON/XML/bare-function SSE streaming in `LocalApiServer.kt` and `LocalApiProtocol.kt`; verified by C++17 ASan+UBSan property tests and JVM integration tests (`LocalApiServerIntegrationTest`).

---

## Real-Device Verification (Snapdragon 8 Gen 3 · 24 GB · Android 16)

Measured on physical hardware (`Qwen4-35B-A3B`, 40 trunk layers + 1 MTP layer + 11.52 GB lazy flash PLE + `mmproj-F16.gguf`):

| Mode / Quant | Offloaded to HTP | Long Prefill (~1,500 tok) | Short TTFT (ZH / Code) | Warm Decode (128 tok ZH / Code) | App `VmRSS` / `VmHWM` |
| :--- | :---: | :---: | :---: | :---: | :---: |
| KleidiAI CPU (`UD-IQ2_XXS`) | 0% | 75.5s (~20.6 tok/s) | 2.75s / 3.43s | 9.57 / 9.28 tok/s | 14.49 / 14.49 GiB |
| OpenCL + CPU (`UD-IQ2_XXS`) | 0% | 105.1s (~14.4 tok/s) | 3.46s / 4.73s | 2.25 / 2.40 tok/s | 12.95 / 13.03 GiB |
| Hexagon HTP (`UD-IQ2_XXS`, mixed) | 41.5% (5.52 GiB) | 51.41s (~29.5 tok/s) | 2.25s / 2.46s | 8.03 / 8.28 tok/s | 6.95 / 11.37 GiB |
| **Hexagon HTP + 3-Way (`HEX-IQ2_XXS`, 4K–64K, MTP)** | **100% (10.20 GiB across `HTP0..3`)** | **27.29s (~55.6 tok/s, 2.77×)** | **1.06s / 1.48s (2.59×)** | **10.07 / 9.87 tok/s** | **0.25 / 9.15–10.39 GiB** |
| **Hexagon HTP + 3-Way (`HEX-IQ2_XXS`, 1M = `1,048,576`, Q4_0 KV)** | **100% (10.20 GiB across `HTP0..3`)** | **31.8s cold load (all 42 layers + 7.03 GiB KV + Vision)** | **Zero IOVA overflow (`36.95 MiB` total HTP scratch)** | **`xhigh` `/v1/messages` verified (`HTTP 200`, 109 tok)** | **7.43 / 10.34 GiB** |

Per-session HTP v75 measurements confirmed INV-1 with zero `fastrpc_mmap` errors:
- Weights: `HTP0=2746.86`, `HTP1=2282.76`, `HTP2=2511.48`, `HTP3=2654.81 MiB` (`0 MiB` MoE CPU fallback; `CPU_Mapped` held only `272.81 MiB` `token_embd` + `10986.57 MiB` lazy PLE).
- Compute scratch (`batch=128 / ubatch=64`): `HTP0=14.08`, `HTP1=77.91`, `HTP2=77.59`, `HTP3=129.91 MiB` (`max total ~2.88 GiB < 3.12 GiB vmem`).
- Multimodal Vision (`mmproj-F16.gguf` on Adreno 750 OpenCL GPU + LLM on 4× HTP + PLE on CPU): `33.96s` including cold load (`2.95s` generation, 100% 4-quadrant accuracy).

