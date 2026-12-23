#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

namespace omni::plan {
constexpr uint64_t kMiB = 1024ULL * 1024ULL;
constexpr uint64_t kGiB = 1024ULL * kMiB;
constexpr int32_t kMaxSupportedContextTokens = 1048576; // 1M native context (Qwen4-35B-A3B)
constexpr size_t kMaxHexagonSessions = 4;
// Snapdragon 8 Gen 3 (HTP v75) virtual session window is ~3192 MiB (3347095552 B);
// keep 192 MiB safety headroom below hardware vmem so fastrpc_mmap never overflows.
constexpr uint64_t kHexagonSessionVmemSafeBytes = 3000ULL * kMiB;
constexpr uint64_t kHexagonOverheadBytes = 200ULL * kMiB;       // KV + RS + MTP + fragmentation
constexpr uint64_t kHexagonComputeUbatch128Bytes = 1080ULL * kMiB;
// Empirically calibrated on Snapdragon 8 Gen 3 (HTP v75, offload_kqv=false, ubatch=64):
// Qwen4/Pack-of-Pups=19.63 MiB, official Qwen4 HTP3=65.19 MiB, Muse Glimmer HTP3=50.95 MiB.
constexpr uint64_t kHexagonComputeUbatch64Bytes = 80ULL * kMiB;
// Exact ggml block-size KV cache footprint estimator (FP16=2 B, Q8_0=34/32 B, Q4_0=18/32 B per element).
// CE-19: kMaxSafe leaves room for `+ 31ULL` so `(elems * 34ULL + 31ULL)` NEVER wraps to 0ULL.
constexpr uint64_t EstimateKvCacheBytes(int32_t kvLayers, int32_t nHeadKv, int32_t headDimK, int32_t headDimV, int32_t ctxLen, int kvQuantMode) {
    if (kvLayers <= 0 || nHeadKv <= 0 || ctxLen <= 0 || headDimK < 0 || headDimV < 0) return 0ULL;
    const uint64_t dimSum = static_cast<uint64_t>(headDimK) + static_cast<uint64_t>(headDimV);
    if (dimSum == 0ULL) return 0ULL;
    constexpr uint64_t kMaxSafe = (std::numeric_limits<uint64_t>::max() - 31ULL) / 34ULL;
    auto mulSat = [&](uint64_t a, uint64_t b) -> uint64_t { return (b != 0ULL && a > kMaxSafe / b) ? kMaxSafe : a * b; };
    uint64_t elems = mulSat(static_cast<uint64_t>(kvLayers), static_cast<uint64_t>(nHeadKv));
    elems = mulSat(elems, dimSum); elems = mulSat(elems, static_cast<uint64_t>(ctxLen));
    if (kvQuantMode == 2) return (elems * 18ULL + 31ULL) / 32ULL;
    if (kvQuantMode == 1) return (elems * 34ULL + 31ULL) / 32ULL;
    return elems * 2ULL;
}
// Formal Hexagon KV offload policy (INV-1b / CE-18 / CE-20):
// Keeps KV on HTP NPU only when ctxLen <= 65536, kvQuantMode != Q4_0 (mode 2 triggers HTP0
// SET_ROWS aborts on quantized KV views; htp_kparams_solve_set_rows only supports F32/F16/Q8_0),
// and per-session weights + compute + max(KV, overhead) stay within 3000 MiB.
// Pre-v75 Hexagon SoCs (v66-v73: SM8250/8350/8450/8475/8550/8635/7675/7635) skip the
// Snapdragon 8 Gen 3 (v75) fast-path so compute + KV headroom stays bounded and avoids fastrpc_mmap failures.
constexpr bool ShouldOffloadKqvToHexagon(int32_t ctxLen, bool usingHexagon, uint64_t kvCacheBytes = 0ULL,
        size_t sessions = 1, uint64_t weightsBytes = 0ULL, uint64_t computeBytes = 0ULL,
        int kvQuantMode = 0, bool isPreV75Hexagon = false) {
    if (!usingHexagon) return true;
    if (kvQuantMode == 2) return false;
    if (ctxLen > 65536) return false;
    if (kvCacheBytes == 0ULL) return true;
    const uint64_t s = static_cast<uint64_t>(sessions > 0 ? sessions : 1);
    const uint64_t wPerSess = (weightsBytes / s) + ((weightsBytes % s) != 0ULL ? 1ULL : 0ULL);
    const uint64_t kvPerSess = (kvCacheBytes / s) + ((kvCacheBytes % s) != 0ULL ? 1ULL : 0ULL);
    // Empirically verified on Snapdragon 8 Gen 3 (HTP v75, 3192 MiB hardware window with dynamic mapping):
    // Compact single-session models (<= 2250 MiB HTP weights, e.g. Nanbeige4.3-3B-HEX-IQ4_NL at 2157 MiB)
    // run 4K F16 KV (704 MiB -> 935 tok/s prefill!) and 8K Q8_0 KV (748 MiB) 100% on HTP0 without OOM.
    if (!isPreV75Hexagon && s == 1 && ctxLen <= 8192 && wPerSess <= 2250ULL * kMiB && kvPerSess <= 760ULL * kMiB) return true;
    const uint64_t kvOrOverhead = kvPerSess > kHexagonOverheadBytes ? kvPerSess : kHexagonOverheadBytes;
    if (wPerSess > kHexagonSessionVmemSafeBytes || computeBytes > kHexagonSessionVmemSafeBytes || kvOrOverhead > kHexagonSessionVmemSafeBytes) return false;
    const uint64_t used = wPerSess + computeBytes;
    if (used > kHexagonSessionVmemSafeBytes) return false;
    return kvOrOverhead <= kHexagonSessionVmemSafeBytes - used;
}
// Formal ultra-long context Hexagon compute scratchpad bound:
// With patches/llama-offload-kqv-flash-attn.patch keeping KV/QSA/flash-attn on CPU when offload_kqv=false,
// HTP compute scratchpads drop to ~7-16 MiB even at 1M; capping ubatch <= 64 keeps CPU sparse mask
// scratchpad bounded (<= 128 MiB @ 1M) while preserving full 55 tok/s Hexagon prefill speed.
constexpr int32_t ResolveUltraLongContextUbatch(int32_t ctxLen, int32_t baseUbatch, bool usingHexagon) {
    if (!usingHexagon) return baseUbatch;
    if (ctxLen >= 262144) return std::min<int32_t>(baseUbatch, 64);
    return baseUbatch;
}
// At >=512K context, disabling the secondary MTP context saves ~720 MiB MTP KV + ~1.18 GiB HTP3 compute
// buffer + 50 MiB recurrent rollback slots so full 1M (1,048,576) native context fits inside 24 GB RAM.
constexpr bool ShouldEnableMtpForContext(int32_t ctxLen, int32_t nMtpLayers) { return nMtpLayers > 0 && ctxLen < 524288; }
// Mandatory KV quantization safety floor for ultra-long contexts:
// At 512K..1M, Q8_0 (14.4 GiB) or FP16 (28.8 GiB) KV cannot fit alongside 10 GiB weights on 24 GB RAM;
// enforce Q4_0 (7.03 GiB @ 1M) automatically.
constexpr int ResolvePreferredKvQuantMode(bool isQwen4, int32_t ctxLen, int requestedKvMode) {
    if (ctxLen >= 524288) return 2;
    if (isQwen4 && requestedKvMode == 0) return (ctxLen >= 262144) ? 2 : 1;
    return requestedKvMode;
}
struct SplitGgufInfo {
    bool isSplit = false;
    std::string prefix;
    std::string ext;
    int shardIndex = 0;
    int totalShards = 0;
};
inline bool StartsWithCaseInsensitive(const char* text, const char* prefix) {
    if (text == nullptr || prefix == nullptr) return false;
    while (*prefix != '\0') {
        if (*text == '\0') return false;
        const char a = (*text >= 'A' && *text <= 'Z') ? static_cast<char>(*text - 'A' + 'a') : *text;
        const char b = (*prefix >= 'A' && *prefix <= 'Z') ? static_cast<char>(*prefix - 'A' + 'a') : *prefix;
        if (a != b) return false;
        ++text;
        ++prefix;
    }
    return true;
}
inline bool ContainsCaseInsensitive(const char* text, const char* needle) {
    if (text == nullptr || needle == nullptr || needle[0] == '\0') return false;
    for (const char* p = text; *p != '\0'; ++p) { if (StartsWithCaseInsensitive(p, needle)) return true; }
    return false;
}
// Parses "...-00001-of-00002.gguf". Enforces 2 <= total <= 64 and 1 <= shardIndex <= total.
inline SplitGgufInfo ParseSplitGgufPath(const std::string& path) {
    SplitGgufInfo out;
    constexpr size_t kSuffixLen = 20; // "-00001-of-00002.gguf"
    if (path.size() <= kSuffixLen) return out;
    const size_t pos = path.size() - kSuffixLen;
    if (path[pos] != '-' || path.compare(pos + 6, 4, "-of-") != 0 || path[pos + 15] != '.') return out;
    auto parse5 = [&](size_t off) -> int {
        int val = 0;
        for (size_t i = 0; i < 5; ++i) {
            const char c = path[off + i];
            if (c < '0' || c > '9') return -1;
            val = val * 10 + (c - '0');
        }
        return val;
    };
    if (!StartsWithCaseInsensitive(path.c_str() + pos + 16, "gguf")) return out;
    const int idx = parse5(pos + 1);
    const int total = parse5(pos + 10);
    if (total < 2 || total > 64 || idx < 1 || idx > total) return out;
    out.isSplit = true; out.prefix = path.substr(0, pos); out.ext = path.substr(pos + 15); out.shardIndex = idx; out.totalShards = total; return out;
}
// Exact bijection with ggml-hexagon.cpp static_asserts (ggml_type enum integer values).
constexpr bool IsHexagonNativeTypeCode(int ggmlTypeCode) {
    switch (ggmlTypeCode) {
        case 0:  // F32
        case 1:  // F16
        case 2:  // Q4_0
        case 3:  // Q4_1
        case 6:  // Q5_0
        case 7:  // Q5_1
        case 8:  // Q8_0
        case 10: // Q2_K
        case 11: // Q3_K
        case 12: // Q4_K
        case 13: // Q5_K
        case 14: // Q6_K
        case 16: // IQ2_XXS
        case 20: // IQ4_NL
        case 30: // BF16
        case 39: // MXFP4
        case 40: // NVFP4
        case 41: // Q1_0
        case 42: // Q2_0
        case 44: // PUP_T2 (Pack-of-Pups lossless ternary + 2-bit step)
            return true;
        default:
            return false;
    }
}
struct HexagonPlanInput {
    size_t availSessions = 0;
    uint64_t activeTrunkBytes = 0;
    uint64_t hexagonSupportedBytes = 0;
    int32_t blockCount = 0;
    int32_t expertCount = 0;
    bool hasOpenCl = false;
    bool allowOpenClOverflow = false;
    // Non-repeating tail output tensors (e.g. output.weight, output_norm.weight, output_hc_*),
    // which llama-model.cpp places on the LAST HTP session whenever nGpuLayers >= 1.
    uint64_t outputWeightBytes = 0;
};
struct HexagonOffloadPlan {
    bool valid = false;
    size_t neededSessions = 0;
    int32_t nGpuLayers = -1; // -1 = all layers, >0 = contiguous tail block
    int32_t nBatch = 512;
    int32_t nUbatch = 512;
    int32_t mtpBatch = 64;
    int32_t mtpUbatch = 32;
    bool noHost = true;
    bool spillDenseToOpenCl = false;
    bool offloadOutputToCpu = false;
    float htpSplitWeight = 2.4f;
    float openClSplitWeight = 0.0f;
};
// Conservative upper bound on the heaviest HTP session when offloading all `blockCount` layers + output.
constexpr uint64_t CeilDivU64(uint64_t num, uint64_t den) {
    return (den == 0ULL) ? 0ULL : (num / den + ((num % den) != 0ULL ? 1ULL : 0ULL));
}
// Generates llama-model.cpp tensor_split weights that balance all `blockCount` repeating layers
// evenly across `sessions` HTP devices while keeping the CPU-overridden output slot on the tail session.
inline void FillEvenOutputCpuSplits(int32_t blockCount, size_t sessions, float* outSplits) {
    if (!outSplits || sessions == 0 || blockCount <= 0) return;
    const int32_t base = blockCount / static_cast<int32_t>(sessions);
    const int32_t rem  = blockCount % static_cast<int32_t>(sessions);
    for (size_t i = 0; i < sessions; ++i) {
        const int32_t rep = base + (static_cast<int32_t>(i) < rem ? 1 : 0);
        if (i + 1 == sessions) {
            outSplits[i] = static_cast<float>(rep) + 1.0f;
        } else {
            outSplits[i] = rep > 0 ? (static_cast<float>(rep) - 0.001f) : 0.0f;
        }
    }
}
constexpr uint64_t EstimateWorstFullOffloadSessionBytes(uint64_t hexBytes, uint64_t outputWeightBytes, int32_t blockCount, size_t sessions) {
    const uint64_t s = static_cast<uint64_t>(sessions > 0 ? sessions : 1);
    const uint64_t outBytes = outputWeightBytes < hexBytes ? outputWeightBytes : hexBytes;
    const uint64_t repBytes = hexBytes - outBytes;
    if (s == 1ULL || outBytes == 0ULL) return CeilDivU64(hexBytes, s);
    if (blockCount <= 0) return CeilDivU64(repBytes, s) + outBytes;
    const uint64_t totalSlots = static_cast<uint64_t>(blockCount) + 1ULL;
    const uint64_t maxSlots = CeilDivU64(totalSlots, s);
    const uint64_t maxNonLastRepSlots = maxSlots;
    const uint64_t lastRepSlots = maxSlots > 0ULL ? (maxSlots - 1ULL) : 0ULL;
    const uint64_t bc = static_cast<uint64_t>(blockCount);
    const uint64_t nonLastBytes = (repBytes / bc) * maxNonLastRepSlots + CeilDivU64((repBytes % bc) * maxNonLastRepSlots, bc);
    const uint64_t lastRepBytes = (repBytes / bc) * lastRepSlots + CeilDivU64((repBytes % bc) * lastRepSlots, bc);
    const uint64_t lastBytes = lastRepBytes + outBytes;
    return nonLastBytes > lastBytes ? nonLastBytes : lastBytes;
}
// Formally enforces per-session IOVA invariant:
//   weightsPerSession + computeScratch(nUbatch) + kHexagonOverheadBytes <= kHexagonSessionVmemSafeBytes
inline HexagonOffloadPlan PlanHexagonOffload(const HexagonPlanInput& in) {
    HexagonOffloadPlan plan;
    const size_t avail = std::min(in.availSessions, kMaxHexagonSessions);
    if (avail == 0) { plan.nGpuLayers = 0; return plan; }
    const uint64_t hexBytes = (in.hexagonSupportedBytes > 0) ? in.hexagonSupportedBytes : in.activeTrunkBytes;
    const uint64_t outBytes = std::min(in.outputWeightBytes, hexBytes);
    const uint64_t repBytes = hexBytes - outBytes;
    const bool isLargeModel = in.activeTrunkBytes > 3ULL * kGiB;
    const uint64_t maxW128PerSess = kHexagonSessionVmemSafeBytes - kHexagonComputeUbatch128Bytes - kHexagonOverheadBytes; // 1720 MiB
    // Choose minimum sessions that keep ubatch=128 if possible (including tail output.weight load),
    // else scale to avail sessions & ubatch=64.
    size_t sessions = 1;
    if (isLargeModel) {
        size_t fit128 = 0;
        for (size_t s = 1; s <= avail; ++s) {
            if (EstimateWorstFullOffloadSessionBytes(hexBytes, outBytes, in.blockCount, s) <= maxW128PerSess) {
                fit128 = s;
                break;
            }
        }
        if (fit128 > 0) {
            sessions = fit128; plan.nBatch = 256; plan.nUbatch = 128;
        } else { sessions = avail; plan.nBatch = 128; plan.nUbatch = 64; }
        plan.mtpBatch = 64; plan.mtpUbatch = 32;
    } else {
        // Keep compact <=3 GiB models (e.g. Nanbeige4.3-3B looped transformer ~2.19 GiB HTP weights)
        // on 1 single HTP0 session whenever <= 2300 MiB (leaving 700 MiB for compute + overhead inside
        // the 3000 MiB safe window). Splitting looped models across 2 HTP sessions inflates compute
        // scratchpad to >2.1 GiB and triggers fastrpc_mmap IOVA OOM on Snapdragon 8 Gen 3 (HTP v75).
        const uint64_t safeSmall = 2300ULL * kMiB;
        sessions = static_cast<size_t>((hexBytes + safeSmall - 1) / safeSmall); sessions = std::clamp<size_t>(sessions, 1, avail); plan.nBatch = 512; plan.nUbatch = 512;
        plan.mtpBatch = 64; plan.mtpUbatch = 32;
    }
    const uint64_t computeBytes = !isLargeModel
        ? 400ULL * kMiB
        : (plan.nUbatch >= 128 ? kHexagonComputeUbatch128Bytes : kHexagonComputeUbatch64Bytes);
    const uint64_t maxWeightPerSess = kHexagonSessionVmemSafeBytes - computeBytes - kHexagonOverheadBytes;
    const uint64_t totalSafeWeightBytes = static_cast<uint64_t>(sessions) * maxWeightPerSess;
    const uint64_t worstFullBytes = EstimateWorstFullOffloadSessionBytes(hexBytes, outBytes, in.blockCount, sessions);
    plan.valid = true; plan.neededSessions = sessions; plan.noHost = true;
    const bool exceedsSafe = (outBytes > 0ULL)
        ? (worstFullBytes > maxWeightPerSess)
        : (hexBytes > totalSafeWeightBytes);
    if (exceedsSafe) {
        if (in.allowOpenClOverflow && in.hasOpenCl && in.expertCount == 0) {
            plan.spillDenseToOpenCl = true; plan.nGpuLayers = -1; plan.htpSplitWeight = static_cast<float>(maxWeightPerSess) / static_cast<float>(kGiB);
            const uint64_t overflowBytes = (hexBytes > totalSafeWeightBytes) ? (hexBytes - totalSafeWeightBytes) : kGiB;
            plan.openClSplitWeight = std::max(1.0f, static_cast<float>(overflowBytes) / static_cast<float>(kGiB)); return plan;
        }
        // Prefer keeping output.weight on CPU so all repeating transformer layers remain on HTP
        // rather than spilling blk.0 back to CPU (e.g. Pack-of-Pups on 4xHTP v75).
        if (in.blockCount > 0 && outBytes > 0ULL && outBytes <= maxWeightPerSess &&
            repBytes >= static_cast<uint64_t>(in.blockCount) * kMiB &&
            EstimateWorstFullOffloadSessionBytes(repBytes, 0ULL, in.blockCount, sessions) <= maxWeightPerSess) {
            plan.nGpuLayers = -1; plan.offloadOutputToCpu = true; return plan;
        }
        if (in.blockCount > 0) {
            if (outBytes > maxWeightPerSess) {
                // output.weight alone exceeds one session's safe IOVA window; refuse unsafe HTP offload (INV-1).
                plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
            }
            int32_t fitted = 0;
            if (outBytes > 0ULL) {
                if (repBytes == 0ULL) {
                    // Unreachable when outBytes <= maxWeightPerSess, kept as defensive guard.
                    plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
                }
                // llama-model.cpp assigns n_gpu_layers = k to the last (k - 1) repeating layers + output.weight on the tail session.
                // Reserve outputWeightBytes on the tail session before computing how many repeating layers fit safely.
                if (totalSafeWeightBytes <= outBytes) {
                    plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
                }
                const uint64_t maxRepTotal = totalSafeWeightBytes - outBytes;
                const double repRatio = std::clamp(static_cast<double>(maxRepTotal) / static_cast<double>(repBytes), 0.0, 1.0);
                int32_t fittedRep = static_cast<int32_t>(std::floor(static_cast<double>(in.blockCount) * repRatio));
                fittedRep = std::min<int32_t>(fittedRep, in.blockCount);
                while (fittedRep >= 1) {
                    const uint64_t repOffloaded = static_cast<uint64_t>(std::ceil(static_cast<double>(repBytes) * static_cast<double>(fittedRep) / static_cast<double>(in.blockCount)));
                    const uint64_t worst = EstimateWorstFullOffloadSessionBytes(repOffloaded + outBytes, outBytes, fittedRep, sessions);
                    if (worst <= maxWeightPerSess) break;
                    --fittedRep;
                }
                if (fittedRep < 1) {
                    plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
                }
                fitted = std::min<int32_t>(fittedRep + 1, in.blockCount);
            } else {
                // 128-bit safe division via double ratio clamped strictly to [0, 1].
                const double ratio = std::clamp(static_cast<double>(totalSafeWeightBytes) / static_cast<double>(hexBytes), 0.0, 1.0);
                fitted = static_cast<int32_t>(std::floor(static_cast<double>(in.blockCount) * ratio));
            }
            if (fitted < 1) {
                // Even 1 layer exceeds HTP safe IOVA ceiling; refuse unsafe HTP offload (INV-1).
                plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
            }
            plan.nGpuLayers = std::min<int32_t>(fitted, in.blockCount); return plan;
        }
        // Unknown blockCount with weights exceeding safe HTP IOVA cannot safely offload all layers.
        plan.valid = false; plan.neededSessions = 0; plan.nGpuLayers = 0; return plan;
    }
    plan.nGpuLayers = -1; return plan;
}
inline int ComputeMtpMaxStepDrafts(int maxDrafts, int maxNewTokens, int generated,
                                   int ctxTokens, int currentPos, uint32_t nRsSeq) {
    if (maxDrafts <= 0 || nRsSeq < 2 || maxNewTokens <= generated || ctxTokens <= currentPos + 2) { return 0; }
    const int rsCap = static_cast<int>(std::min<uint32_t>(nRsSeq - 1u, static_cast<uint32_t>(maxDrafts)));
    const int tokCap = maxNewTokens - generated;
    const int ctxCap = ctxTokens - currentPos - 2;
    return std::max(0, std::min({maxDrafts, rsCap, tokCap, ctxCap}));
}
struct MtpDraftDecision {
    bool accepted = false;
    int32_t tokenId = -1;
    float prob = 0.0f;
};
inline uint32_t FloatBits(float f) {
    uint32_t u = 0;
    std::memcpy(&u, &f, sizeof(u));
    return u;
}
// Single-pass NaN/Inf-safe top-2 algebraic gate + early-exit softmax check.
// Bitwise IEEE-754 exponent mask detects NaN/±Inf with zero overflow risk and full SIMD auto-vectorization.
inline MtpDraftDecision SelectMtpDraftCandidate(const float* logits, int32_t nVocab, float minProb) {
    MtpDraftDecision out;
    if (logits == nullptr || nVocab <= 0 || !(minProb > 0.0f && minProb < 1.0f)) return out;
    // 4-way unrolled top-1 + bitwise IEEE-754 non-finite detection (auto-vectorizes to NEON/SSE).
    float max0 = -std::numeric_limits<float>::infinity();
    float max1 = max0, max2 = max0, max3 = max0;
    uint32_t badMask = 0u;
    int32_t v = 0;
    for (; v + 3 < nVocab; v += 4) {
        const float a = logits[v], b = logits[v + 1], c = logits[v + 2], d = logits[v + 3];
        badMask |= static_cast<uint32_t>((FloatBits(a) & 0x7F800000u) == 0x7F800000u);
        badMask |= static_cast<uint32_t>((FloatBits(b) & 0x7F800000u) == 0x7F800000u);
        badMask |= static_cast<uint32_t>((FloatBits(c) & 0x7F800000u) == 0x7F800000u);
        badMask |= static_cast<uint32_t>((FloatBits(d) & 0x7F800000u) == 0x7F800000u);
        if (a > max0) max0 = a;
        if (b > max1) max1 = b;
        if (c > max2) max2 = c;
        if (d > max3) max3 = d;
    }
    float top1 = std::max(std::max(max0, max1), std::max(max2, max3));
    for (; v < nVocab; ++v) {
        const float x = logits[v];
        badMask |= static_cast<uint32_t>((FloatBits(x) & 0x7F800000u) == 0x7F800000u);
        if (x > top1) top1 = x;
    }
    if (badMask != 0u) return out;
    if (nVocab == 1) { out.accepted = true; out.tokenId = 0; out.prob = 1.0f; return out; }
    int32_t bestId = -1;
    const double top1D = static_cast<double>(top1);
    const double minMarginD = std::log(static_cast<double>(minProb) / (1.0 - static_cast<double>(minProb)));
    const double maxSumExp = 1.0 / static_cast<double>(minProb);
    double sumExp = 0.0;
    // Fused pass 2 in double precision: immune to FP32 `top1 - 16.0f == top1` cancellation at large |top1|.
    for (int32_t i = 0; i < nVocab; ++i) {
        const float x = logits[i];
        if (x == top1 && bestId < 0) {
            bestId = i; sumExp += 1.0;
        } else {
            const double diff = static_cast<double>(x) - top1D;
            if (diff > -16.0) {
                if (diff > -minMarginD) return out; // Guaranteed softmax(top1) < minProb
                sumExp += std::exp(diff);
                if (sumExp > maxSumExp) return out;
            }
        }
    }
    if (bestId < 0) return out;
    const float prob = (sumExp > 0.0) ? static_cast<float>(1.0 / sumExp) : 0.0f;
    if (prob >= minProb) { out.accepted = true; out.tokenId = bestId; out.prob = prob; }
    return out;
}
// Zero-copy O(1) direct-mapped rolling N-gram index for Prompt-Lookup drafting.
// Eliminates both O(N) vector copy of kvTokens (up to 4 MB/token @ 1M ctx) and O(2048) backward scan!
class PromptNgramIndex {
public:
    static constexpr size_t kTableSize = 4096;
    static constexpr size_t kMask = kTableSize - 1;
    PromptNgramIndex() { Reset(); }
    void Reset() {
        std::fill(std::begin(lastPos_), std::end(lastPos_), -1);
        indexedUpTo_ = 0;
    }
    // Incrementally indexes all n-grams starting in [indexedUpTo_, limit).
    void Sync(const std::vector<int32_t>& history, size_t limit, int n = 3) {
        if (n < 1) return;
        if (indexedUpTo_ > limit) Reset();
        for (size_t i = indexedUpTo_; i < limit; ++i) { lastPos_[HashNgram(history.data() + i, n) & kMask] = static_cast<int32_t>(i); }
        indexedUpTo_ = limit;
    }
    // Looks up matches for virtual sequence `history + [nextToken]` WITHOUT copying `history`!
    std::vector<int32_t> LookupWithNext(const std::vector<int32_t>& history, int32_t nextToken, int maxDrafts, int n = 3) {
        std::vector<int32_t> drafts;
        const size_t total = history.size() + 1;
        if (maxDrafts <= 0 || n < 1 || total < static_cast<size_t>(n + 2)) return drafts;
        const size_t suffixStart = total - static_cast<size_t>(n);
        // Any candidate starting at cand < suffixStart needs cand + n <= history.size() to read full n-gram from history.
        const size_t syncLimit = (history.size() >= static_cast<size_t>(n)) ? (history.size() - static_cast<size_t>(n) + 1) : 0;
        const size_t cappedLimit = std::min(syncLimit, suffixStart);
        Sync(history, cappedLimit, n);
        // Build full n-token suffix (zero heap alloc for n <= 8; dynamic fallback for n > 8).
        int32_t stackBuf[8];
        std::vector<int32_t> heapBuf;
        int32_t* suffix = stackBuf;
        if (n > 8) { heapBuf.resize(static_cast<size_t>(n)); suffix = heapBuf.data(); }
        for (int k = 0; k < n - 1; ++k) suffix[k] = history[suffixStart + static_cast<size_t>(k)];
        suffix[n - 1] = nextToken;
        const int32_t candSigned = lastPos_[HashNgram(suffix, n) & kMask];
        if (candSigned < 0) return drafts;
        const size_t cand = static_cast<size_t>(candSigned);
        if (cand >= suffixStart || cand + static_cast<size_t>(n) > history.size()) return drafts;
        if (total > 2048 && cand < total - 2048) return drafts;
        for (int k = 0; k < n; ++k) { if (history[cand + static_cast<size_t>(k)] != suffix[k]) return drafts; }
        const size_t contStart = cand + static_cast<size_t>(n);
        const size_t avail = std::min<size_t>(static_cast<size_t>(maxDrafts), total - contStart);
        drafts.reserve(avail);
        for (size_t j = 0; j < avail; ++j) {
            const size_t idx = contStart + j;
            drafts.push_back(idx < history.size() ? history[idx] : nextToken);
        }
        return drafts;
    }
    std::vector<int32_t> Lookup(const std::vector<int32_t>& history, int maxDrafts, int n = 3) {
        if (history.size() < static_cast<size_t>(n + 2)) return {};
        // Delegate to LookupWithNext using a view of prefix + back() without copying.
        std::vector<int32_t> drafts;
        if (maxDrafts <= 0 || n < 1) return drafts;
        const size_t total = history.size();
        const size_t suffixStart = total - static_cast<size_t>(n);
        Sync(history, suffixStart, n);
        const int32_t candSigned = lastPos_[HashNgram(history.data() + suffixStart, n) & kMask];
        if (candSigned < 0) return drafts;
        const size_t cand = static_cast<size_t>(candSigned);
        if (cand >= suffixStart) return drafts;
        if (total > 2048 && cand < total - 2048) return drafts;
        for (int k = 0; k < n; ++k) { if (history[cand + static_cast<size_t>(k)] != history[suffixStart + static_cast<size_t>(k)]) { return drafts; } }
        const size_t contStart = cand + static_cast<size_t>(n);
        const size_t avail = std::min<size_t>(static_cast<size_t>(maxDrafts), total - contStart);
        drafts.reserve(avail);
        for (size_t j = 0; j < avail; ++j) drafts.push_back(history[contStart + j]);
        return drafts;
    }
private:
    static inline uint32_t HashNgram(const int32_t* p, int n) {
        uint32_t h = 2166136261u;
        for (int k = 0; k < n; ++k) {
            h ^= static_cast<uint32_t>(p[k]);
            h *= 16777619u;
        }
        return h ^ (h >> 16);
    }
    int32_t lastPos_[kTableSize];
    size_t indexedUpTo_ = 0;
};
// Zero-RAM Prompt-Lookup N-gram drafting: searches backwards for the latest exact n-token suffix match.
inline std::vector<int32_t> LookupPromptNgramDraft(const std::vector<int32_t>& history, int maxDrafts, int n = 3) {
    std::vector<int32_t> drafts;
    if (maxDrafts <= 0 || n < 1 || history.size() < static_cast<size_t>(n + 2)) return drafts;
    const size_t total = history.size();
    const size_t suffixStart = total - static_cast<size_t>(n);
    const size_t searchFloor = (total > 2048) ? (total - 2048) : 0;
    for (size_t i = suffixStart; i > searchFloor; --i) {
        const size_t cand = i - 1;
        bool match = true;
        for (int k = 0; k < n; ++k) { if (history[cand + static_cast<size_t>(k)] != history[suffixStart + static_cast<size_t>(k)]) { match = false; break; } }
        if (match) {
            const size_t contStart = cand + static_cast<size_t>(n);
            const size_t avail = std::min<size_t>(static_cast<size_t>(maxDrafts), total - contStart);
            drafts.reserve(avail);
            for (size_t j = 0; j < avail; ++j) { drafts.push_back(history[contStart + j]); }
            return drafts;
        }
    }
    return drafts;
}
// Strips a single leading <think>...</think> block if an assistant history message already carries one.
inline std::string StripLeadingThinkBlock(const std::string& content) {
    constexpr const char* kOpen = "<think>";
    constexpr const char* kClose = "</think>";
    if (content.compare(0, 7, kOpen) != 0) return content;
    const size_t end = content.find(kClose, 7);
    if (end == std::string::npos) return content;
    size_t rest = end + 8;
    while (rest < content.size() && (content[rest] == '\n' || content[rest] == '\r')) ++rest;
    return content.substr(rest);
}
// 0 = off, 1 = low, 2 = medium, 3 = high, 4 = xhigh (clamped to [0..4]).
enum class ReasoningEffortLevel : int {
    Off = 0,
    Low = 1,
    Medium = 2,
    High = 3,
    XHigh = 4,
};
constexpr ReasoningEffortLevel ClampReasoningEffort(int raw) {
    return (raw <= 0) ? ReasoningEffortLevel::Off
         : (raw == 1) ? ReasoningEffortLevel::Low
         : (raw == 2) ? ReasoningEffortLevel::Medium
         : (raw == 3) ? ReasoningEffortLevel::High
                      : ReasoningEffortLevel::XHigh;
}
// Formal thinking-budget invariant:
// Never let an unbounded <think> chain consume 100% of maxNewTokens and starve the final answer.
// Always reserves answerReserve = clamp(maxNewTokens / 4, 512, 4096) tokens for the post-</think>
// response / tool call. Honors explicit caller budgets (e.g. Anthropic thinking.budget_tokens)
// while applying safe soft ceilings per effort tier when unspecified.
constexpr int ComputeEffectiveThinkingBudget(int maxNewTokens, int requestedThinkingBudget, ReasoningEffortLevel effort) {
    if (effort == ReasoningEffortLevel::Off || maxNewTokens <= 64) return 0;
    const int quarter = maxNewTokens / 4;
    const int answerReserve = std::min(maxNewTokens / 2, std::min(4096, std::max(512, quarter)));
    const int maxAllowed = std::max(64, maxNewTokens - answerReserve);
    if (requestedThinkingBudget > 0) { return std::min(requestedThinkingBudget, maxAllowed); }
    const int tierCap = (effort == ReasoningEffortLevel::Low) ? 1024
                      : (effort == ReasoningEffortLevel::Medium) ? 2048
                      : (effort == ReasoningEffortLevel::High) ? 3072
                      : 4096;
    return std::min(maxAllowed, tierCap);
}
constexpr const char* Qwen4EffortString(ReasoningEffortLevel effort) {
    switch (effort) {
        case ReasoningEffortLevel::Off:    return "off";
        case ReasoningEffortLevel::Low:    return "low";
        case ReasoningEffortLevel::Medium: return "high"; // Qwen4 native template supports off/low/high/xhigh
        case ReasoningEffortLevel::High:   return "high";
        case ReasoningEffortLevel::XHigh:  return "xhigh";
    }
    return "off";
}
// Matches Inkling-2 official GGUF tokenizer.chat_template effort_map:
// {"none": 0.0, "minimal": 0.1, "low": 0.2, "medium": 0.7, "high": 0.9, "xhigh": 0.99, "max": 0.99}
constexpr const char* InklingEffortString(ReasoningEffortLevel effort) {
    switch (effort) {
        case ReasoningEffortLevel::Off:    return "0.0";
        case ReasoningEffortLevel::Low:    return "0.2";
        case ReasoningEffortLevel::Medium: return "0.7";
        case ReasoningEffortLevel::High:   return "0.9";
        case ReasoningEffortLevel::XHigh:  return "0.99";
    }
    return "0.0";
}
// Matches Muse Glimmer 1.5 official GGUF tokenizer.chat_template reasoning_effort_map:
// {'low': 8, 'medium': 32, 'high': 256, 'xhigh': 512}
constexpr const char* MuseGlimmerEffortString(ReasoningEffortLevel effort) {
    switch (effort) {
        case ReasoningEffortLevel::Off:    return "8";
        case ReasoningEffortLevel::Low:    return "8";
        case ReasoningEffortLevel::Medium: return "32";
        case ReasoningEffortLevel::High:   return "256";
        case ReasoningEffortLevel::XHigh:  return "512";
    }
    return "512";
}
inline bool IsMuseGlimmerTemplate(const std::string& t) {
    return t.find("to=self<|message|>") != std::string::npos && t.find("<|eot|>") != std::string::npos;
}
inline std::string EscapeMuseGlimmerText(const std::string& value) {
    std::string out;
    out.reserve(value.size());
    for (size_t i = 0; i < value.size(); ) {
        if (value.compare(i, 2, "<|") == 0) { out += "< |"; i += 2; }
        else if (value.compare(i, 7, "<image>") == 0) { out += "< image>"; i += 7; }
        else if (value.compare(i, 7, "<video>") == 0) { out += "< video>"; i += 7; }
        else { out.push_back(value[i++]); }
    }
    return out;
}
inline std::string ReplaceMuseReasoningEffortTerm(std::string s) {
    const std::pair<const char*, const char*> pairs[] = {
        {"Reasoning effort", "Reasoning strength"},
        {"Reasoning Effort", "Reasoning Strength"},
        {"reasoning effort", "reasoning strength"},
        {"REASONING EFFORT", "REASONING STRENGTH"},
    };
    for (const auto& [from, to] : pairs) {
        const size_t fromLen = std::strlen(from);
        const size_t toLen = std::strlen(to);
        for (size_t p = 0; (p = s.find(from, p)) != std::string::npos; p += toLen) {
            s.replace(p, fromLen, to);
        }
    }
    return s;
}
inline std::pair<std::string, bool> FormatMuseGlimmerPrompt(
    const std::vector<std::pair<std::string, std::string>>& messages,
    ReasoningEffortLevel effort) {
    const bool enableThinking = (effort != ReasoningEffortLevel::Off);
    size_t startIdx = 0;
    std::string instructions;
    if (!messages.empty() && (messages[0].first == "system" || messages[0].first == "developer")) {
        instructions = ReplaceMuseReasoningEffortTerm(EscapeMuseGlimmerText(messages[0].second));
        startIdx = 1;
    }
    std::string lowerInstr = instructions;
    for (char& c : lowerInstr) { if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a'); }
    std::ostringstream out;
    out << "<|begin_of_text|><|start|>system<|message|>"
        << "You are an open source large language model trained by Meta Superintelligence Labs\n\n"
        << "Knowledge cutoff: 2026-02-28.";
    if (!instructions.empty()) out << "\n\n" << instructions;
    if (lowerInstr.find("reasoning strength:") == std::string::npos) {
        out << "\n\nReasoning strength: " << MuseGlimmerEffortString(effort) << ".";
    }
    out << "\n\nUse the appropriate recipient for each message:\n\n"
        << "- \"self\": private reasoning and tool planning.\n"
        << "- \"commentary\": user-visible intermediate updates while the assistant will continue working, including messages sent to the user before or between tool calls.\n"
        << "- \"user\": messages that end the assistant turn, such as a completed response or clarification question that waits for the user's reply; do not use for pre-tool updates or partial responses.\n\n"
        << "# Valid recipients: \"self\", \"commentary\", \"user\".<|eot|>";
    for (size_t i = startIdx; i < messages.size(); ++i) {
        const auto& [role, content] = messages[i];
        const std::string esc = EscapeMuseGlimmerText(content);
        if (role == "system" || role == "developer") {
            out << "<|start|>" << role << "<|message|>" << esc << "<|eot|>";
        } else if (role == "user") {
            out << "<|start|>user<|message|>" << esc << "<|eot|>";
        } else if (role == "assistant") {
            out << "<|start|>assistant to=user<|message|>" << StripLeadingThinkBlock(esc) << "<|eot|>";
        } else if (role == "tool") {
            out << "<|start|>tool tool<|message|><tool_output name=\"tool\">\n" << esc << "\n</tool_output><|eot|>";
        } else {
            out << "<|start|>" << role << "<|message|>" << esc << "<|eot|>";
        }
    }
    if (enableThinking) out << "<|start|>assistant";
    else out << "<|start|>assistant to=user<|message|>";
    return {out.str(), false};
}
struct MuseGlimmerStreamParser {
    enum class Channel { Header, Self, Commentary, User };
    Channel channel = Channel::Header;
    std::string headerBuf;
    int emptyEoms = 0;
    bool sawBody = false;

    explicit MuseGlimmerStreamParser(ReasoningEffortLevel effort = ReasoningEffortLevel::High)
        : channel(effort == ReasoningEffortLevel::Off ? Channel::User : Channel::Header) {}

    static bool MatchRecipient(const std::string& hdr, const char* target) {
        const size_t tLen = std::strlen(target);
        size_t pos = 0;
        while ((pos = hdr.find(target, pos)) != std::string::npos) {
            const bool startOk = (pos == 0) || hdr[pos - 1] == ' ' || hdr[pos - 1] == '\n' ||
                                 hdr[pos - 1] == '\r' || hdr[pos - 1] == '\t';
            const size_t end = pos + tLen;
            const bool endOk = (end == hdr.size()) || hdr[end] == ' ' || hdr[end] == '\n' ||
                               hdr[end] == '\r' || hdr[end] == '\t';
            if (startOk && endOk) return true;
            pos += tLen;
        }
        return false;
    }

    std::string OnStop(bool& inStandardThink) {
        if (channel == Channel::Self && inStandardThink) {
            inStandardThink = false;
            return "\n</think>\n\n";
        }
        return {};
    }

    void OnForceCloseThink() {
        channel = Channel::User;
        headerBuf.clear();
        emptyEoms = 0;
        sawBody = false;
    }

    template <typename TextFn>
    std::string HandleToken(const std::string& special, TextFn&& getText, bool& inStandardThink,
                            int& thinkTokens, bool& hitEog) {
        std::string piece;
        if (special == "<|start|>") {
            if (channel == Channel::Self && inStandardThink) {
                inStandardThink = false;
                piece = "\n</think>\n\n";
            }
            channel = Channel::Header;
            headerBuf.clear();
            sawBody = false;
        } else if (special == "<|eom|>") {
            if (!sawBody && ++emptyEoms >= 8) {
                if (channel == Channel::Self && inStandardThink) {
                    inStandardThink = false;
                    piece = "\n</think>\n\n";
                }
                hitEog = true;
                return piece;
            }
            if (sawBody) emptyEoms = 0;
            if (channel == Channel::Self && inStandardThink) {
                inStandardThink = false;
                piece = "\n</think>\n\n";
            } else if (channel == Channel::Commentary && sawBody) {
                piece = "\n\n";
            }
            channel = Channel::Header;
            headerBuf.clear();
            sawBody = false;
        } else if (special == "<|message|>") {
            if (channel == Channel::Header) {
                if (MatchRecipient(headerBuf, "to=self")) {
                    channel = Channel::Self;
                    inStandardThink = true;
                    piece = "<think>\n";
                } else if (MatchRecipient(headerBuf, "to=commentary")) {
                    channel = Channel::Commentary;
                    inStandardThink = false;
                } else {
                    channel = Channel::User;
                    inStandardThink = false;
                }
                headerBuf.clear();
                sawBody = false;
            } else {
                const std::string txt = getText();
                if (!txt.empty()) { sawBody = true; emptyEoms = 0; }
                if (channel == Channel::Self) ++thinkTokens;
                piece = txt;
            }
        } else if (channel == Channel::Header) {
            headerBuf += getText();
            if (headerBuf.size() > 64) {
                // Fallback if a degenerate generation skips <|message|>.
                channel = Channel::User;
                piece.swap(headerBuf);
                sawBody = true;
            }
        } else {
            const std::string txt = getText();
            if (!txt.empty()) { sawBody = true; emptyEoms = 0; }
            if (channel == Channel::Self) ++thinkTokens;
            piece = txt;
        }
        return piece;
    }
};
inline std::pair<std::string, bool> FormatQwen4Prompt(
    const std::vector<std::pair<std::string, std::string>>& messages,
    ReasoningEffortLevel effort) {
    const bool enableThinking = (effort != ReasoningEffortLevel::Off);
    std::ostringstream out;
    out << "<|im_start|>system\nReasoning effort is set to "
        << Qwen4EffortString(effort) << ".<|im_end|>\n";
    for (const auto& [role, content] : messages) {
        if (role == "assistant") {
            out << "<|im_start|>assistant\n<think></think>" << StripLeadingThinkBlock(content) << "<|im_end|>\n";
        } else {
            const std::string mapped = (role == "developer") ? "system" : role;
            out << "<|im_start|>" << mapped << "\n" << content << "<|im_end|>\n";
        }
    }
    out << "<|im_start|>assistant\n<think>";
    if (!enableThinking) out << "</think>";
    return {out.str(), enableThinking};
}
inline std::pair<std::string, bool> FormatQwen4Prompt(
    const std::vector<std::pair<std::string, std::string>>& messages,
    bool enableThinking) {
    return FormatQwen4Prompt(messages, enableThinking ? ReasoningEffortLevel::High : ReasoningEffortLevel::Off);
}
inline int Utf8LeadLength(unsigned char first) {
    if (first <= 0x7F) return 1;
    if (first >= 0xC2 && first <= 0xDF) return 2;
    if (first >= 0xE0 && first <= 0xEF) return 3;
    if (first >= 0xF0 && first <= 0xF4) return 4;
    return 0;
}
inline bool ValidUtf8Sequence(const std::string& text, size_t offset, int length, bool prefixOnly) {
    if (offset >= text.size() || length < 1 || length > 4) return false;
    if (length == 1) return true;
    const size_t avail = text.size() - offset;
    if (!prefixOnly && avail < static_cast<size_t>(length)) return false;
    if (avail <= 1) return true;
    const auto first = static_cast<unsigned char>(text[offset]);
    const auto second = static_cast<unsigned char>(text[offset + 1]);
    if (second < 0x80 || second > 0xBF) return false;
    if ((first == 0xE0 && second < 0xA0) || (first == 0xED && second > 0x9F) ||
        (first == 0xF0 && second < 0x90) || (first == 0xF4 && second > 0x8F)) {
        return false;
    }
    const size_t checkEnd = std::min(text.size(), offset + static_cast<size_t>(length));
    for (size_t i = offset + 2; i < checkEnd; ++i) {
        const auto next = static_cast<unsigned char>(text[i]);
        if (next < 0x80 || next > 0xBF) return false;
    }
    return true;
}
} // namespace omni::plan
