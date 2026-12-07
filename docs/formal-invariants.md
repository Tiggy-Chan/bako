# Repo-Wide Formal Invariants, Z3 SMT Proofs & Fixed Counterexamples

This document extends [`docs/qwen4-formal-invariants.md`](qwen4-formal-invariants.md) (`INV-1..INV-14`) across the **entire Bako repository**, cataloging implicit invariants across native C++ runtime planning, HTTP/SSE/MCP/Peer protocols, security sandboxes, audio/DSP, RAG retrieval, document extraction, ABC→MIDI conversion, companion overlays, and dual-flavor compliance — backed by machine-checked **Z3 4.15.3 SMT-LIB2** proofs ([`tools/verify/verify_invariants.py`](../tools/verify/verify_invariants.py)).

## Verification Runners

```bash
# 1. Z3 SMT-LIB2 machine-checked proofs & pre-fix counterexample witnesses (27/27 checks)
python3 tools/verify/verify_invariants.py

# 2. C++17 ASan + UBSan exhaustive & 50,000+ randomized invariant proofs
clang++ -std=c++17 -O2 -fsanitize=address,undefined -Iruntime/core/include \
  runtime/core/tests/LlamaRuntimePlanPropertyTest.cpp -o /tmp/bako_plan_test && /tmp/bako_plan_test

# 3. Dual-flavor JVM property & integration test suites
./gradlew :app:testCommunityDebugUnitTest :app:testPlayStoreDebugUnitTest
```

---

## Newly Discovered Real Counterexamples Fixed & Formally Proved (`CE-1..CE-19`)

