#include <bako/LlamaRuntimePlan.h>

#include <chrono>
#include <cstdio>
#include <random>
#include <vector>

using Clock = std::chrono::steady_clock;

int main() {
    std::mt19937 rng(0xBA40C0DEu);

    // 1. Prompt-Lookup N-gram drafting over 1,000 decode steps on a 65,536-token context
    //    (old path copied kvTokens + scanned linearly; new path uses zero-copy O(1) PromptNgramIndex)
    std::vector<int32_t> history(65536);
    for (size_t i = 0; i < history.size(); ++i) {
        history[i] = static_cast<int32_t>(rng() % 32000);
    }
    for (int k = 0; k < 16; ++k) history[65000 + k] = 1000 + k;

    std::vector<int32_t> histOld = history;
    size_t oldHits = 0;
    auto t0a = Clock::now();
    for (int step = 0; step < 1000; ++step) {
        int32_t curTok = (step % 5 == 0) ? (1000 + (step % 16)) : static_cast<int32_t>(rng() % 32000);
        std::vector<int32_t> probe = histOld;
        probe.push_back(curTok);
        auto d = omni::plan::LookupPromptNgramDraft(probe, 4, 3);
        oldHits += d.size();
        histOld.push_back(curTok);
    }
    double oldNgramMs = std::chrono::duration<double, std::milli>(Clock::now() - t0a).count();

    std::vector<int32_t> histNew = history;
    omni::plan::PromptNgramIndex idx;
    size_t newHits = 0;
    auto t0b = Clock::now();
    for (int step = 0; step < 1000; ++step) {
        int32_t curTok = (step % 5 == 0) ? (1000 + (step % 16)) : static_cast<int32_t>(rng() % 32000);
        auto d = idx.LookupWithNext(histNew, curTok, 4, 3);
        newHits += d.size();
        histNew.push_back(curTok);
    }
    double newNgramMs = std::chrono::duration<double, std::milli>(Clock::now() - t0b).count();

    // 2. SelectMtpDraftCandidate across 200 steps on Qwen4 151,936-vocab logits
    constexpr int32_t kVocab = 151936;
    std::vector<float> logits(kVocab);
    std::uniform_real_distribution<float> dist(-10.0f, 2.0f);
    for (int32_t v = 0; v < kVocab; ++v) logits[v] = dist(rng);

    int accepted = 0;
    auto t1 = Clock::now();
    for (int step = 0; step < 200; ++step) {
        logits[(step * 97) % kVocab] = (step % 2 == 0) ? 16.0f : 3.0f;
        auto res = omni::plan::SelectMtpDraftCandidate(logits.data(), kVocab, 0.72f);
        if (res.accepted) ++accepted;
        logits[(step * 97) % kVocab] = 0.0f;
    }
    double mtpMs = std::chrono::duration<double, std::milli>(Clock::now() - t1).count();

    std::printf("CPP_BENCH_RESULT | ngram_64k_1k_old=%.3f ms (hits=%zu) | ngram_64k_1k_new=%.3f ms (hits=%zu, speedup=%.1fx) | mtp_200x152k=%.3f ms (acc=%d)\n",
                oldNgramMs, oldHits, newNgramMs, newHits, oldNgramMs / std::max(newNgramMs, 1e-6), mtpMs, accepted);
    return 0;
}
