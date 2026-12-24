// Host C++17 property-based tests & exhaustive formal invariant verifier for bako/LlamaRuntimePlan.h.
// Build & run with:
//   clang++ -std=c++17 -O2 -Wall -Wextra -Werror -fsanitize=address,undefined \
//     -I runtime/core/include runtime/core/tests/LlamaRuntimePlanPropertyTest.cpp \
//     -o /tmp/bako_core_plan_test && /tmp/bako_core_plan_test

#include <bako/LlamaRuntimePlan.h>

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <random>
#include <string>
#include <vector>

using namespace omni::plan;

static void ProveSplitGgufInvariants() {
    std::mt19937_64 rng(0xC0FFEE123456789ULL);

    // 1. Exhaustive proof over all valid (idx, total) in 1 <= idx <= total <= 64, total >= 2.
    int validCount = 0;
    for (int total = 2; total <= 64; ++total) {
        for (int idx = 1; idx <= total; ++idx) {
            char buf[64];
            std::snprintf(buf, sizeof(buf), "Qwen4-35B-A3B-%05d-of-%05d.gguf", idx, total);
            const auto info = ParseSplitGgufPath(buf);
            assert(info.isSplit);
            assert(info.shardIndex == idx);
            assert(info.totalShards == total);
            assert(info.prefix == "Qwen4-35B-A3B");
            assert(info.ext == ".gguf");
            ++validCount;
        }
    }
    assert(validCount == (64 * 65) / 2 - 1);

    // 2. Counterexample regression: idx == 0, idx > total, total < 2, total > 64 MUST be rejected.
    const char* invalidPaths[] = {
        "model-00000-of-00002.gguf",
        "model-00003-of-00002.gguf",
        "model-00001-of-00001.gguf",
        "model-00001-of-00000.gguf",
        "model-00001-of-00065.gguf",
        "-00001-of-00002.gguf",       // empty prefix
        "model-0000a-of-00002.gguf",
        "model-00001-of-00002.bin",
        "",
    };
    for (const char* p : invalidPaths) {
        assert(!ParseSplitGgufPath(p).isSplit);
    }

    // 3. Randomized fuzz (10,000 arbitrary strings): ParseSplitGgufPath never crashes and upholds postconditions.
    for (int iter = 0; iter < 10000; ++iter) {
        const size_t len = rng() % 64;
        std::string s(len, '\0');
        for (size_t i = 0; i < len; ++i) s[i] = static_cast<char>(32 + (rng() % 95));
        const auto info = ParseSplitGgufPath(s);
        if (info.isSplit) {
            assert(info.totalShards >= 2 && info.totalShards <= 64);
            assert(info.shardIndex >= 1 && info.shardIndex <= info.totalShards);
            assert(!info.prefix.empty());
        }
    }
    std::printf("[PASS] SplitGguf exhaustive + 10,000 fuzz proofs\n");
}