| Counterexample | Location | Pre-Fix Failure Mode (Z3 Witness / Concrete Input) | Post-Fix Proof |
| :--- | :--- | :--- | :--- |
| **CE-1** | `PeerPairingProtocol.kt` (`isAllowedPeerHost`) | `isAllowedPeerHost("evil.com#.local", "http") == true` & `isAllowedPeerHost("evil.com?x=1", "https") == true` (SSRF / plaintext delimiter bypass + octal `0177.0.0.1` ambiguity) | Strict RFC label + delimiter firewall; verified in `HistoricalBugPropertyTest` |
| **CE-2** | `PeerPairingProtocol.kt` (`approvePending`, `pollPairRequest`) | Z3 SAT witness (`now=0, expiresAt=-1`): `approvePending` approved expired requests; non-atomic `pollPairRequest` allowed concurrent double token delivery | Synchronized expiry guard + atomic single-delivery CAS; **Z3 INV-17 UNSAT** |
| **CE-3** | `LocalApiProtocol.kt` (`readChunkedBody`) | Z3 BV32 SAT witness (`outSize=0x01fdcb8f, chunkSize=0x7f47da3b`): signed 32-bit `out.size() + chunkSize` wrapped negative, bypassing 48 MiB limit -> OOM | 64-bit `chunkSizeLong <= maxBodyBytes - out.size()`; **Z3 INV-15 UNSAT** |
| **CE-4** | `LocalApiProtocol.kt` (`parseHttpRequest`) | `Content-Length: 9999999999` returned `null` from `toIntOrNull()`, silently defaulting to `0` instead of rejecting | Parsed as `Long` with strict `0..maxBodyBytes` check |
| **CE-5** | `PetModels.kt` (`extractZipPack`) | Directory entries skipped before `entryCount++` allowed 100k-dir zip bomb; imported pack ID could shadow built-in community pet IDs (`gemini-chan`) | Counts ALL entries (`<= 64`) + files (`<= 32`) + bytes (`<= 25 MiB`) + reserved-ID remap; **Z3 INV-27 UNSAT** |
| **CE-6** | `DocumentTextExtractor.kt` (`extractDocx`) | Unbounded `zis.readBytes()` on `word/document.xml` allowed zip decompression bomb OOM | Bounded `readBounded(zis, 16 MiB)` |
| **CE-7** | `GgufHeaderParser.kt` (`parse`, `skipValue`) | 3× duplicate `general.architecture` decremented `remainingCore` to 0 early (skipping `general.name`/`file_type`); unbounded nested `TYPE_ARRAY` caused `StackOverflowError` / `4M×4M` CPU DoS | Distinct boolean flags (`sawArch`/`sawName`/`sawFileType`) + recursion depth cap `<= 8` + skip-ops budget `<= 4M` |
| **CE-8** | `KnowledgeBaseSearch.kt` (`cosineSimilarity`) | Non-finite (`NaN`/`±Inf`) or overflowing vectors produced `Float.NaN`, violating `sim ∈ [-1, 1]` | Explicit finiteness guard + `[-1f, 1f]` clamp |
| **CE-9** | `AbcToMidiConverter.kt` (`parseDurationMultiplier`, `writeVarLen`) | 12+ digit duration overflowed 32-bit `Int`; `writeVarLen` threw `ArrayIndexOutOfBoundsException` when `value >= 1L shl 35` | 64-bit saturating parser + MIDI 28-bit VLQ `[0, 0x0FFFFFFF]` clamp |
| **CE-10** | `FloatingPetGeometry.kt` (`snapToEdge`, `computeRadialMenuLayout`) | Z3 SAT witness (`H=120, petSize=112, curY=8 -> clampedY=9, bottom=121 > 120`): floating pet overflowed screen bottom on compact/split-screen heights | `hardMaxY = max(0, H - petSize)` upper clamp; **Z3 INV-19 UNSAT** |
| **CE-11** | `CompanionRoomStore.kt` (`addAffinity`, `onAccelerometerSample`) | Z3 BV32 SAT witness (`cur=0x270d, delta=0x7fffd8f3 -> next=0x80000000 < 0`): Int overflow turned affinity negative; `lastShakeAtMs = 0L` dropped first shake when `nowMs < cooldown` | 64-bit saturating addition (**Z3 INV-20 UNSAT**) + `lastShakeAtMs = Long.MIN_VALUE / 4` |
| **CE-12** | `NfcHcePairingService.kt` (`processCommand`, `buildNdefFileBytes`) | `READ BINARY` with `offset == fileSize` returned empty `90 00` instead of `6B 00`; NDEF payload could exceed CC's declared `1024`-byte max | Rejects `offset >= fileSize` + enforces `<= 1024` bytes; **Z3 INV-21 UNSAT** |
| **CE-13** | `AgentWorkspaceManager.kt` & `desktop/src/WorkspaceOps.cpp` (`buildCompactDiff`) | Z3 SAT witness (`prefix=1, removed=60, maxLines=60 -> changedEmitted=59, remaining=0`): context line consumed 1 slot of `emitted`, hiding truncation notice | Tracks `changedEmitted` independently; **Z3 INV-22 UNSAT** |
| **CE-14** | `runtime/core/include/bako/LlamaRuntimePlan.h` (`PlanHexagonOffload`, `ValidUtf8Sequence`) | Z3 SAT witness (`sessions=1, maxW=2620, hexBytes=2621, blockCount=1 -> fitted=0 clamped to 1`): violated INV-1 IOVA bound & fell through to `-1` when `blockCount==0`; `ValidUtf8Sequence` underflowed `text.size() - offset` when `offset >= text.size()` | Returns `valid=false, nGpuLayers=0` when 0 layers fit or `blockCount<=0` (**Z3 INV-1 UNSAT**); bounds-checks `offset < text.size()` |
| **CE-15** | `McpProtocol.kt` (`McpServerHandler`) | `sessions` map grew without bound across `initialize` calls | Bounded LRU/TTL cap (`MAX_SESSIONS = 128`, 24h TTL) |
| **CE-16** | `ResumableHttpDownloader.kt` (`readLimited`, `openWithRedirects`) | `Int` length accumulator overflow risk + non-HTTP(S) redirect caused `ClassCastException` | `Long` accumulator + explicit `http`/`https` redirect scheme guard |
| **CE-17** | `KnowledgeBaseSearch.kt` & `DocumentSummaryPipeline.kt` (`findSplitBoundary`) | **Discovered directly by Z3** (`textLen=161, limit=160, para=159 -> endPos=161 > hardEnd=160`): `lastIndexOf("\n\n", hardEnd)` could match at `hardEnd-1` or `hardEnd`, emitting a chunk exceeding `maxChunkChars` | Searches `lastIndexOf("\n\n", hardEnd - 2)` and `lastIndexOf('\n'/' ', hardEnd - 1)`; **Z3 INV-18 UNSAT** |
| **CE-18** | `runtime/core/include/bako/LlamaRuntimePlan.h` & `LlamaChatSession.cpp` (`ShouldOffloadKqvToHexagon`) | **Discovered on real Snapdragon 8 Gen 3 hardware**: `Qwen3-0.6B` (28 dense layers, FP16 KV @ 40960 ctx = `4480 MiB`) on 1× `HTP0` overflowed HTP v75 3192 MiB FastRPC IOVA (`fastrpc_mmap failed`), then crashed `SIGABRT` during `~llama_context()` | `EstimateKvCacheBytes` + per-session IOVA budget (`wPerSess + comp + max(kvPerSess, 200 MiB) <= 3000 MiB`) keeps oversized KV on host RAM; **Z3 INV-1b UNSAT** + verified on real device |
| **CE-19** | `runtime/core/include/bako/LlamaRuntimePlan.h` (`EstimateKvCacheBytes`) | **Discovered by post-refactor differential fuzzing**: `kMaxSafe = UINT64_MAX / 34` wrapped `(kMaxSafe * 34 + 31) / 32` modulo `2^64` to `0ULL`, bypassing `ShouldOffloadKqvToHexagon` (`if (kvCacheBytes == 0ULL) return true`) | `kMaxSafe = (UINT64_MAX - 31ULL) / 34ULL` guarantees non-wrapping positive saturation; **Z3 BV64 INV-1c UNSAT** |