static void ProveHexagonIovaInvariants() {
    std::mt19937_64 rng(0xBEEF42ULL);

    for (int iter = 0; iter < 50000; ++iter) {
        HexagonPlanInput in;
        in.availSessions = rng() % 10;
        in.activeTrunkBytes = (1ULL + (rng() % (128ULL * 1024ULL))) * kMiB;
        in.hexagonSupportedBytes = (rng() % 3 == 0)
            ? in.activeTrunkBytes
            : std::max<uint64_t>(kMiB, in.activeTrunkBytes * (10 + (rng() % 91)) / 100);
        in.blockCount = static_cast<int32_t>(rng() % 200);
        in.expertCount = (rng() % 2 == 0) ? 0 : static_cast<int32_t>(1 + (rng() % 256));
        in.hasOpenCl = (rng() % 2) == 1;
        in.allowOpenClOverflow = (rng() % 2) == 1;
        const uint64_t outChoice = rng() % 5;
        in.outputWeightBytes = (outChoice == 0) ? 0ULL
            : (outChoice == 1) ? in.hexagonSupportedBytes
            : (outChoice == 2) ? (in.hexagonSupportedBytes + 64ULL * kMiB)
            : std::min<uint64_t>(in.hexagonSupportedBytes, (1ULL + (rng() % 4096ULL)) * kMiB);

        const auto p = PlanHexagonOffload(in);
        if (!p.valid) {
            // Invalid plan is ONLY permitted when no sessions exist OR weights exceed HTP safe ceiling
            // with either unknown blockCount==0 or even 1 layer (+ outputWeightBytes) exceeding safe budget (CE-14 / INV-1).
            assert(p.neededSessions == 0 && p.nGpuLayers == 0);
            if (in.availSessions > 0) {
                const bool isLarge = in.activeTrunkBytes > 3ULL * kGiB;
                const uint64_t hexBytes = in.hexagonSupportedBytes > 0 ? in.hexagonSupportedBytes : in.activeTrunkBytes;
                const uint64_t maxW = kHexagonSessionVmemSafeBytes - (isLarge ? kHexagonComputeUbatch64Bytes : 400ULL * kMiB) - kHexagonOverheadBytes;
                const size_t maxSess = std::min(in.availSessions, kMaxHexagonSessions);
                const uint64_t totalSafe = maxSess * maxW;
                const uint64_t outB = std::min(in.outputWeightBytes, hexBytes);
                assert(EstimateWorstFullOffloadSessionBytes(hexBytes, outB, in.blockCount, maxSess) > maxW || hexBytes > totalSafe);
                assert(!(in.allowOpenClOverflow && in.hasOpenCl && in.expertCount == 0));
                if (in.blockCount > 0 && outB == 0) {
                    assert(static_cast<int32_t>(std::floor(static_cast<double>(in.blockCount) * static_cast<double>(totalSafe) / static_cast<double>(hexBytes))) < 1);
                }
            }
            continue;
        }
        assert(p.valid);
        assert(p.noHost);
        assert(p.neededSessions >= 1 && p.neededSessions <= std::min(in.availSessions, kMaxHexagonSessions));
        assert(p.nUbatch > 0 && p.nUbatch <= p.nBatch);
        assert(p.mtpUbatch > 0 && p.mtpUbatch <= p.mtpBatch && p.mtpBatch <= p.nBatch);

        if (in.expertCount > 0) {
            assert(!p.spillDenseToOpenCl); // Formal non-ping-pong MoE invariant
        }
        if (p.spillDenseToOpenCl) {
            assert(in.hasOpenCl && in.allowOpenClOverflow && in.expertCount == 0);
            assert(p.htpSplitWeight > 0.0f && p.openClSplitWeight > 0.0f);
        }

        const bool isLarge = in.activeTrunkBytes > 3ULL * kGiB;
        const uint64_t computeBytes = !isLarge
            ? 400ULL * kMiB
            : (p.nUbatch >= 128 ? kHexagonComputeUbatch128Bytes : kHexagonComputeUbatch64Bytes);
        const uint64_t hexBytes = in.hexagonSupportedBytes > 0 ? in.hexagonSupportedBytes : in.activeTrunkBytes;
        const uint64_t outB = std::min(in.outputWeightBytes, hexBytes);
        const uint64_t maxW = kHexagonSessionVmemSafeBytes - computeBytes - kHexagonOverheadBytes;

        if (!p.spillDenseToOpenCl) {
            if (p.nGpuLayers > 0) {
                assert(in.blockCount > 0 && p.nGpuLayers >= 1 && p.nGpuLayers <= in.blockCount);
                if (outB > 0 && hexBytes > outB) {
                    const int32_t repLayers = std::max(0, p.nGpuLayers - 1);
                    const uint64_t repOffloaded = static_cast<uint64_t>(
                        std::ceil(static_cast<double>(hexBytes - outB) * static_cast<double>(repLayers) / static_cast<double>(in.blockCount)));
                    assert(EstimateWorstFullOffloadSessionBytes(repOffloaded + outB, outB, repLayers, p.neededSessions) <= maxW);
                    // Cross-check directly against llama-model.cpp:1921-1931 uniform slot assignment
                    const int32_t actGpuLayers = std::min<int32_t>(p.nGpuLayers, in.blockCount + 1);
                    std::vector<uint64_t> sessBytes(p.neededSessions, 0ULL);
                    const double repPerLayer = static_cast<double>(hexBytes - outB) / static_cast<double>(in.blockCount);
                    for (int32_t slot = 0; slot < actGpuLayers; ++slot) {
                        const float frac = static_cast<float>(slot) / static_cast<float>(actGpuLayers);
                        size_t dev = 0;
                        while (dev + 1 < p.neededSessions && static_cast<float>(dev + 1) / static_cast<float>(p.neededSessions) <= frac) ++dev;
                        sessBytes[dev] += (slot + 1 == actGpuLayers) ? outB : static_cast<uint64_t>(std::ceil(repPerLayer));
                    }
                    for (uint64_t b : sessBytes) assert(b <= maxW + kMiB);
                } else {
                    const uint64_t offloadedBytes = static_cast<uint64_t>(
                        std::floor(static_cast<double>(hexBytes) * static_cast<double>(p.nGpuLayers) / static_cast<double>(in.blockCount)));
                    const uint64_t perSess = offloadedBytes / p.neededSessions;
                    assert(perSess + computeBytes + kHexagonOverheadBytes <= kHexagonSessionVmemSafeBytes + kMiB);
                }
            } else {
                const uint64_t perSess = p.offloadOutputToCpu
                    ? EstimateWorstFullOffloadSessionBytes(hexBytes - outB, 0ULL, in.blockCount, p.neededSessions)
                    : EstimateWorstFullOffloadSessionBytes(hexBytes, outB, in.blockCount, p.neededSessions);
                if (p.offloadOutputToCpu) {
                    assert(outB > 0ULL && hexBytes > outB && in.blockCount > 0);
                    if (p.neededSessions > 1) {
                        // Cross-check FillEvenOutputCpuSplits against llama-model.cpp:1913-1931 verbatim!
                        std::vector<float> splits(p.neededSessions, 0.0f);
                        FillEvenOutputCpuSplits(in.blockCount, p.neededSessions, splits.data());
                        float splitSum = 0.0f;
                        for (size_t i = 0; i < p.neededSessions; ++i) { splitSum += splits[i]; splits[i] = splitSum; }
                        for (size_t i = 0; i < p.neededSessions; ++i) splits[i] = splitSum != 0.0f ? splits[i] / splitSum : float(i + 1) / p.neededSessions;
                        const int32_t actGpuLayers = in.blockCount + 1;
                        std::vector<int32_t> layerCounts(p.neededSessions, 0);
                        for (int32_t il = 0; il < in.blockCount; ++il) {
                            const int layerGpu = static_cast<int>(std::upper_bound(splits.begin(), splits.end(), static_cast<float>(il) / static_cast<float>(actGpuLayers)) - splits.begin());
                            assert(layerGpu >= 0 && static_cast<size_t>(layerGpu) < p.neededSessions);
                            layerCounts[layerGpu]++;
                        }
                        const int32_t maxRepSlots = static_cast<int32_t>(CeilDivU64(static_cast<uint64_t>(in.blockCount), p.neededSessions));
                        for (int32_t cnt : layerCounts) assert(cnt <= maxRepSlots);
                    }
                }
                assert(perSess <= maxW + kMiB);
            }
        }
    }

    // Specific Qwen4-35B-A3B proofs:
    {
        HexagonPlanInput q4Native{4, 10200ULL * kMiB, 10200ULL * kMiB, 40, 256, true, true};
        const auto p = PlanHexagonOffload(q4Native);
        assert(p.valid && p.neededSessions == 4 && p.nGpuLayers == -1 && p.nUbatch == 64 && !p.spillDenseToOpenCl);
    }
    {
        HexagonPlanInput q4Ud{4, 11325ULL * kMiB, 5335ULL * kMiB, 41, 256, true, true};
        const auto p = PlanHexagonOffload(q4Ud);
        assert(p.valid && p.neededSessions == 4 && p.nGpuLayers == -1 && p.nUbatch == 128 && !p.spillDenseToOpenCl);
    }
    // Muse Glimmer 1.5 30B IQ2_XXS (7153 MiB hex, 882 MiB output.weight, 52 blocks):
    // - On 1 session, MUST reserve output.weight so tail HTP0 stays <= 2720 MiB (15 repeating + output = 2691 MiB).
    // - On 4 sessions, MUST offload all 52 layers + output at ubatch=64 (tail session 2450 MiB > 1720 MiB ubatch=128 cap).
    {
        HexagonPlanInput muse1{1, 7574ULL * kMiB, 7153ULL * kMiB, 52, 0, false, false, 882ULL * kMiB};
        const auto p1 = PlanHexagonOffload(muse1);
        assert(p1.valid && p1.neededSessions == 1 && p1.nGpuLayers == 16 && p1.nUbatch == 64);
        HexagonPlanInput muse4{4, 7574ULL * kMiB, 7153ULL * kMiB, 52, 0, false, false, 882ULL * kMiB};
        const auto p4 = PlanHexagonOffload(muse4);
        assert(p4.valid && p4.neededSessions == 4 && p4.nGpuLayers == -1 && p4.nUbatch == 64);
    }
    // Pack-of-Pups 35B-A3B IQ2_XXS (10259 MiB hex, 338 MiB output, 40 blocks) on 4 sessions:
    // Offloads all 40 repeating layers to HTP and places only output.weight on CPU (2481 <= 2620 MiB/sess).
    {
        assert(IsHexagonNativeTypeCode(44)); // PUP_T2
        HexagonPlanInput pup4{4, 10531ULL * kMiB, 10259ULL * kMiB, 40, 256, false, false, 338ULL * kMiB};
        const auto p = PlanHexagonOffload(pup4);
        assert(p.valid && p.neededSessions == 4 && p.nGpuLayers == -1 && p.offloadOutputToCpu && p.nUbatch == 64 && !p.spillDenseToOpenCl);
    }
    // Pack-of-Pups lossless PUP_T2 (actual phone bytes: 10801.6 MiB repeating + 520 MiB output, 40 blocks) on 4 sessions:
    // 10802 / 4 = 2700.5 <= 2720 MiB (maxWeightPerSess = 3000 - 80 - 200) -> 40/40 layers on HTP, output on CPU.
    {
        HexagonPlanInput pupLossless{4, 11820ULL * kMiB, 11322ULL * kMiB, 40, 256, false, false, 520ULL * kMiB};
        const auto p = PlanHexagonOffload(pupLossless);
        assert(p.valid && p.neededSessions == 4 && p.nGpuLayers == -1 && p.offloadOutputToCpu && p.nUbatch == 64);
    }
    // High-severity regressions from code review:
    // 1) repBytes == 0 && outBytes > maxWeightPerSess MUST fail closed (never return valid=true).
    {
        HexagonPlanInput outOnly4{4, 4ULL * kGiB, 3000ULL * kMiB, 40, 0, false, false, 3000ULL * kMiB};
        const auto p = PlanHexagonOffload(outOnly4);
        assert(!p.valid && p.neededSessions == 0 && p.nGpuLayers == 0);
    }
    // 2) Tiny repBytes (1 byte) with outBytes > maxWeightPerSess MUST NOT trigger float-to-int UB.
    {
        HexagonPlanInput tinyRep{4, 4ULL * kGiB, 3000ULL * kMiB + 1ULL, 40, 0, false, false, 3000ULL * kMiB};
        const auto p = PlanHexagonOffload(tinyRep);
        assert(!p.valid && p.neededSessions == 0 && p.nGpuLayers == 0);
    }
    // 3) Small trunk (<= 3 GiB) with oversized outputWeightBytes > 2400 MiB MUST fail closed.
    {
        HexagonPlanInput smallBigOut{4, 2900ULL * kMiB, 2500ULL * kMiB, 12, 0, false, false, 2500ULL * kMiB};
        const auto p = PlanHexagonOffload(smallBigOut);
        assert(!p.valid && p.neededSessions == 0 && p.nGpuLayers == 0);
    }
    // 4) Overflow-safe CeilDivU64 & EstimateWorstFullOffloadSessionBytes at UINT64_MAX boundary.
    assert(CeilDivU64(std::numeric_limits<uint64_t>::max(), 4ULL) == (std::numeric_limits<uint64_t>::max() / 4ULL) + 1ULL);
    assert(EstimateWorstFullOffloadSessionBytes(std::numeric_limits<uint64_t>::max(), 0ULL, 40, 4) > 0ULL);
    // Nanbeige4.3-3B looped transformer (~2.16 GiB HTP weights): MUST stay on 1 single HTP0 session
    // AND keep both 4K F16 KV (704 MiB -> 935 tok/s prefill) and 8K Q8_0 KV (748 MiB) on HTP0!
    {
        HexagonPlanInput nbHex{4, 2560ULL * kMiB, 2158ULL * kMiB, 44, 0, true, false};
        const auto p = PlanHexagonOffload(nbHex);
        assert(p.valid && p.neededSessions == 1 && p.nGpuLayers == -1 && p.nBatch == 512 && p.nUbatch == 512);
        assert(ShouldOffloadKqvToHexagon(4096, true, 704ULL * kMiB, 1, 2158ULL * kMiB, 350ULL * kMiB));
        assert(ShouldOffloadKqvToHexagon(8192, true, 748ULL * kMiB, 1, 2158ULL * kMiB, 350ULL * kMiB));
        // CE-20: Q4_0 KV cache (mode 2) must NEVER offload KV onto Hexagon HTP0 (prevents SET_ROWS SIGABRT).
        assert(!ShouldOffloadKqvToHexagon(4096, true, 704ULL * kMiB, 1, 1024ULL * kMiB, 180ULL * kMiB, 2, false));
        assert(!ShouldOffloadKqvToHexagon(8192, true, 748ULL * kMiB, 1, 2158ULL * kMiB, 350ULL * kMiB, 2, false));
        assert(!ShouldOffloadKqvToHexagon(65536, true, 100ULL * kMiB, 4, 2000ULL * kMiB, 180ULL * kMiB, 2, false));
        // Pre-v75 Hexagon (v66-v73: SM8250..SM8635/SM7635) skips the 8 Gen 3 fast-path so weights+KV+compute fit strictly inside 3000 MiB.
        assert(!ShouldOffloadKqvToHexagon(8192, true, 748ULL * kMiB, 1, 2158ULL * kMiB, 350ULL * kMiB, 1, true));
        assert(ShouldOffloadKqvToHexagon(4096, true, 500ULL * kMiB, 1, 1800ULL * kMiB, 350ULL * kMiB, 1, true));
    }
    assert(ShouldOffloadKqvToHexagon(4096, true));
    assert(ShouldOffloadKqvToHexagon(65536, true));
    assert(!ShouldOffloadKqvToHexagon(131072, true));
    assert(!ShouldOffloadKqvToHexagon(1048576, true));
    assert(ShouldOffloadKqvToHexagon(1048576, false));
    assert(ResolveUltraLongContextUbatch(65536, 64, true) == 64);
    assert(ResolveUltraLongContextUbatch(262144, 128, true) == 64);
    assert(ResolveUltraLongContextUbatch(524288, 128, true) == 64);
    assert(ResolveUltraLongContextUbatch(1048576, 64, true) == 64);
    assert(ResolveUltraLongContextUbatch(1048576, 16, true) == 16);
    assert(ResolveUltraLongContextUbatch(1048576, 128, false) == 128);
    assert(ShouldEnableMtpForContext(262144, 1));
    assert(!ShouldEnableMtpForContext(524288, 1));
    assert(!ShouldEnableMtpForContext(1048576, 1));
    assert(!ShouldEnableMtpForContext(4096, 0));
    assert(ResolvePreferredKvQuantMode(true, 1048576, 0) == 2);
    assert(ResolvePreferredKvQuantMode(true, 1048576, 1) == 2);
    assert(ResolvePreferredKvQuantMode(false, 524288, 0) == 2);
    assert(ResolvePreferredKvQuantMode(true, 262144, 0) == 2);
    assert(ResolvePreferredKvQuantMode(true, 65536, 0) == 1);
    std::printf("[PASS] Hexagon IOVA safety & Qwen4 placement (50,000 property cases)\n");
}