---

## Complete Repo-Wide Invariant Index (`INV-1..INV-27`)

- **INV-1..INV-14**: Qwen4-35B-A3B, Hexagon HTP IOVA (`PlanHexagonOffload`), MoE anti-ping-pong, `ggml-hexagon` type bijection, MTP `n_rs_seq` rollback, algebraic top-2 softmax gate, KV mirror consistency, OpenCL `mtmd` init order, Split-GGUF parser, `mmproj` precision order, N-gram soundness, Qwen4 `<think>` balance, WAV resampler totality, 1M context IOVA/QSA, thinking-budget non-starvation (see [`qwen4-formal-invariants.md`](qwen4-formal-invariants.md) + Z3 `INV-1`, `INV-4`, `INV-14`).
- **INV-15**: HTTP chunked & fixed body length overflow-freedom (`Z3 QF_BV UNSAT`).
- **INV-16**: Peer & master authentication / revocation dominance lattice (`Z3 QF_UF UNSAT`).
- **INV-17**: Peer one-time pairing & owner-approval single-delivery expiry state machine (`Z3 QF_LIA UNSAT`).
- **INV-18**: Document chunker max-length bound (`<= limit`) & strict forward progress (`start < nextStart <= end`) (`Z3 QF_LIA UNSAT`).
- **INV-19**: System overlay floating pet screen-height containment (`0 <= y` and `y + size <= H`) (`Z3 QF_LIA UNSAT`).
- **INV-20**: Companion Room affinity 64-bit saturating monotonicity (`Z3 QF_BV UNSAT`).
- **INV-21**: NFC Type 4 Tag ISO 7816-4 `READ BINARY` slice bounds & 1024-byte CC contract (`Z3 QF_LIA UNSAT`).
- **INV-22**: Compact unified diff truncation accounting exactness (`Z3 QF_LIA UNSAT`).
- **INV-23**: `VoiceTurnCoordinator` finite silence termination under any `dt >= 1` (`Z3 QF_NIA UNSAT`).
- **INV-24**: Floating pet opt-in & foreground auto-hide visibility dominance (`Z3 QF_LIA UNSAT`).
- **INV-25**: Dual-flavor `playStore` compliance lattice (zero non-commercial community assets, zero Hexagon skels, zero donate assets, zero self-updater) (`Z3 QF_UF UNSAT`).
- **INV-26**: Disk-streaming VRAM budget monotonicity & `<= 25%` physical RAM safety ceiling (`Z3 QF_LRA UNSAT`).
- **INV-27**: PetPack `.zip` total entry (dirs + files) & uncompressed byte bomb bounds (`Z3 QF_LIA UNSAT`).