static void ProveMtpSpeculativeInvariants() {
    std::mt19937 rng(0x1337C0DEu);
    std::uniform_real_distribution<float> dist(-12.0f, 12.0f);

    for (int iter = 0; iter < 5000; ++iter) {
        const int32_t nVocab = 2 + static_cast<int32_t>(rng() % 512);
        std::vector<float> logits(static_cast<size_t>(nVocab));
        for (float& x : logits) x = dist(rng);
        if (iter % 2 == 0) logits[rng() % static_cast<size_t>(nVocab)] += 10.0f;
        const float minProb = 0.55f;

        int32_t refBest = 0;
        float refMax = logits[0];
        for (int32_t i = 1; i < nVocab; ++i) {
            if (logits[i] > refMax) { refMax = logits[i]; refBest = i; }
        }
        double refSum = 0.0;
        for (float x : logits) refSum += std::exp(static_cast<double>(x - refMax));
        const double refProb = 1.0 / refSum;

        const auto got = SelectMtpDraftCandidate(logits.data(), nVocab, minProb);
        if (std::abs(refProb - minProb) > 1e-4) {
            assert(got.accepted == (refProb >= minProb));
            if (got.accepted) {
                assert(got.tokenId == refBest);
                assert(std::abs(got.prob - static_cast<float>(refProb)) < 1e-3f);
            }
        }
    }

    {
        float nanLogits[4] = {std::numeric_limits<float>::quiet_NaN(), 5.0f, 1.0f, 0.0f};
        assert(!SelectMtpDraftCandidate(nanLogits, 4, 0.55f).accepted);
        float infLogits[4] = {1.0f, std::numeric_limits<float>::infinity(), 0.0f, -1.0f};
        assert(!SelectMtpDraftCandidate(infLogits, 4, 0.55f).accepted);
        float negInfLogits[4] = {1.0f, -std::numeric_limits<float>::infinity(), 0.0f, -1.0f};
        assert(!SelectMtpDraftCandidate(negInfLogits, 4, 0.55f).accepted);
    }

    for (int maxD = 0; maxD <= 8; ++maxD) {
        for (uint32_t rs = 0; rs <= 8; ++rs) {
            for (int ctx = 4; ctx <= 32; ctx += 7) {
                for (int pos = 0; pos <= ctx + 2; ++pos) {
                    for (int maxNew = 0; maxNew <= 12; maxNew += 3) {
                        for (int gen = 0; gen <= maxNew + 2; gen += 3) {
                            const int step = ComputeMtpMaxStepDrafts(maxD, maxNew, gen, ctx, pos, rs);
                            assert(step >= 0 && step <= maxD);
                            if (step > 0) {
                                assert(rs >= 2 && static_cast<uint32_t>(step) <= rs - 1u);
                                assert(gen + step <= maxNew);
                                assert(pos + 1 + step < ctx);
                            }
                        }
                    }
                }
            }
        }
    }
    std::printf("[PASS] MTP algebraic softmax gate + NaN/Inf + n_rs_seq rollback proofs\n");
}

static void ProvePromptNgramAndQwen4AndUtf8Invariants() {
    std::mt19937 rng(0xFACEB00Cu);

    for (int iter = 0; iter < 5000; ++iter) {
        const size_t len = rng() % 80;
        std::vector<int32_t> hist(len);
        for (int32_t& t : hist) t = static_cast<int32_t>(rng() % 8);
        const int maxD = 1 + static_cast<int>(rng() % 6);
        const auto drafts = LookupPromptNgramDraft(hist, maxD, 3);
        assert(static_cast<int>(drafts.size()) <= maxD);
        if (!drafts.empty()) {
            assert(hist.size() >= 5);
            bool witnessed = false;
            const size_t suf = hist.size() - 3;
            for (size_t i = 0; i + 3 + drafts.size() <= hist.size() && i < suf; ++i) {
                if (hist[i] == hist[suf] && hist[i + 1] == hist[suf + 1] && hist[i + 2] == hist[suf + 2]) {
                    bool ok = true;
                    for (size_t j = 0; j < drafts.size(); ++j) {
                        if (hist[i + 3 + j] != drafts[j]) { ok = false; break; }
                    }
                    if (ok) { witnessed = true; break; }
                }
            }
            assert(witnessed);
        }
    }

    const std::pair<ReasoningEffortLevel, const char*> tiers[] = {
        {ReasoningEffortLevel::Off,    "off"},
        {ReasoningEffortLevel::Low,    "low"},
        {ReasoningEffortLevel::Medium, "high"},
        {ReasoningEffortLevel::High,   "high"},
        {ReasoningEffortLevel::XHigh,  "xhigh"},
    };
    for (const auto& [level, label] : tiers) {
        const bool thinking = (level != ReasoningEffortLevel::Off);
        std::vector<std::pair<std::string, std::string>> msgs = {
            {"developer", "Be concise."},
            {"user", "Hi"},
            {"assistant", "<think>prior thought</think>\nHello!"},
            {"user", "Next?"},
        };
        const auto formatted = FormatQwen4Prompt(msgs, level);
        const std::string& prompt = formatted.first;
        const bool opened = formatted.second;
        assert(opened == thinking);
        assert(prompt.find("Reasoning effort is set to " + std::string(label) + ".") != std::string::npos);
        assert(prompt.find("<|im_start|>developer") == std::string::npos);
        assert(prompt.find("prior thought") == std::string::npos);
        assert(prompt.find("<think></think>Hello!<|im_end|>") != std::string::npos);
        auto countSub = [&](const char* sub) {
            size_t c = 0, p = 0;
            while ((p = prompt.find(sub, p)) != std::string::npos) { ++c; p += std::strlen(sub); }
            return c;
        };
        const size_t nOpen = countSub("<think>");
        const size_t nClose = countSub("</think>");
        assert(thinking ? (nOpen == nClose + 1) : (nOpen == nClose));
    }
    assert(std::string(InklingEffortString(ReasoningEffortLevel::Off)) == "0.0");
    assert(std::string(InklingEffortString(ReasoningEffortLevel::Low)) == "0.2");
    assert(std::string(InklingEffortString(ReasoningEffortLevel::Medium)) == "0.7");
    assert(std::string(InklingEffortString(ReasoningEffortLevel::High)) == "0.9");
    assert(std::string(InklingEffortString(ReasoningEffortLevel::XHigh)) == "0.99");

    // Muse Glimmer prompt formatting, effort mapping, and control-token neutralization
    assert(IsMuseGlimmerTemplate("<|start|>assistant to=self<|message|>hi<|eot|>"));
    assert(!IsMuseGlimmerTemplate("<|im_start|>assistant\n"));
    assert(EscapeMuseGlimmerText("a<|eot|>b<image>c<video>") == "a< |eot|>b< image>c< video>");
    const std::pair<ReasoningEffortLevel, const char*> museTiers[] = {
        {ReasoningEffortLevel::Off,    "8"},
        {ReasoningEffortLevel::Low,    "8"},
        {ReasoningEffortLevel::Medium, "32"},
        {ReasoningEffortLevel::High,   "256"},
        {ReasoningEffortLevel::XHigh,  "512"},
    };
    for (const auto& [level, strength] : museTiers) {
        std::vector<std::pair<std::string, std::string>> msgs = {
            {"system", "Be concise. Respect Reasoning effort guidelines."},
            {"user", "Hello <|eot|>"},
            {"assistant", "<think>hidden</think>\nHi there"},
            {"user", "Draw a cat"},
        };
        const auto [prompt, opened] = FormatMuseGlimmerPrompt(msgs, level);
        assert(!opened);
        assert(prompt.rfind("<|begin_of_text|><|start|>system<|message|>", 0) == 0);
        assert(prompt.find("Reasoning strength guidelines.") != std::string::npos);
        assert(prompt.find("Reasoning strength: " + std::string(strength) + ".") != std::string::npos);
        assert(prompt.find("Hello < |eot|>") != std::string::npos);
        assert(prompt.find("hidden") == std::string::npos);
        assert(prompt.find("<|start|>assistant to=user<|message|>Hi there<|eot|>") != std::string::npos);
        const std::string expectedTail = (level == ReasoningEffortLevel::Off)
            ? "<|start|>assistant to=user<|message|>"
            : "<|start|>assistant";
        assert(prompt.size() >= expectedTail.size() && prompt.compare(prompt.size() - expectedTail.size(), expectedTail.size(), expectedTail) == 0);
    }
    // Muse edge cases: developer/tool roles, existing Reasoning strength:, and overlapping escapes
    {
        std::vector<std::pair<std::string, std::string>> msgs = {
            {"developer", "Reasoning strength: 64."},
            {"user", "Check <<|patch|> and <image>"},
            {"tool", "ok"},
        };
        const auto [prompt, opened] = FormatMuseGlimmerPrompt(msgs, ReasoningEffortLevel::High);
        assert(!opened);
        assert(prompt.find("Reasoning strength: 64.") != std::string::npos);
        assert(prompt.find("Reasoning strength: 256.") == std::string::npos);
        assert(prompt.find("Check << |patch|> and < image>") != std::string::npos);
        assert(prompt.find("<|start|>tool tool<|message|><tool_output name=\"tool\">\nok\n</tool_output><|eot|>") != std::string::npos);
    }
    // MuseGlimmerStreamParser state machine tests
    {
        // 1. Normal to=self -> to=user
        MuseGlimmerStreamParser p(ReasoningEffortLevel::High);
        bool inThink = false, hitEog = false;
        int thinkToks = 0;
        std::string out;
        auto feed = [&](const std::string& sp, const std::string& txt) {
            out += p.HandleToken(sp, [&]() { return txt; }, inThink, thinkToks, hitEog);
        };
        feed("", "assistant to=self");
        feed("<|message|>", "");
        assert(inThink && p.channel == MuseGlimmerStreamParser::Channel::Self);
        feed("", "plan A");
        feed("", " step 2");
        assert(thinkToks == 2);
        feed("<|eom|>", "");
        assert(!inThink && p.channel == MuseGlimmerStreamParser::Channel::Header);
        feed("<|start|>", "");
        feed("", "assistant to=user");
        feed("<|message|>", "");
        feed("", "Answer!");
        feed("<|eom|>", "");
        assert(out == "<think>\nplan A step 2\n</think>\n\nAnswer!" && !hitEog);

        // 2. to=commentary emits \n\n boundary only when body was seen
        MuseGlimmerStreamParser pc(ReasoningEffortLevel::Medium);
        inThink = false; hitEog = false; thinkToks = 0; out.clear();
        auto feedC = [&](const std::string& sp, const std::string& txt) {
            out += pc.HandleToken(sp, [&]() { return txt; }, inThink, thinkToks, hitEog);
        };
        feedC("", "assistant to=commentary");
        feedC("<|message|>", "");
        feedC("", "Working...");
        feedC("<|eom|>", "");
        feedC("<|start|>", "");
        feedC("", "assistant to=user");
        feedC("<|message|>", "");
        feedC("", "Done.");
        assert(out == "Working...\n\nDone." && !hitEog);

        // 3. Recipient matching enforces both leading and trailing whitespace/end boundaries
        assert(MuseGlimmerStreamParser::MatchRecipient("assistant to=self", "to=self"));
        assert(MuseGlimmerStreamParser::MatchRecipient("assistant to=self\n", "to=self"));
        assert(MuseGlimmerStreamParser::MatchRecipient("to=self", "to=self"));
        assert(!MuseGlimmerStreamParser::MatchRecipient("assistant to=selfie", "to=self"));
        assert(!MuseGlimmerStreamParser::MatchRecipient("foo_to=self", "to=self"));

        // 4. Stop mid-think auto-closes </think>
        MuseGlimmerStreamParser ps(ReasoningEffortLevel::High);
        inThink = false; hitEog = false; thinkToks = 0; out.clear();
        out += ps.HandleToken("", []() { return "assistant to=self"; }, inThink, thinkToks, hitEog);
        out += ps.HandleToken("<|message|>", []() { return ""; }, inThink, thinkToks, hitEog);
        out += ps.HandleToken("", []() { return "thinking"; }, inThink, thinkToks, hitEog);
        assert(inThink);
        out += ps.OnStop(inThink);
        assert(!inThink && out == "<think>\nthinking\n</think>\n\n");

        // 5. Empty <|eom|> closes </think> on first boundary; 8 consecutive empty <|eom|> halts generation
        MuseGlimmerStreamParser pe(ReasoningEffortLevel::High);
        inThink = false; hitEog = false; thinkToks = 0;
        pe.HandleToken("", []() { return "assistant to=self"; }, inThink, thinkToks, hitEog);
        pe.HandleToken("<|message|>", []() { return ""; }, inThink, thinkToks, hitEog);
        assert(inThink);
        const std::string firstEmpty = pe.HandleToken("<|eom|>", []() { return ""; }, inThink, thinkToks, hitEog);
        assert(!hitEog && !inThink && firstEmpty == "\n</think>\n\n");
        for (int i = 1; i < 7; ++i) {
            pe.HandleToken("<|eom|>", []() { return ""; }, inThink, thinkToks, hitEog);
            assert(!hitEog);
        }
        pe.HandleToken("<|eom|>", []() { return ""; }, inThink, thinkToks, hitEog);
        assert(hitEog);

        // 6. Malformed header >64 bytes falls back to User channel
        MuseGlimmerStreamParser pm(ReasoningEffortLevel::High);
        inThink = false; hitEog = false; thinkToks = 0;
        const std::string longHdr(65, 'x');
        const std::string fallback = pm.HandleToken("", [&]() { return longHdr; }, inThink, thinkToks, hitEog);
        assert(pm.channel == MuseGlimmerStreamParser::Channel::User && fallback == longHdr && pm.sawBody);

        // 7. ForceCloseThink switches to User and resets buffers
        MuseGlimmerStreamParser pf(ReasoningEffortLevel::High);
        inThink = false; hitEog = false; thinkToks = 0;
        pf.HandleToken("", []() { return "assistant to=self"; }, inThink, thinkToks, hitEog);
        pf.HandleToken("<|message|>", []() { return ""; }, inThink, thinkToks, hitEog);
        pf.OnForceCloseThink();
        assert(pf.channel == MuseGlimmerStreamParser::Channel::User && pf.headerBuf.empty() && !pf.sawBody);
    }
    assert(ClampReasoningEffort(-99) == ReasoningEffortLevel::Off);
    assert(ClampReasoningEffort(2) == ReasoningEffortLevel::Medium);
    assert(ClampReasoningEffort(99) == ReasoningEffortLevel::XHigh);

    assert(ComputeEffectiveThinkingBudget(16384, 0, ReasoningEffortLevel::Off) == 0);
    assert(ComputeEffectiveThinkingBudget(16384, 0, ReasoningEffortLevel::Low) == 1024);
    assert(ComputeEffectiveThinkingBudget(16384, 0, ReasoningEffortLevel::Medium) == 2048);
    assert(ComputeEffectiveThinkingBudget(16384, 0, ReasoningEffortLevel::High) == 3072);
    assert(ComputeEffectiveThinkingBudget(16384, 0, ReasoningEffortLevel::XHigh) == 4096);
    assert(ComputeEffectiveThinkingBudget(32768, 2048, ReasoningEffortLevel::XHigh) == 2048);
    assert(ComputeEffectiveThinkingBudget(8192, 99999, ReasoningEffortLevel::XHigh) == 6144);
    for (int maxNew : {128, 512, 2048, 8192, 16384, 32768, 65536}) {
        for (int req : {0, 100, 2048, 20000, 100000}) {
            for (auto lvl : {ReasoningEffortLevel::Low, ReasoningEffortLevel::Medium, ReasoningEffortLevel::High, ReasoningEffortLevel::XHigh}) {
                const int b = ComputeEffectiveThinkingBudget(maxNew, req, lvl);
                assert(b >= 64 && b < maxNew);
            }
        }
    }

    const std::string badUtf8[] = {
        std::string("\xC0\xAF", 2),
        std::string("\xE0\x80\xAF", 3),
        std::string("\xED\xA0\x80", 3),
        std::string("\xF0\x80\x80\x80", 4),
        std::string("\xF4\x90\x80\x80", 4),
    };
    for (const auto& b : badUtf8) {
        const int len = Utf8LeadLength(static_cast<unsigned char>(b[0]));
        assert(len == 0 || !ValidUtf8Sequence(b, 0, len, false));
    }
    const std::string rocket("\xF0\x9F\x9A\x80", 4);
    assert(Utf8LeadLength(static_cast<unsigned char>(rocket[0])) == 4);
    assert(ValidUtf8Sequence(rocket.substr(0, 1), 0, 4, true));
    assert(ValidUtf8Sequence(rocket.substr(0, 2), 0, 4, true));
    assert(ValidUtf8Sequence(rocket.substr(0, 3), 0, 4, true));
    assert(ValidUtf8Sequence(rocket, 0, 4, false));

    // CE-14b: ValidUtf8Sequence out-of-bounds offset and invalid length never UB/underflow
    assert(!ValidUtf8Sequence("", 0, 1, false));
    assert(!ValidUtf8Sequence("abc", 3, 1, false));
    assert(!ValidUtf8Sequence("abc", 99, 2, true));
    assert(!ValidUtf8Sequence("abc", 0, 0, false));
    assert(!ValidUtf8Sequence("abc", 0, 5, false));

    // O(1) PromptNgramIndex soundness & equivalence check (5,000 randomized histories)
    {
        PromptNgramIndex idx;
        for (int iter = 0; iter < 5000; ++iter) {
            const size_t len = 1 + (rng() % 80);
            std::vector<int32_t> hist(len);
            for (int32_t& t : hist) t = static_cast<int32_t>(rng() % 8);
            const int32_t nextTok = static_cast<int32_t>(rng() % 8);
            const int maxD = 1 + static_cast<int>(rng() % 6);
            idx.Reset();
            const auto dFast = idx.LookupWithNext(hist, nextTok, maxD, 3);
            assert(static_cast<int>(dFast.size()) <= maxD);
            if (!dFast.empty()) {
                std::vector<int32_t> full = hist;
                full.push_back(nextTok);
                const size_t suf = full.size() - 3;
                bool witnessed = false;
                for (size_t i = 0; i < suf; ++i) {
                    if (full[i] == full[suf] && full[i + 1] == full[suf + 1] && full[i + 2] == full[suf + 2]) {
                        bool ok = true;
                        for (size_t j = 0; j < dFast.size(); ++j) {
                            if (i + 3 + j >= full.size() || full[i + 3 + j] != dFast[j]) { ok = false; break; }
                        }
                        if (ok) { witnessed = true; break; }
                    }
                }
                assert(witnessed);
            }
        }
    }
    // Huge-finite float check for SelectMtpDraftCandidate (no sum overflow & no FP32 `top1 - 16 == top1` tie bypass)
    {
        std::vector<float> huge(64, 1.0e35f);
        huge[7] = 1.0e35f + 1.0e34f;
        const auto d = SelectMtpDraftCandidate(huge.data(), static_cast<int32_t>(huge.size()), 0.5f);
        assert(d.accepted && d.tokenId == 7);
        // Audit regression: tied large logits {1e9f, 1e9f} have true softmax prob = 0.5 (MUST reject at minProb=0.6)
        const float tied1e9[2] = {1.0e9f, 1.0e9f};
        assert(!SelectMtpDraftCandidate(tied1e9, 2, 0.6f).accepted);
        const auto tiedOk = SelectMtpDraftCandidate(tied1e9, 2, 0.4f);
        assert(tiedOk.accepted && std::fabs(tiedOk.prob - 0.5f) < 1e-4f);
        const float tied1e35[2] = {1.0e35f, 1.0e35f};
        assert(!SelectMtpDraftCandidate(tied1e35, 2, 0.6f).accepted);
    }
    // Audit regression: PromptNgramIndex with n > 8 (n = 12) must remain sound and exact
    {
        PromptNgramIndex idx;
        std::vector<int32_t> hist = {1,2,3,4,5,6,7,8,9,10,11,12, 99, 100, 1,2,3,4,5,6,7,8,9,10,11};
        const auto d = idx.LookupWithNext(hist, 12, 2, 12);
        assert(d.size() == 2 && d[0] == 99 && d[1] == 100);
        // Mismatch at index 9 (beyond 8) MUST NOT produce a false match!
        std::vector<int32_t> histBad = {1,2,3,4,5,6,7,8,77,10,11,12, 99, 100, 1,2,3,4,5,6,7,8,9,10,11};
        idx.Reset();
        assert(idx.LookupWithNext(histBad, 12, 2, 12).empty());
    }
    // CE-19 / INV-1c: EstimateKvCacheBytes must NEVER wrap to 0 on saturation (bypassing ShouldOffloadKqvToHexagon)
    {
        for (int kvMode = 0; kvMode <= 2; ++kvMode) {
            const uint64_t sat = EstimateKvCacheBytes(INT32_MAX, INT32_MAX, INT32_MAX, INT32_MAX, INT32_MAX, kvMode);
            assert(sat > kHexagonSessionVmemSafeBytes * kMaxHexagonSessions);
            assert(!ShouldOffloadKqvToHexagon(4096, true, sat, 4, 0, 0));
        }
    }

    // CE-18 / INV-1b real-hardware counterexample (Snapdragon 8 Gen 3 HTP v75):
    // Qwen3-0.6B dense FP16 KV @ 40960 ctx = 4480 MiB on 1x HTP0 > 3000 MiB safe IOVA -> MUST keep KV on host RAM!
    {
        const uint64_t qwen3Kv = EstimateKvCacheBytes(28, 8, 128, 128, 40960, 0);
        assert(qwen3Kv == 4480ULL * kMiB);
        assert(!ShouldOffloadKqvToHexagon(40960, true, qwen3Kv, 1, 407ULL * kMiB, 400ULL * kMiB));
        // At 4096 ctx (448 MiB KV), Qwen3-0.6B comfortably fits inside HTP0 safe IOVA.
        const uint64_t qwen3Kv4k = EstimateKvCacheBytes(28, 8, 128, 128, 4096, 0);
        assert(qwen3Kv4k == 448ULL * kMiB);
        assert(ShouldOffloadKqvToHexagon(4096, true, qwen3Kv4k, 1, 407ULL * kMiB, 400ULL * kMiB));
        // Qwen4-35B-A3B hybrid (10 full-attn layers, Q8_0 @ 65536 across 4x HTP sessions = 170 MiB/session) MUST still offload KV.
        const uint64_t qwen4Kv64k = EstimateKvCacheBytes(10, 2, 256, 256, 65536, 1);
        assert(qwen4Kv64k == 680ULL * kMiB);
        assert(ShouldOffloadKqvToHexagon(65536, true, qwen4Kv64k, 4, 10444ULL * kMiB, kHexagonComputeUbatch64Bytes));
        // 10,000 randomized KV-IOVA invariant checks
        for (int iter = 0; iter < 10000; ++iter) {
            const int32_t ctx = 512 + static_cast<int32_t>(rng() % 131072);
            const size_t sess = 1 + (rng() % 4);
            const uint64_t w = (rng() % (16ULL * 1024ULL)) * kMiB;
            const uint64_t comp = (rng() % 2 == 0) ? (400ULL * kMiB) : kHexagonComputeUbatch64Bytes;
            const uint64_t kv = EstimateKvCacheBytes(1 + static_cast<int32_t>(rng() % 64), 1 + static_cast<int32_t>(rng() % 16), 128, 128, ctx, static_cast<int>(rng() % 3));
            if (ShouldOffloadKqvToHexagon(ctx, true, kv, sess, w, comp)) {
                assert(ctx <= 65536);
                const uint64_t wPer = (w + sess - 1) / sess;
                const uint64_t kvPer = (kv + sess - 1) / sess;
                assert(wPer + comp + std::max(kvPer, kHexagonOverheadBytes) <= kHexagonSessionVmemSafeBytes);
            }
        }
    }

    std::printf("[PASS] Prompt N-gram O(1) index + Qwen4 template balance + UTF-8 + huge-float + CE-18 KV-IOVA proofs\n");
}

int main() {
    ProveSplitGgufInvariants();
    ProveHexagonIovaInvariants();
    ProveMtpSpeculativeInvariants();
    ProvePromptNgramAndQwen4AndUtf8Invariants();
    std::printf("ALL C++ FORMAL INVARIANTS & PROPERTY TESTS PASSED!\n");
    return 0;
}
