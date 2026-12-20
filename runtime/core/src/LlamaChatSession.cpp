#include <bako/CoreLog.h>
#include <bako/LlamaChatSession.h>
#include <bako/LlamaRuntimePlan.h>

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "gguf.h"
#include "llama.h"
#if defined(OMNI_LLAMA_HAS_HEXAGON)
#include "ggml-hexagon.h"
#endif
#if defined(OMNI_LLAMA_HAS_MTMD)
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#if defined(__ANDROID__)
#include <dlfcn.h>
#include <sys/system_properties.h>
#include <unistd.h>
#elif defined(__APPLE__)
#include <sys/sysctl.h>
#endif

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <filesystem>
#include <fstream>
#include <limits>
#include <mutex>
#include <sstream>
#include <thread>

namespace omni {
namespace {
using namespace omni::plan;
// Formal compile-time proof that LlamaRuntimePlan.h's Hexagon type table matches ggml_type exactly.
static_assert(IsHexagonNativeTypeCode(GGML_TYPE_F32) && IsHexagonNativeTypeCode(GGML_TYPE_F16) && IsHexagonNativeTypeCode(GGML_TYPE_BF16) && IsHexagonNativeTypeCode(GGML_TYPE_Q4_0) &&
    IsHexagonNativeTypeCode(GGML_TYPE_Q4_1) && IsHexagonNativeTypeCode(GGML_TYPE_Q5_0) && IsHexagonNativeTypeCode(GGML_TYPE_Q5_1) && IsHexagonNativeTypeCode(GGML_TYPE_Q8_0) &&
    IsHexagonNativeTypeCode(GGML_TYPE_Q2_K) && IsHexagonNativeTypeCode(GGML_TYPE_Q3_K) && IsHexagonNativeTypeCode(GGML_TYPE_Q4_K) && IsHexagonNativeTypeCode(GGML_TYPE_Q5_K) &&
    IsHexagonNativeTypeCode(GGML_TYPE_Q6_K) && IsHexagonNativeTypeCode(GGML_TYPE_IQ2_XXS) && IsHexagonNativeTypeCode(GGML_TYPE_IQ4_NL) && IsHexagonNativeTypeCode(GGML_TYPE_MXFP4) &&
    IsHexagonNativeTypeCode(GGML_TYPE_NVFP4) && IsHexagonNativeTypeCode(GGML_TYPE_Q1_0) && IsHexagonNativeTypeCode(GGML_TYPE_Q2_0) && !IsHexagonNativeTypeCode(GGML_TYPE_IQ2_XS) &&
    !IsHexagonNativeTypeCode(GGML_TYPE_IQ2_S) && !IsHexagonNativeTypeCode(GGML_TYPE_IQ3_XXS) && !IsHexagonNativeTypeCode(GGML_TYPE_IQ1_S) && !IsHexagonNativeTypeCode(GGML_TYPE_IQ4_XS),
    "IsHexagonNativeTypeCode must stay in exact bijection with ggml_type / ggml-hexagon");
constexpr char kLogTag[] = "OmniLlamaChat";
constexpr char kReplacement[] = "\xEF\xBF\xBD";
constexpr int32_t kDefaultBatchSize = 512;
constexpr int32_t kCompactBatchSize = 256;
std::mutex gLastErrorMutex;
std::string gLastNativeError;
std::mutex gKvCacheDirMutex;
std::string gKvCacheDir;
std::mutex gProcessEnvMutex;
void ClearLastNativeError() {
    std::lock_guard<std::mutex> lock(gLastErrorMutex);
    gLastNativeError.clear();
}
std::string TakeLastNativeError() {
    std::lock_guard<std::mutex> lock(gLastErrorMutex);
    std::string out = gLastNativeError;
    while (!out.empty() && (out.back() == '\n' || out.back() == '\r' || out.back() == ' ')) out.pop_back();
    return out.size() > 220 ? out.substr(out.size() - 220) : out;
}
void LlamaCoreLog(ggml_log_level level, const char* text, void*) {
    if (text == nullptr || text[0] == '\0') return;
    if (level == GGML_LOG_LEVEL_ERROR) {
        BAKO_LOGE(kLogTag, "%s", text);
        std::string line(text);
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) line.pop_back();
        if (!line.empty()) {
            std::lock_guard<std::mutex> lock(gLastErrorMutex);
            gLastNativeError = std::move(line);
        }
    } else if (level == GGML_LOG_LEVEL_WARN) {
        BAKO_LOGW(kLogTag, "%s", text);
    } else if (level == GGML_LOG_LEVEL_INFO) {
        static constexpr const char* kKeys[] = {
            "ggml_metal", "ggml_opencl", "ggml_vulkan", "ggml_hexagon", "ggml-hex",
            "kleidiai", "lazy", "nextn", "mtp", "offloaded", "buffer size"
        };
        for (const char* k : kKeys) {
            if (std::strstr(text, k) != nullptr) {
                BAKO_LOGI(kLogTag, "%s", text);
                return;
            }
        }
    }
}
bool IsPreV75HexagonSoc() {
#if defined(__ANDROID__)
    char soc[PROP_VALUE_MAX] = {};
    if (__system_property_get("ro.soc.model", soc) > 0) {
        return ContainsCaseInsensitive(soc, "SM8250") || ContainsCaseInsensitive(soc, "SM8350") ||
               ContainsCaseInsensitive(soc, "SM8450") || ContainsCaseInsensitive(soc, "SM8475") ||
               ContainsCaseInsensitive(soc, "SM8550") || ContainsCaseInsensitive(soc, "SM8635") ||
               ContainsCaseInsensitive(soc, "SM7675") || ContainsCaseInsensitive(soc, "SM7635") ||
               ContainsCaseInsensitive(soc, "SM7550") || ContainsCaseInsensitive(soc, "SM7475");
    }
#endif
    return false;
}
std::string DeviceDisplayLabel(ggml_backend_dev_t dev, const char* fallback) {
    if (dev == nullptr) return fallback;
    if (const char* d = ggml_backend_dev_description(dev); d && d[0]) return d;
    if (const char* n = ggml_backend_dev_name(dev); n && n[0]) return n;
    return fallback;
}
struct PerfCoreTopology {
    bool cpumask[GGML_MAX_N_THREADS] = {};
    int perfCoreCount = 0;
    bool hasHeterogeneousMask = false;
};
PerfCoreTopology DetectPerfCoreTopology() {
    PerfCoreTopology topo;
#if defined(__ANDROID__) || defined(__linux__)
    std::vector<std::pair<int, long>> freqs;
    for (int cpu = 0; cpu < 16 && cpu < GGML_MAX_N_THREADS; ++cpu) {
        std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq");
        long khz = 0;
        if (f >> khz && khz > 0) freqs.emplace_back(cpu, khz);
    }
    if (freqs.size() >= 6) {
        long minFreq = freqs.front().second, maxFreq = freqs.front().second;
        for (auto [_, khz] : freqs) { minFreq = std::min(minFreq, khz); maxFreq = std::max(maxFreq, khz); }
        if (maxFreq > minFreq) {
            int fast = 0;
            for (auto [cpu, khz] : freqs) { if (khz > minFreq) { topo.cpumask[cpu] = true; ++fast; } }
            if (fast >= 4) { topo.perfCoreCount = fast; topo.hasHeterogeneousMask = true; return topo; }
        }
    }
#elif defined(__APPLE__)
    int32_t perfCores = 0;
    size_t perfSize = sizeof(perfCores);
    if (sysctlbyname("hw.perflevel0.physicalcpu", &perfCores, &perfSize, nullptr, 0) == 0 && perfCores > 0) { topo.perfCoreCount = std::clamp(static_cast<int>(perfCores), 2, 16); return topo; }
#endif
    const unsigned int hw = std::thread::hardware_concurrency();
    topo.perfCoreCount = hw >= 8 ? 6 : (hw >= 4 ? 4 : std::max(2u, hw)); return topo;
}
struct ModelPreloadInfo {
    uint64_t totalBytes = 0;
    uint64_t activeTrunkBytes = 0;
    uint64_t hexagonSupportedBytes = 0;
    uint64_t outputWeightBytes = 0;
    int32_t blockCount = 0;
    int32_t expertCount = 0;
    int32_t headDimK = 0;
    int32_t headDimV = 0;
    int32_t fullAttnInterval = 0;
    int32_t slidingWindow = 0;
    int32_t swaLayerCount = 0;
    int32_t nonSwaLayerCount = 0;
    bool hasLazyPleShard = false;
    std::string arch;
};
int32_t ReadGgufIntMeta(const gguf_context* ctx, const char* key) {
    if (!ctx || !key) return 0;
    const int64_t id = gguf_find_key(ctx, key);
    if (id < 0) return 0;
    auto clampPos = [](int64_t v) -> int32_t { return (v > 0 && v <= std::numeric_limits<int32_t>::max()) ? static_cast<int32_t>(v) : 0; };
    switch (gguf_get_kv_type(ctx, id)) {
        case GGUF_TYPE_UINT32: return clampPos(static_cast<int64_t>(gguf_get_val_u32(ctx, id)));
        case GGUF_TYPE_INT32:  return clampPos(static_cast<int64_t>(gguf_get_val_i32(ctx, id)));
        case GGUF_TYPE_UINT64: return clampPos(static_cast<int64_t>(std::min<uint64_t>(gguf_get_val_u64(ctx, id), INT32_MAX)));
        case GGUF_TYPE_INT64:  return clampPos(gguf_get_val_i64(ctx, id));
        case GGUF_TYPE_UINT16: return static_cast<int32_t>(gguf_get_val_u16(ctx, id));
        case GGUF_TYPE_INT16:  return std::max<int32_t>(0, gguf_get_val_i16(ctx, id));
        default: return 0;
    }
}
bool IsOutputWeightTensorName(const char* name) {
    return name != nullptr && (std::strcmp(name, "output.weight") == 0 || std::strcmp(name, "output.bias") == 0 ||
        std::strcmp(name, "output_norm.weight") == 0 || std::strcmp(name, "output_norm.bias") == 0 ||
        std::strcmp(name, "output_res_score.weight") == 0 || std::strncmp(name, "output_hc_", 10) == 0);
}
std::pair<uint64_t, uint64_t> SumHexagonSupportedBytes(const gguf_context* ctx) {
    if (!ctx) return {0, 0};
    uint64_t sum = 0;
    uint64_t outSum = 0;
    for (int64_t i = 0, n = gguf_get_n_tensors(ctx); i < n; ++i) {
        const char* name = gguf_get_tensor_name(ctx, i);
        if (!name || std::strcmp(name, "per_layer_token_embd.weight") == 0 || std::strcmp(name, "token_embd.weight") == 0) continue;
        if (IsHexagonNativeTypeCode(static_cast<int>(gguf_get_tensor_type(ctx, i)))) {
            const uint64_t sz = static_cast<uint64_t>(gguf_get_tensor_size(ctx, i));
            sum += sz;
            if (IsOutputWeightTensorName(name)) outSum += sz;
        }
    }
    return {sum, outSum};
}
void ReadSlidingWindowCounts(const gguf_context* ctx, const std::string& arch, int32_t blockCount, int32_t& swaCount, int32_t& nonSwaCount) {
    swaCount = 0;
    nonSwaCount = 0;
    if (!ctx || blockCount <= 0) return;
    const std::string patKey = arch + ".attention.sliding_window_pattern";
    const int64_t id = gguf_find_key(ctx, patKey.c_str());
    if (id < 0 || gguf_get_kv_type(ctx, id) != GGUF_TYPE_ARRAY) return;
    const size_t n = gguf_get_arr_n(ctx, id);
    if (n == 0) return;
    const auto arrType = gguf_get_arr_type(ctx, id);
    const void* raw = gguf_get_arr_data(ctx, id);
    if (!raw) return;
    // Match llama-model-loader.cpp: no modulo wraparound; missing tail entries default to non-SWA (full attention).
    const int32_t check = static_cast<int32_t>(std::min<size_t>(n, static_cast<size_t>(blockCount)));
    for (int32_t i = 0; i < check; ++i) {
        bool isSwa = false;
        if (arrType == GGUF_TYPE_BOOL) isSwa = static_cast<const int8_t*>(raw)[i] != 0;
        else if (arrType == GGUF_TYPE_UINT32) isSwa = static_cast<const uint32_t*>(raw)[i] != 0;
        else if (arrType == GGUF_TYPE_INT32) isSwa = static_cast<const int32_t*>(raw)[i] != 0;
        else return;
        if (isSwa) ++swaCount;
        else ++nonSwaCount;
    }
    if (check < blockCount) nonSwaCount += (blockCount - check);
}
bool IsDedicatedLazyPleShard(const gguf_context* ctx) { return ctx != nullptr && gguf_get_n_tensors(ctx) == 1 && std::strcmp(gguf_get_tensor_name(ctx, 0), "per_layer_token_embd.weight") == 0; }
ModelPreloadInfo InspectModelPreloadInfo(const std::string& modelPath, std::error_code& ec) {
    ModelPreloadInfo info;
    auto inspectShard = [&](const std::string& path, bool readMeta) {
        std::error_code sEc;
        const auto sz = std::filesystem::file_size(path, sEc);
        if (sEc) return;
        info.totalBytes += sz;
        gguf_init_params params{/*no_alloc=*/true, /*ctx=*/nullptr};
        gguf_context* ctx = gguf_init_from_file(path.c_str(), params);
        if (!ctx) {
            info.activeTrunkBytes += sz;
            return;
        }
        if (readMeta) {
            const int64_t archKey = gguf_find_key(ctx, "general.architecture");
            if (archKey >= 0 && gguf_get_kv_type(ctx, archKey) == GGUF_TYPE_STRING) {
                if (const char* s = gguf_get_val_str(ctx, archKey)) {
                    info.arch = s; info.blockCount = ReadGgufIntMeta(ctx, (info.arch + ".block_count").c_str()); info.expertCount = ReadGgufIntMeta(ctx, (info.arch + ".expert_count").c_str());
                    info.headDimK = ReadGgufIntMeta(ctx, (info.arch + ".attention.key_length").c_str()); info.headDimV = ReadGgufIntMeta(ctx, (info.arch + ".attention.value_length").c_str());
                    info.fullAttnInterval = ReadGgufIntMeta(ctx, (info.arch + ".full_attention_interval").c_str());
                    info.slidingWindow = ReadGgufIntMeta(ctx, (info.arch + ".attention.sliding_window").c_str());
                    if (info.slidingWindow > 0) ReadSlidingWindowCounts(ctx, info.arch, info.blockCount, info.swaLayerCount, info.nonSwaLayerCount);
                }
            }
        }
        if (!readMeta && IsDedicatedLazyPleShard(ctx)) {
            info.hasLazyPleShard = true;
        } else {
            info.activeTrunkBytes += sz;
            const auto [hexSz, outSz] = SumHexagonSupportedBytes(ctx);
            info.hexagonSupportedBytes += hexSz;
            info.outputWeightBytes += outSz;
        }
        gguf_free(ctx);
    };
    const SplitGgufInfo split = ParseSplitGgufPath(modelPath);
    if (split.isSplit) {
        for (int i = 1; i <= split.totalShards; ++i) {
            char suffix[32];
            std::snprintf(suffix, sizeof(suffix), "-%05d-of-%05d", i, split.totalShards);
            inspectShard(split.prefix + suffix + split.ext, /*readMeta=*/i == 1);
        }
    } else {
        inspectShard(modelPath, /*readMeta=*/true);
        if (info.totalBytes == 0) info.totalBytes = std::filesystem::file_size(modelPath, ec);
    }
    if (info.activeTrunkBytes == 0) info.activeTrunkBytes = info.totalBytes;
    if (info.hexagonSupportedBytes == 0) info.hexagonSupportedBytes = info.activeTrunkBytes;
    return info;
}
bool ProbeHexagonFastRpcAvailable() {
#if defined(__ANDROID__)
    static std::once_flag once;
    static bool available = false;
    std::call_once(once, [] {
        const bool devAccessible = access("/dev/adsprpc-smd", R_OK | W_OK) == 0 || access("/dev/adsprpc-smd-secure", R_OK | W_OK) == 0 || access("/dev/fastrpc-cdsp", R_OK | W_OK) == 0;
        void* handle = dlopen("libcdsprpc.so", RTLD_LAZY | RTLD_LOCAL);
        if (!handle) handle = dlopen("/vendor/lib64/libcdsprpc.so", RTLD_LAZY | RTLD_LOCAL);
        if (handle) {
            dlclose(handle); available = true; BAKO_LOGI(kLogTag, "Hexagon FastRPC library detected (devAccessible=%d)", devAccessible ? 1 : 0);
        } else { available = devAccessible; }
    });
    return available;
#else
    return false;
#endif
}
std::vector<ggml_backend_dev_t> CollectBackendDevices(GgufBackendPref pref) {
    std::vector<ggml_backend_dev_t> devices;
    for (size_t i = 0, count = ggml_backend_dev_count(); i < count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!dev) continue;
        const char* name = ggml_backend_dev_name(dev);
        const char* desc = ggml_backend_dev_description(dev);
        const ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
        const char* regName = reg ? ggml_backend_reg_name(reg) : nullptr;
        const auto type = ggml_backend_dev_type(dev);
        const bool isGpu = (type == GGML_BACKEND_DEVICE_TYPE_GPU || type == GGML_BACKEND_DEVICE_TYPE_IGPU);
        if ((pref == GgufBackendPref::Metal && isGpu &&
             (StartsWithCaseInsensitive(name, "MTL") || ContainsCaseInsensitive(name, "Metal") ||
              ContainsCaseInsensitive(desc, "Metal") || StartsWithCaseInsensitive(regName, "Metal"))) ||
            (pref == GgufBackendPref::Vulkan && isGpu && (StartsWithCaseInsensitive(name, "Vulkan") || ContainsCaseInsensitive(desc, "Vulkan"))) ||
            (pref == GgufBackendPref::OpenCl && isGpu && (ContainsCaseInsensitive(name, "OpenCL") || ContainsCaseInsensitive(desc, "OpenCL"))) ||
            (pref == GgufBackendPref::HexagonNpu &&
             (StartsWithCaseInsensitive(name, "HTP") || ContainsCaseInsensitive(name, "Hexagon") ||
              ContainsCaseInsensitive(desc, "Hexagon")))) {
            devices.push_back(dev);
        }
    }
    return devices;
}
ggml_backend_dev_t FindBackendDevice(GgufBackendPref pref) {
    auto devices = CollectBackendDevices(pref);
    return devices.empty() ? nullptr : devices.front();
}
void EnsureLlamaRuntimeInitialized() {
    static std::once_flag once;
    std::call_once(once, [] {
#if defined(__ANDROID__)
        // Must be set before ggml_backend_hexagon_reg() runs ggml_hexagon_init(),
        // otherwise early ProbeBackends() callers lock opt_ndev to 1 (HTP0 only).
        {
            std::lock_guard<std::mutex> envLock(gProcessEnvMutex);
            setenv("GGML_HEXAGON_DEVICES", "4", 0);
        }
#endif
        llama_log_set(LlamaCoreLog, nullptr); ggml_backend_load_all();
#if defined(OMNI_LLAMA_HEXAGON_PREBUILT)
        try {
            if (ggml_backend_reg_t hexReg = ggml_backend_hexagon_reg()) { ggml_backend_register(hexReg); BAKO_LOGI(kLogTag, "Registered prebuilt Qualcomm Hexagon HTP backend"); }
        } catch (const std::exception& e) {
            BAKO_LOGW(kLogTag, "Hexagon backend registration failed: %s", e.what());
        } catch (...) {
            BAKO_LOGW(kLogTag, "Hexagon backend registration failed");
        }
#endif
    });
}
std::string BuildKvCachePath(const std::string& modelPath, int ctxTokens, int kvMode,
                             const std::string& convId, int reasoningEffort) {
    std::string dir;
    {
        std::lock_guard<std::mutex> lock(gKvCacheDirMutex);
        dir = gKvCacheDir;
    }
    if (dir.empty()) return {};
    const std::string keyInput = modelPath + "|" + std::to_string(ctxTokens) + "|" + std::to_string(kvMode) + "|" + convId + "|r" + std::to_string(reasoningEffort);
    uint64_t hash = 14695981039346656037ULL;
    for (unsigned char c : keyInput) hash = (hash ^ c) * 1099511628211ULL;
    char hex[17];
    std::snprintf(hex, sizeof(hex), "%016llx", static_cast<unsigned long long>(hash));
    return dir + "/" + hex + ".kv";
}
void PruneKvCacheDir(const std::string& dir, size_t maxFiles = 3, uint64_t maxTotalBytes = 384ULL * kMiB) {
    std::error_code ec;
    if (dir.empty() || !std::filesystem::is_directory(dir, ec)) return;
    struct Entry { std::filesystem::path path; std::filesystem::file_time_type mtime; uint64_t size; };
    std::vector<Entry> entries;
    uint64_t total = 0;
    for (const auto& de : std::filesystem::directory_iterator(dir, ec)) {
        if (!de.is_regular_file(ec) || de.path().extension() != ".kv") continue;
        const uint64_t sz = de.file_size(ec);
        entries.push_back({de.path(), de.last_write_time(ec), sz}); total += sz;
    }
    std::sort(entries.begin(), entries.end(), [](const Entry& a, const Entry& b) { return a.mtime > b.mtime; });
    while (entries.size() > maxFiles || (total > maxTotalBytes && entries.size() > 1)) {
        total = (total > entries.back().size) ? (total - entries.back().size) : 0;
        std::filesystem::remove(entries.back().path, ec);
        entries.pop_back();
    }
}
int64_t NowUs() { return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count(); }
template <typename Ptr, typename Fn>
void SafeRelease(Ptr*& slot, Fn&& deleter, const char* label) noexcept {
    if (Ptr* p = slot; p != nullptr) {
        slot = nullptr;
        try {
            deleter(p);
        } catch (const std::exception& e) {
            BAKO_LOGW(kLogTag, "%s suppressed: %s", label, e.what());
        } catch (...) {
            BAKO_LOGW(kLogTag, "%s unknown exception suppressed", label);
        }
    }
}
struct ScopedBatch {
    llama_batch batch;
    explicit ScopedBatch(int32_t n) : batch(llama_batch_init(n, 0, 1)) {}
    ~ScopedBatch() { llama_batch_free(batch); }
    ScopedBatch(const ScopedBatch&) = delete;
    ScopedBatch& operator=(const ScopedBatch&) = delete;
};
struct ScopedSampler {
    llama_sampler* sampler;
    explicit ScopedSampler(llama_sampler* s) : sampler(s) {}
    ~ScopedSampler() { if (sampler) llama_sampler_free(sampler); }
    ScopedSampler(const ScopedSampler&) = delete;
    ScopedSampler& operator=(const ScopedSampler&) = delete;
};
struct ScopedBatchExt {
    llama_batch_ext* ext;
    explicit ScopedBatchExt(llama_context* ctx) : ext(ctx ? llama_batch_ext_init(ctx) : nullptr) {}
    ~ScopedBatchExt() { if (ext) llama_batch_ext_free(ext); }
    ScopedBatchExt(const ScopedBatchExt&) = delete;
    ScopedBatchExt& operator=(const ScopedBatchExt&) = delete;
};
class Utf8Emitter {
public:
    explicit Utf8Emitter(std::function<bool(const std::string&)> cb) : callback_(std::move(cb)) {}
    bool Feed(const char* data, size_t size) {
        pending_.append(data, size);
        size_t offset = 0;
        while (offset < pending_.size()) {
            const int len = Utf8LeadLength(static_cast<unsigned char>(pending_[offset]));
            if (len == 0) {
                if (!Emit(kReplacement)) return false;
                ++offset;
                continue;
            }
            const bool incomplete = offset + static_cast<size_t>(len) > pending_.size();
            if (!ValidUtf8Sequence(pending_, offset, len, /*prefixOnly=*/incomplete)) {
                if (!Emit(kReplacement)) return false;
                ++offset;
                continue;
            }
            if (incomplete) break;
            if (!Emit(pending_.substr(offset, static_cast<size_t>(len)))) return false;
            offset += static_cast<size_t>(len);
        }
        pending_.erase(0, offset); return true;
    }
    bool Finish(bool discardIncomplete) {
        if (pending_.empty()) return true;
        pending_.clear(); return discardIncomplete || Emit(kReplacement);
    }
    const std::string& text() const { return text_; }
private:
    bool Emit(const std::string& piece) {
        if (piece.empty()) return true;
        text_ += piece; return !callback_ || callback_(piece);
    }
    std::string pending_, text_;
    std::function<bool(const std::string&)> callback_;
};
bool ShouldAddBos(const llama_vocab* vocab, const std::string& text) {
    if (!vocab || !llama_vocab_get_add_bos(vocab)) return false;
    const llama_token bos = llama_vocab_bos(vocab);
    if (bos < 0) return true;
    char bosBuf[64];
    const int n = llama_token_to_piece(vocab, bos, bosBuf, sizeof(bosBuf), 0, true);
    return !(n > 0 && text.size() >= static_cast<size_t>(n) && text.compare(0, static_cast<size_t>(n), bosBuf, static_cast<size_t>(n)) == 0);
}
int DropOldestTurn(LlamaChatMessages& history) {
    if (history.size() <= 2) return 0;
    const size_t count = (history.size() > 3 && history[1].first == "user" && history[2].first == "assistant") ? 2 : 1;
    history.erase(history.begin() + 1, history.begin() + 1 + count); return static_cast<int>(count);
}
bool IsInklingTemplate(const std::string& t) { return t.find("<|message_user|>") != std::string::npos && t.find("<|content_text|>") != std::string::npos; }
std::string FormatInklingMessages(const LlamaChatMessages& messages, ReasoningEffortLevel effort, const std::string& mediaMarker) {
    std::ostringstream out;
    bool effortEmitted = false;
    auto emitEffort = [&]() {
        out << "<|message_system|><|content_text|>Thinking effort level: "
            << InklingEffortString(effort) << "<|end_message|>";
        effortEmitted = true;
    };
    for (const auto& [role, content] : messages) {
        if (!effortEmitted && role != "system") emitEffort();
        if (role == "system") {
            out << "<|message_system|><|content_text|>" << content << "<|end_message|>";
        } else if (role == "assistant") {
            out << "<|message_model|><|content_text|>" << content << "<|end_message|><|content_model_end_sampling|>";
        } else {
            const std::string hdr = (role == "tool") ? "<|message_tool|>" : "<|message_user|>";
            if (!mediaMarker.empty() && content.find(mediaMarker) != std::string::npos) {
                for (size_t pos = 0; pos < content.size(); ) {
                    const size_t hit = content.find(mediaMarker, pos);
                    std::string seg = (hit == std::string::npos) ? content.substr(pos) : content.substr(pos, hit - pos);
                    while (!seg.empty() && (seg.front() == '\n' || seg.front() == '\r')) seg.erase(0, 1);
                    while (!seg.empty() && (seg.back() == '\n' || seg.back() == '\r')) seg.pop_back();
                    if (!seg.empty()) out << hdr << "<|content_text|>" << seg << "<|end_message|>";
                    if (hit == std::string::npos) break;
                    out << hdr << mediaMarker << "<|end_message|>";
                    pos = hit + mediaMarker.size();
                }
            } else { out << hdr << "<|content_text|>" << content << "<|end_message|>"; }
        }
    }
    if (!effortEmitted) emitEffort();
    out << "<|message_model|>";
    return out.str();
}
bool IsPaddleOcrTemplate(const std::string& t) {
    return t.find("<|begin_of_sentence|>") != std::string::npos && t.find("Assistant: ") != std::string::npos && t.find("<|IMAGE_PLACEHOLDER|>") != std::string::npos;
}
std::string FormatPaddleOcrMessages(const LlamaChatMessages& messages, const std::string& mediaMarker) {
    std::ostringstream out;
    out << "<|begin_of_sentence|>";
    for (const auto& [role, content] : messages) {
        if (role == "system") {
            if (!content.empty()) out << content << "\n";
        } else if (role == "user") {
            std::string body = content;
            if (!mediaMarker.empty()) {
                const std::string needle = mediaMarker + "\n";
                for (size_t p = 0; (p = body.find(needle, p)) != std::string::npos; p += mediaMarker.size()) { body.replace(p, needle.size(), mediaMarker); }
            }
            out << "User: " << body << "\n";
        } else { out << "Assistant: " << content << "</s>"; }
    }
    out << "Assistant: ";
    return out.str();
}
std::string FallbackFormatMessages(const LlamaChatMessages& messages, const std::string& tmplHint) {
    std::ostringstream out;
    if (tmplHint.find("<start_of_turn>") != std::string::npos) {
        std::string sysPrefix;
        for (const auto& [role, content] : messages) {
            if (role == "system") sysPrefix = content + "\n\n";
            else if (role == "user") { out << "<start_of_turn>user\n" << sysPrefix << content << "<end_of_turn>\n"; sysPrefix.clear(); }
            else out << "<start_of_turn>model\n" << content << "<end_of_turn>\n";
        }
        return out.str() + "<start_of_turn>model\n";
    }
    if (tmplHint.find("<|start_header_id|>") != std::string::npos) {
        out << "<|begin_of_text|>";
        for (const auto& [role, content] : messages) { out << "<|start_header_id|>" << role << "<|end_header_id|>\n\n" << content << "<|eot_id|>"; }
        return out.str() + "<|start_header_id|>assistant<|end_header_id|>\n\n";
    }
    for (const auto& [role, content] : messages) out << "<|im_start|>" << role << "\n" << content << "<|im_end|>\n";
    return out.str() + "<|im_start|>assistant\n";
}
} // namespace
struct LlamaChatSession::Impl {
    llama_model* model = nullptr;
    llama_context* context = nullptr;
    llama_context* mtpContext = nullptr;
    ggml_threadpool* decodeThreadpool = nullptr;
    ggml_threadpool* batchThreadpool = nullptr;
    const llama_vocab* vocab = nullptr;
#if defined(OMNI_LLAMA_HAS_MTMD)
    mtmd_context* mtmdCtx = nullptr;
    ggml_backend_t visionBackendKeepAlive = nullptr;
#endif
    std::atomic<bool> hasVision{false};
    std::atomic<int> contextTokens{4096};
    std::atomic<int> trainContextTokens{0};
    int kvQuantMode = 0;
    int32_t slidingWindow = 0;
    int32_t batchSize = kDefaultBatchSize;
    int32_t mtpEmbdDim = 0;
    bool mtpKvSynced = false;
    std::vector<float> mtpPendingH;
    std::string modelArch, loadedModelPath, activeBackendLabel = "CPU", conversationId;
    int reasoningEffort = 0;
    std::vector<llama_token> kvTokens;
    std::atomic<bool> cancelled{false};
    std::mutex executionMutex;
    ~Impl() noexcept { Clear(); }
    void Clear() noexcept {
#if defined(OMNI_LLAMA_HAS_MTMD)
        SafeRelease(mtmdCtx, mtmd_free, "mtmd_free"); SafeRelease(visionBackendKeepAlive, ggml_backend_free, "vision_backend_free");
#endif
        hasVision.store(false); SafeRelease(mtpContext, [](llama_context* c) { llama_detach_threadpool(c); llama_free(c); }, "mtp_free");
        SafeRelease(context, [](llama_context* c) { llama_detach_threadpool(c); llama_free(c); }, "llama_free");
        if (batchThreadpool == decodeThreadpool) batchThreadpool = nullptr;
        SafeRelease(batchThreadpool, ggml_threadpool_free, "batch_tp_free"); SafeRelease(decodeThreadpool, ggml_threadpool_free, "decode_tp_free");
        SafeRelease(model, llama_model_free, "model_free"); vocab = nullptr; mtpEmbdDim = 0; slidingWindow = 0; mtpKvSynced = false; mtpPendingH.clear(); modelArch.clear(); conversationId.clear(); kvTokens.clear();
    }
    bool IsInklingModel() const {
        const char* raw = model ? llama_model_chat_template(model, nullptr) : nullptr;
        return raw != nullptr && IsInklingTemplate(raw);
    }
    bool IsMuseGlimmerModel() const {
        if (modelArch == "muse-glimmer") return true;
        const char* raw = model ? llama_model_chat_template(model, nullptr) : nullptr;
        return raw != nullptr && IsMuseGlimmerTemplate(raw);
    }
    std::pair<std::string, bool> RenderPrompt(const LlamaChatMessages& messages, int rawEffort) const {
        const ReasoningEffortLevel effort = ClampReasoningEffort(rawEffort);
        const bool enableThinking = (effort != ReasoningEffortLevel::Off);
        if (modelArch == "qwen4exp") return FormatQwen4Prompt(messages, effort);
        const char* raw = llama_model_chat_template(model, nullptr);
        const std::string tmplHint = raw ? std::string(raw) : std::string();
        std::string mediaMarker;
#if defined(OMNI_LLAMA_HAS_MTMD)
        mediaMarker = mtmd_default_marker();
#endif
        if (modelArch == "muse-glimmer" || IsMuseGlimmerTemplate(tmplHint)) return FormatMuseGlimmerPrompt(messages, effort);
        if (IsInklingTemplate(tmplHint)) return {FormatInklingMessages(messages, effort, mediaMarker), false};
        if (IsPaddleOcrTemplate(tmplHint)) return {FormatPaddleOcrMessages(messages, mediaMarker), false};
        std::vector<llama_chat_message> chat;
        chat.reserve(messages.size());
        size_t totalChars = 256;
        for (const auto& [r, c] : messages) { chat.push_back({r.c_str(), c.c_str()}); totalChars += c.size() + 32; }
        std::vector<char> buf(totalChars * 2);
        int32_t needed = llama_chat_apply_template(raw, chat.data(), chat.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
        if (needed > static_cast<int32_t>(buf.size())) {
            buf.resize(static_cast<size_t>(needed) + 1); needed = llama_chat_apply_template(raw, chat.data(), chat.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
        }
        std::string rendered = (needed > 0 && needed <= static_cast<int32_t>(buf.size()))
            ? std::string(buf.data(), static_cast<size_t>(needed))
            : FallbackFormatMessages(messages, tmplHint);
        auto endsWith = [&](const std::string& s) { return rendered.size() >= s.size() && rendered.compare(rendered.size() - s.size(), s.size(), s) == 0; };
        const bool hasThink = tmplHint.find("<think>") != std::string::npos || tmplHint.find("enable_thinking") != std::string::npos;
        const bool endsThink = endsWith("<think>") || endsWith("<think>\n");
        bool opened = false;
        if (hasThink || endsThink) {
            if (!enableThinking) {
                if (endsWith("<think>")) rendered += "\n</think>\n\n";
                else if (endsWith("<think>\n")) rendered += "</think>\n\n";
                else if (rendered.rfind("<think>") == std::string::npos || rendered.rfind("</think>") != std::string::npos) { rendered += "<think>\n\n</think>\n\n"; }
            } else if (endsThink) {
                opened = true;
            }
        }
        return {std::move(rendered), opened};
    }
    std::vector<llama_token> Tokenize(const std::string& text) const {
        if (text.empty() || !vocab) return {};
        const bool addBos = ShouldAddBos(vocab, text);
        const int32_t len = static_cast<int32_t>(std::min<size_t>(text.size(), INT32_MAX));
        const int32_t count = llama_tokenize(vocab, text.data(), len, nullptr, 0, addBos, true);
        if (count >= 0) return {};
        std::vector<llama_token> tokens(static_cast<size_t>(-count));
        const int32_t written = llama_tokenize(vocab, text.data(), len, tokens.data(), -count, addBos, true);
        if (written < 0) return {};
        tokens.resize(static_cast<size_t>(written)); return tokens;
    }
    // Tokenizes a mid-generation control fragment (e.g. "\n</think>\n\n") without prepending BOS.
    std::vector<llama_token> TokenizeFragment(const std::string& text) const {
        if (text.empty() || !vocab) return {};
        const int32_t len = static_cast<int32_t>(std::min<size_t>(text.size(), INT32_MAX));
        const int32_t count = llama_tokenize(vocab, text.data(), len, nullptr, 0, /*add_special=*/false, /*parse_special=*/true);
        if (count >= 0) return {};
        std::vector<llama_token> tokens(static_cast<size_t>(-count));
        const int32_t written = llama_tokenize(vocab, text.data(), len, tokens.data(), -count, false, true);
        if (written < 0) return {};
        tokens.resize(static_cast<size_t>(written)); return tokens;
    }
    std::string TokenToPiece(llama_token tok, bool special = false) const {
        char stackBuf[128];
        int32_t n = llama_token_to_piece(vocab, tok, stackBuf, sizeof(stackBuf), 0, special);
        if (n >= 0) return std::string(stackBuf, static_cast<size_t>(n));
        std::string heapBuf(static_cast<size_t>(-n), '\0');
        n = llama_token_to_piece(vocab, tok, heapBuf.data(), static_cast<int32_t>(heapBuf.size()), 0, special); return (n < 0) ? std::string() : heapBuf.substr(0, static_cast<size_t>(n));
    }
    // Unified NextN/MTP batch executor used by both prefill sync and speculative draft steps.
    bool ProcessMtpTokens(llama_batch_ext* ext, const llama_token* tokens, const float* hStates,
                          size_t count, int32_t startPos, bool outputLogits) {
        if (!mtpContext || !ext || mtpEmbdDim <= 0 || count == 0) return false;
        const size_t dim = static_cast<size_t>(mtpEmbdDim);
        const size_t cap = std::max<size_t>(16u, llama_n_batch(mtpContext));
        for (size_t off = 0; off < count; ) {
            if (cancelled.load()) return false;
            const size_t chunk = std::min(cap, count - off);
            llama_batch_ext_clear(ext);
            for (size_t i = 0; i < chunk; ++i) {
                const int32_t idx = llama_batch_ext_add_token(ext, 0, tokens[off + i]);
                if (idx < 0) return false;
                const llama_pos p = static_cast<llama_pos>(startPos + static_cast<int32_t>(off + i));
                llama_batch_ext_set_pos(ext, idx, &p);
                if (!llama_batch_ext_set_embd_state(ext, idx, llama_embd{hStates + (off + i) * dim, 1, dim})) return false;
                llama_batch_ext_set_output_logits(ext, idx, outputLogits);
            }
            if (llama_process(mtpContext, LLAMA_PROCESS_TYPE_DECODE, ext) != 0) return false;
            off += chunk;
        }
        return true;
    }
    bool DecodeTokens(const llama_token* tokens, size_t count, int32_t startPos, std::string& error,
                      bool syncMtp = false, bool logitsAll = false) {
        try {
            const int32_t maxChunk = std::max<int32_t>(32, batchSize);
            ScopedBatch guard(maxChunk);
            ScopedBatchExt mtpExt(syncMtp ? mtpContext : nullptr);
            std::vector<float> mtpStates;
            for (size_t off = 0; off < count; ) {
                if (cancelled.load()) return false;
                const size_t chunk = std::min<size_t>(static_cast<size_t>(maxChunk), count - off);
                guard.batch.n_tokens = static_cast<int32_t>(chunk);
                for (size_t i = 0; i < chunk; ++i) {
                    guard.batch.token[i] = tokens[off + i]; guard.batch.pos[i] = startPos + static_cast<int32_t>(off + i); guard.batch.n_seq_id[i] = 1; guard.batch.seq_id[i][0] = 0;
                    guard.batch.logits[i] = (logitsAll || (off + i == count - 1)) ? 1 : 0;
                }
                const int status = llama_decode(context, guard.batch);
                if (cancelled.load()) return false;
                if (status != 0) {
                    const std::string detail = TakeLastNativeError();
                    error = "GGUF 推理前向计算失败（状态码 " + std::to_string(status) + "）" + (detail.empty() ? "" : ("：" + detail)); return false;
                }
                if (syncMtp && mtpContext && mtpEmbdDim > 0 && mtpKvSynced) {
                    const float* hBase = llama_get_embeddings_nextn(context);
                    if (hBase) {
                        const size_t dim = static_cast<size_t>(mtpEmbdDim);
                        if (mtpPendingH.size() != dim) mtpPendingH.assign(dim, 0.0f);
                        mtpStates.resize(chunk * dim);
                        std::memcpy(mtpStates.data(), mtpPendingH.data(), dim * sizeof(float));
                        if (chunk > 1) std::memcpy(mtpStates.data() + dim, hBase, (chunk - 1) * dim * sizeof(float));
                        if (ProcessMtpTokens(mtpExt.ext, tokens + off, mtpStates.data(), chunk,
                                             startPos + static_cast<int32_t>(off), /*outputLogits=*/false)) {
                            std::memcpy(mtpPendingH.data(), hBase + (chunk - 1) * dim, dim * sizeof(float));
                        } else { mtpKvSynced = false; }
                    } else { mtpKvSynced = false; }
                }
                off += chunk;
            }
            return true;
        } catch (const std::exception& e) {
            error = std::string("GGUF 后端计算异常：") + e.what(); return false;
        } catch (...) {
            error = "GGUF 后端发生未知计算异常"; return false;
        }
    }
};
void LlamaChatSession::SetKernelCacheDir(const std::string& cacheDir) {
    if (cacheDir.empty()) return;
    std::error_code ec;
    std::filesystem::create_directories(cacheDir, ec);
#if !defined(_WIN32)
    std::lock_guard<std::mutex> envLock(gProcessEnvMutex);
    setenv("GGML_OPENCL_KERNEL_CACHE_DIR", cacheDir.c_str(), 1);
#endif
}
void LlamaChatSession::SetKvCacheDir(const std::string& cacheDir) {
    if (cacheDir.empty()) return;
    std::error_code ec;
    std::filesystem::create_directories(cacheDir, ec);
    std::lock_guard<std::mutex> lock(gKvCacheDirMutex);
    gKvCacheDir = cacheDir;
}
void LlamaChatSession::ConfigureHexagon(const std::string& skelDir, const std::string& powerMode) {
#if defined(__ANDROID__)
    if (!skelDir.empty()) {
        std::error_code ec;
        std::filesystem::create_directories(skelDir, ec);
    }
    std::lock_guard<std::mutex> envLock(gProcessEnvMutex);
    if (!skelDir.empty()) {
        setenv("GGML_HEXAGON_LIBHTP_DIR", skelDir.c_str(), 1);
        const std::string dspPath = skelDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp";
        setenv("ADSP_LIBRARY_PATH", dspPath.c_str(), 1); setenv("CDSP_LIBRARY_PATH", dspPath.c_str(), 1); setenv("DSP_LIBRARY_PATH", dspPath.c_str(), 1);
    }
    if (!powerMode.empty()) setenv("GGML_HEXAGON_POWER_MODE", powerMode.c_str(), 1);
    setenv("GGML_HEXAGON_DEVICES", "4", 0);
#else
    (void)skelDir;
    (void)powerMode;
#endif
}
BackendCapabilities LlamaChatSession::ProbeBackends() {
    BackendCapabilities caps;
#if defined(OMNI_LLAMA_HAS_KLEIDIAI)
    caps.hasKleidiAi = true;
#endif
#if defined(OMNI_LLAMA_HAS_HEXAGON)
    caps.hasHexagonCompiled = true;
#endif
    caps.recommendedThreads = std::clamp(DetectPerfCoreTopology().perfCoreCount, 4, 10); caps.hasHexagonFastRpc = ProbeHexagonFastRpcAvailable();
    try {
        EnsureLlamaRuntimeInitialized();
        if (auto mtl = FindBackendDevice(GgufBackendPref::Metal)) { caps.hasMetal = true; caps.metalName = DeviceDisplayLabel(mtl, "Apple Metal GPU"); }
        if (auto vk = FindBackendDevice(GgufBackendPref::Vulkan)) { caps.hasVulkan = true; caps.vulkanName = DeviceDisplayLabel(vk, "Vulkan GPU"); }
        if (auto cl = FindBackendDevice(GgufBackendPref::OpenCl)) { caps.hasOpenCl = true; caps.openClName = DeviceDisplayLabel(cl, "OpenCL GPU"); }
        caps.hasHexagonRuntime = FindBackendDevice(GgufBackendPref::HexagonNpu) != nullptr;
    } catch (...) {}
    return caps;
}
std::string LlamaChatSession::RuntimeGpuDeviceName() {
    const auto c = ProbeBackends();
    if (c.hasMetal) return c.metalName;
    if (c.hasVulkan) return c.vulkanName;
    if (c.hasOpenCl) return c.openClName;
    return std::string();
}
bool LlamaChatSession::HasRuntimeGpuDevice() {
    const auto c = ProbeBackends();
    return c.hasMetal || c.hasVulkan || c.hasOpenCl || c.hasHexagonRuntime;
}
LlamaChatSession::LlamaChatSession() : impl_(std::make_unique<Impl>()) {}
LlamaChatSession::~LlamaChatSession() {
    Cancel();
    std::lock_guard<std::mutex> lock(impl_->executionMutex);
    impl_->Clear();
}
bool LlamaChatSession::Load(const std::string& modelPath, int threadCount, int contextTokens, std::string& error,
                            int kvQuantMode, int backendPrefRaw, const std::string& mmprojPath) {
    std::lock_guard<std::mutex> lock(impl_->executionMutex);
    impl_->cancelled.store(false);
    error.clear();
    if (threadCount < 1 || threadCount > 16 || contextTokens < 512 || contextTokens > kMaxSupportedContextTokens) { error = "推理线程或上下文预算无效（支持 512–1048576 tokens）"; return false; }
    std::error_code ec;
    if (!std::filesystem::is_regular_file(modelPath, ec) || ec) { error = "GGUF 模型文件不存在"; return false; }
    try {
        ClearLastNativeError();
        impl_->Clear();
        EnsureLlamaRuntimeInitialized();
        const auto pref = (backendPrefRaw >= 0 && backendPrefRaw <= 6)
            ? static_cast<GgufBackendPref>(backendPrefRaw) : GgufBackendPref::Auto;
        const ModelPreloadInfo preload = InspectModelPreloadInfo(modelPath, ec);
        const SplitGgufInfo split = ParseSplitGgufPath(modelPath);
        auto modelParams = llama_model_default_params();
        std::vector<ggml_backend_dev_t> selectedDevs;
        std::vector<float> tensorSplits;
        std::vector<llama_model_tensor_buft_override> buftOverrides;
        ggml_backend_dev_t visionDev = nullptr;
        bool offloadActive = false;
        HexagonOffloadPlan hexPlan;
        std::string backendLabel =
#if defined(OMNI_LLAMA_HAS_KLEIDIAI)
            "CPU · KleidiAI";
#else
            "CPU";
#endif
        auto applyHexagonPlan = [&](const std::vector<ggml_backend_dev_t>& htpDevs, ggml_backend_dev_t openClDev, bool allowOverflow) {
            hexPlan = PlanHexagonOffload({
                htpDevs.size(), preload.activeTrunkBytes, preload.hexagonSupportedBytes,
                preload.blockCount, preload.expertCount, openClDev != nullptr, allowOverflow,
                preload.outputWeightBytes
            });
            if (!hexPlan.valid || hexPlan.neededSessions == 0) {
                BAKO_LOGW(kLogTag, "Hexagon plan refused unsafe offload (trunk=%.2f GiB, blocks=%d); falling back safely",
                    static_cast<double>(preload.activeTrunkBytes) / kGiB, preload.blockCount);
                if (allowOverflow && openClDev) {
                    selectedDevs = {openClDev, nullptr}; modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = -1; visionDev = openClDev; offloadActive = true;
                    backendLabel = "OpenCL + CPU · " + DeviceDisplayLabel(openClDev, "OpenCL");
                } else {
                    if (auto cpuDev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) { selectedDevs = {cpuDev, nullptr}; modelParams.devices = selectedDevs.data(); }
                    modelParams.n_gpu_layers = 0; offloadActive = false;
                }
                return;
            }
            for (size_t i = 0; i < hexPlan.neededSessions; ++i) selectedDevs.push_back(htpDevs[i]);
            if (hexPlan.spillDenseToOpenCl && openClDev) {
                selectedDevs.push_back(openClDev); tensorSplits.assign(llama_max_devices(), 0.0f);
                for (size_t i = 0; i < hexPlan.neededSessions; ++i) tensorSplits[i] = hexPlan.htpSplitWeight;
                tensorSplits[hexPlan.neededSessions] = hexPlan.openClSplitWeight; modelParams.tensor_split = tensorSplits.data(); modelParams.split_mode = LLAMA_SPLIT_MODE_LAYER;
            } else { modelParams.split_mode = (hexPlan.neededSessions > 1) ? LLAMA_SPLIT_MODE_LAYER : LLAMA_SPLIT_MODE_NONE; }
            selectedDevs.push_back(nullptr); modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = hexPlan.nGpuLayers; modelParams.no_host = hexPlan.noHost;
            offloadActive = true; visionDev = openClDev ? openClDev : htpDevs.front();
            const std::string layerTag = (hexPlan.nGpuLayers > 0 && preload.blockCount > 0)
                ? (" · " + std::to_string(hexPlan.nGpuLayers) + "/" + std::to_string(preload.blockCount) + "层") : "";
            backendLabel = openClDev
                ? ("三端协同 · HTP×" + std::to_string(hexPlan.neededSessions) + (hexPlan.spillDenseToOpenCl ? " + OpenCL" : " + OpenCL(视觉)") + " + CPU" + layerTag)
                : ("Hexagon HTP · " + DeviceDisplayLabel(htpDevs.front(), "Hexagon") + (hexPlan.neededSessions > 1 ? (" (" + std::to_string(hexPlan.neededSessions) + "×会话)") : "") + layerTag);
            BAKO_LOGI(kLogTag, "Hexagon plan: sessions=%zu ngl=%d batch=%d/%d hexBytes=%.2f GiB trunk=%.2f GiB pleLazy=%d",
                hexPlan.neededSessions, hexPlan.nGpuLayers, hexPlan.nBatch, hexPlan.nUbatch, static_cast<double>(preload.hexagonSupportedBytes) / kGiB,
                static_cast<double>(preload.activeTrunkBytes) / kGiB, preload.hasLazyPleShard ? 1 : 0);
        };
        auto applyMetalDevice = [&](ggml_backend_dev_t mtlDev) {
            selectedDevs = {mtlDev, nullptr}; modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = -1; visionDev = mtlDev; offloadActive = true;
            backendLabel = "Metal · " + DeviceDisplayLabel(mtlDev, "Apple Metal");
        };
        if (pref == GgufBackendPref::Metal) {
            if (auto mtlDev = FindBackendDevice(GgufBackendPref::Metal)) { applyMetalDevice(mtlDev); } else { error = "当前设备未检测到可用的 Apple Metal GPU 后端"; return false; }
        } else if (pref == GgufBackendPref::HeteroNpuGpuCpu) {
            auto htpDevs = CollectBackendDevices(GgufBackendPref::HexagonNpu);
            auto clDev = FindBackendDevice(GgufBackendPref::OpenCl);
            if (!htpDevs.empty()) {
                applyHexagonPlan(htpDevs, clDev, /*allowOverflow=*/true);
            } else if (clDev) {
                selectedDevs = {clDev, nullptr}; modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = -1; visionDev = clDev; offloadActive = true;
                backendLabel = "OpenCL + CPU · " + DeviceDisplayLabel(clDev, "OpenCL");
            } else { error = "当前设备未检测到可用的 Hexagon NPU 或 OpenCL GPU 后端"; return false; }
        } else if (pref == GgufBackendPref::Vulkan || pref == GgufBackendPref::OpenCl || pref == GgufBackendPref::HexagonNpu) {
            auto matched = CollectBackendDevices(pref);
            if (matched.empty()) {
                error = (pref == GgufBackendPref::HexagonNpu)
                    ? (ProbeHexagonFastRpcAvailable() ? "当前公开版未内嵌高通 Hexagon HTP 算子库（需 Hexagon SDK 实验构建）" : "当前设备未检测到高通 Hexagon HTP NPU")
                    : (pref == GgufBackendPref::Vulkan ? "当前设备未检测到可用的 Vulkan GPU 后端" : "当前设备未检测到可用的 OpenCL GPU 后端");
                return false;
            }
            if (pref == GgufBackendPref::HexagonNpu) {
                applyHexagonPlan(matched, nullptr, /*allowOverflow=*/false);
            } else {
                selectedDevs = {matched.front(), nullptr}; modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = -1; visionDev = matched.front(); offloadActive = true;
                const char* pfx = (pref == GgufBackendPref::Vulkan) ? "Vulkan" : "OpenCL";
                if (preload.activeTrunkBytes > 8ULL * kGiB) {
                    ggml_backend_buffer_type_t cpuBuft = ggml_backend_cpu_buffer_type();
                    buftOverrides = {{"per_layer_token_embd.*", cpuBuft}, {"\\.ffn_.*_exps\\.", cpuBuft}, {nullptr, nullptr}}; modelParams.tensor_buft_overrides = buftOverrides.data();
                    backendLabel = std::string(pfx) + " 混合 · " + DeviceDisplayLabel(matched.front(), pfx);
                } else { backendLabel = std::string(pfx) + " · " + DeviceDisplayLabel(matched.front(), pfx); }
            }
        } else {
#if defined(__APPLE__)
            if (pref == GgufBackendPref::Auto) { if (auto mtlDev = FindBackendDevice(GgufBackendPref::Metal)) { applyMetalDevice(mtlDev); } }
#elif defined(__ANDROID__)
            if (pref == GgufBackendPref::Auto) {
                auto htpDevs = CollectBackendDevices(GgufBackendPref::HexagonNpu);
                const bool hexCompatible = !htpDevs.empty() &&
                    preload.activeTrunkBytes > 0 &&
                    preload.hexagonSupportedBytes * 10ULL >= preload.activeTrunkBytes * 8ULL;
                if (hexCompatible) {
                    ggml_backend_dev_t clForVision = mmprojPath.empty() ? nullptr : FindBackendDevice(GgufBackendPref::OpenCl);
                    applyHexagonPlan(htpDevs, clForVision, /*allowOverflow=*/false);
                }
                if (!offloadActive) {
                    if (auto vkDev = FindBackendDevice(GgufBackendPref::Vulkan)) {
                        selectedDevs = {vkDev, nullptr}; modelParams.devices = selectedDevs.data(); modelParams.n_gpu_layers = -1; visionDev = vkDev; offloadActive = true;
                        if (preload.activeTrunkBytes > 8ULL * kGiB) {
                            ggml_backend_buffer_type_t cpuBuft = ggml_backend_cpu_buffer_type();
                            buftOverrides = {{"per_layer_token_embd.*", cpuBuft}, {"\\.ffn_.*_exps\\.", cpuBuft}, {nullptr, nullptr}}; modelParams.tensor_buft_overrides = buftOverrides.data();
                            backendLabel = "Vulkan 混合 · " + DeviceDisplayLabel(vkDev, "Vulkan");
                        } else { backendLabel = "Vulkan · " + DeviceDisplayLabel(vkDev, "Vulkan"); }
                    }
                }
            }
#endif
            if (!offloadActive) {
                if (auto cpuDev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) { selectedDevs = {cpuDev, nullptr}; modelParams.devices = selectedDevs.data(); }
                modelParams.n_gpu_layers = 0;
            }
        }
        modelParams.load_mode = LLAMA_LOAD_MODE_MMAP; modelParams.lazy_mode = split.isSplit ? LLAMA_LAZY_MODE_ON : LLAMA_LAZY_MODE_AUTO; modelParams.use_extra_bufts = true;
        modelParams.load_mtp = true; modelParams.progress_callback = [](float, void* d) { return !static_cast<std::atomic<bool>*>(d)->load(); };
        modelParams.progress_callback_user_data = &impl_->cancelled;
        impl_->model = llama_model_load_from_file(modelPath.c_str(), modelParams);
        if (!impl_->model) {
            if (impl_->cancelled.load()) error = "模型加载已取消";
            else {
                const std::string detail = TakeLastNativeError();
                error = "GGUF 模型加载失败" + (detail.empty() ? "，请检查模型文件完整性和可用内存" : ("：" + detail));
            }
            return false;
        }
        impl_->vocab = llama_model_get_vocab(impl_->model);
        if (!impl_->vocab) { error = "GGUF 词表无效"; impl_->Clear(); return false; }
        char archBuf[64] = {};
        const int32_t archLen = llama_model_meta_val_str(impl_->model, "general.architecture", archBuf, sizeof(archBuf));
        impl_->modelArch = (archLen > 0) ? std::string(archBuf, static_cast<size_t>(std::min<int32_t>(archLen, 63))) : "";
        const bool isQwen4 = (impl_->modelArch == "qwen4exp");
        const int32_t nMtpLayers = llama_model_n_layer_nextn(impl_->model);
        const int trainCtx = llama_model_n_ctx_train(impl_->model);
        impl_->trainContextTokens = trainCtx;
        int effectiveCtx = trainCtx > 0 ? std::min(contextTokens, std::max(512, trainCtx)) : contextTokens;
        const PerfCoreTopology topo = DetectPerfCoreTopology();
        const int decThreads = topo.hasHeterogeneousMask ? std::clamp(threadCount, 2, topo.perfCoreCount) : std::clamp(threadCount, 2, 8);
        const int batThreads = topo.hasHeterogeneousMask ? topo.perfCoreCount : std::clamp(std::max(threadCount, topo.perfCoreCount), 2, 8);
        const int prefKv = ResolvePreferredKvQuantMode(isQwen4, effectiveCtx, kvQuantMode);
        const int32_t initBatch = hexPlan.valid ? hexPlan.nBatch : kDefaultBatchSize;
        const int32_t initUbatch = ResolveUltraLongContextUbatch(effectiveCtx, hexPlan.valid ? hexPlan.nUbatch : initBatch, hexPlan.valid);
        const int32_t nLayer = std::max(0, llama_model_n_layer(impl_->model));
        const int32_t kvLayers = (preload.fullAttnInterval > 1 && nLayer > 0) ? ((nLayer + preload.fullAttnInterval - 1) / preload.fullAttnInterval) : nLayer;
        const int32_t nHead = std::max(1, llama_model_n_head(impl_->model));
        const int32_t nHeadKv = std::max(0, llama_model_n_head_kv(impl_->model));
        const int32_t defHeadDim = std::max(64, llama_model_n_embd(impl_->model) / nHead);
        const int32_t dimK = preload.headDimK > 0 ? preload.headDimK : defHeadDim;
        const int32_t dimV = preload.headDimV > 0 ? preload.headDimV : dimK;
        const uint64_t hexWeights = (preload.hexagonSupportedBytes > 0) ? preload.hexagonSupportedBytes : preload.activeTrunkBytes;
        const uint64_t hexCompute = (preload.activeTrunkBytes <= 3ULL * kGiB) ? (350ULL * kMiB) : (hexPlan.nUbatch >= 128 ? kHexagonComputeUbatch128Bytes : kHexagonComputeUbatch64Bytes);
        auto makeCtx = [&](int ctxLen, int kvMode, int32_t bat, int32_t ubat, bool isMtp) -> llama_context* {
            auto cp = llama_context_default_params();
            if (isMtp) cp.ctx_type = LLAMA_CONTEXT_TYPE_MTP;
            const int32_t safeUbat = std::max<int32_t>(4, ResolveUltraLongContextUbatch(ctxLen, ubat, hexPlan.valid));
            const int32_t safeBat = std::max(bat, safeUbat);
            cp.n_ctx = static_cast<uint32_t>(ctxLen); cp.n_batch = static_cast<uint32_t>(safeBat); cp.n_ubatch = static_cast<uint32_t>(safeUbat);
            cp.n_rs_seq = isMtp ? 0u : (ShouldEnableMtpForContext(ctxLen, nMtpLayers) ? 6u : 2u); cp.n_threads = decThreads; cp.n_threads_batch = batThreads;
            cp.swa_full = false; // Bound SWA layers to their sliding window so 1M ctx never wastes 10+ GiB on windowed layers.
            cp.flash_attn_type = (isQwen4 || hexPlan.valid) ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_AUTO;
            if (kvMode == 1) { cp.type_k = GGML_TYPE_Q8_0; cp.type_v = GGML_TYPE_Q8_0; } else if (kvMode == 2) { cp.type_k = GGML_TYPE_Q4_0; cp.type_v = GGML_TYPE_Q4_0; }
            const int64_t swaCells64 = static_cast<int64_t>(preload.slidingWindow) + static_cast<int64_t>(safeUbat) + 256LL;
            const int32_t swaCells = static_cast<int32_t>(std::min<int64_t>(ctxLen, std::max<int64_t>(0LL, swaCells64)));
            const uint64_t kvBytes = isMtp ? 0ULL
                : (preload.slidingWindow > 0 && preload.swaLayerCount > 0)
                    ? (EstimateKvCacheBytes(preload.nonSwaLayerCount, nHeadKv, dimK, dimV, ctxLen, kvMode) +
                       EstimateKvCacheBytes(preload.swaLayerCount, nHeadKv, dimK, dimV, swaCells, kvMode))
                    : EstimateKvCacheBytes(kvLayers, nHeadKv, dimK, dimV, ctxLen, kvMode);
            static const bool kPreV75Hexagon = IsPreV75HexagonSoc();
            cp.offload_kqv = offloadActive && ShouldOffloadKqvToHexagon(ctxLen, hexPlan.valid, kvBytes, hexPlan.neededSessions, hexWeights, hexCompute, kvMode, kPreV75Hexagon); cp.op_offload = offloadActive;
            cp.abort_callback = [](void* d) { return static_cast<std::atomic<bool>*>(d)->load(); };
            cp.abort_callback_data = &impl_->cancelled;
            return llama_init_from_model(impl_->model, cp);
        };
        int actualKv = prefKv;
        int32_t actualBatch = initBatch;
        int32_t actualUbatch = initUbatch;
        struct CtxAttempt { int ctx; int kv; int32_t bat; int32_t ubat; };
        const int32_t compBat = std::min(initBatch, kCompactBatchSize);
        const int32_t compUbat = std::min(initUbatch, hexPlan.valid ? 64 : kCompactBatchSize);
        std::vector<CtxAttempt> attempts;
        // On compact single-session Hexagon models at <=4K context, FP16 KV hits HMX FlashAttention
        // directly (935 tok/s prefill vs 491 tok/s with Q8_0 KV on Snapdragon 8 Gen 3). Try FP16 KV
        // first when user left default Q8_0, falling back immediately to Q8_0 if VMEM is tighter.
        if (hexPlan.valid && hexPlan.neededSessions == 1 && effectiveCtx <= 4096 && preload.activeTrunkBytes <= 3ULL * kGiB && prefKv == 1) {
            attempts.push_back({effectiveCtx, 0, initBatch, initUbatch});
        }
        attempts.push_back({effectiveCtx, prefKv, initBatch, initUbatch});
        if (effectiveCtx >= 524288 && hexPlan.valid) {
            attempts.push_back({effectiveCtx, 2, std::min(initBatch, 32), 8});
        } else {
            if (prefKv != 2 && effectiveCtx >= 131072) { attempts.push_back({effectiveCtx, 2, compBat, compUbat}); }
            if (effectiveCtx < 131072) { attempts.push_back({effectiveCtx, prefKv == 0 ? 1 : 0, initBatch, initUbatch}); }
            attempts.push_back({effectiveCtx, prefKv, compBat, compUbat});
            if (effectiveCtx < 131072) { attempts.push_back({effectiveCtx, 0, compBat, compUbat}); }
        }
        for (int c : {524288, 262144, 131072, 65536, 32768, 16384, 8192, 4096, 2048, 1024, 512}) {
            if (c < effectiveCtx && c >= 512) {
                const int stepKv = ResolvePreferredKvQuantMode(isQwen4, c, kvQuantMode);
                const int32_t stepUbat = ResolveUltraLongContextUbatch(c, compUbat, hexPlan.valid);
                attempts.push_back({c, stepKv, compBat, stepUbat});
                if (stepKv != 0 && c < 131072) attempts.push_back({c, 0, compBat, stepUbat});
            }
        }
        ClearLastNativeError();
        for (const auto& a : attempts) {
            impl_->context = makeCtx(a.ctx, a.kv, a.bat, a.ubat, /*isMtp=*/false);
            if (impl_->context) {
                if (a.ctx != effectiveCtx) { BAKO_LOGW(kLogTag, "Auto-adjusted context %d -> %d (kv=%d, batch=%d/%d) to fit available RAM", effectiveCtx, a.ctx, a.kv, a.bat, a.ubat); }
                effectiveCtx = a.ctx; actualKv = a.kv; actualBatch = a.bat; actualUbatch = a.ubat; break;
            }
        }
        if (!impl_->context) {
            const std::string detail = TakeLastNativeError();
            error = "无法创建 " + std::to_string(effectiveCtx) + " token 推理上下文" + (detail.empty() ? "（可用内存不足或架构不兼容）" : ("：" + detail));
            impl_->Clear();
            return false;
        }
        llama_set_causal_attn(impl_->context, true);
        auto makePool = [&](int n) -> ggml_threadpool* {
            auto tp = ggml_threadpool_params_default(n);
            tp.prio = GGML_SCHED_PRIO_MEDIUM; tp.poll = 50;
            if (topo.hasHeterogeneousMask) { std::memcpy(tp.cpumask, topo.cpumask, sizeof(tp.cpumask)); tp.strict_cpu = true; }
            return ggml_threadpool_new(&tp);
        };
        impl_->decodeThreadpool = makePool(decThreads);
        impl_->batchThreadpool = (batThreads == decThreads) ? impl_->decodeThreadpool : makePool(batThreads);
        if (impl_->decodeThreadpool) {
            llama_attach_threadpool(impl_->context, impl_->decodeThreadpool, impl_->batchThreadpool ? impl_->batchThreadpool : impl_->decodeThreadpool);
            if (topo.hasHeterogeneousMask) backendLabel += " · P" + std::to_string(decThreads);
        }
        if (ShouldEnableMtpForContext(effectiveCtx, nMtpLayers)) {
            const int32_t mtpBat = hexPlan.valid ? std::min(actualBatch, hexPlan.mtpBatch) : actualBatch;
            const int32_t mtpUbat = hexPlan.valid ? std::min(actualUbatch, hexPlan.mtpUbatch) : actualUbatch;
            llama_context* mctx = makeCtx(effectiveCtx, actualKv, mtpBat, mtpUbat, /*isMtp=*/true);
            if (!mctx && actualKv != 0) mctx = makeCtx(effectiveCtx, 0, mtpBat, mtpUbat, /*isMtp=*/true);
            const int32_t embdOut = mctx ? llama_model_n_embd_out(impl_->model) : 0;
            if (mctx && embdOut > 0) {
                impl_->mtpContext = mctx;
                impl_->mtpEmbdDim = embdOut;
                impl_->mtpPendingH.assign(static_cast<size_t>(embdOut), 0.0f);
                if (impl_->decodeThreadpool) { llama_attach_threadpool(mctx, impl_->decodeThreadpool, impl_->batchThreadpool ? impl_->batchThreadpool : impl_->decodeThreadpool); }
                llama_set_embeddings_nextn(impl_->context, true, false); llama_set_embeddings_nextn(mctx, true, true); backendLabel += " · MTP";
                BAKO_LOGI(kLogTag, "Enabled in-file MTP speculative decoding (layers=%d embd_out=%d n_rs_seq=%u)", nMtpLayers, embdOut, llama_n_rs_seq(impl_->context));
            } else if (mctx) {
                llama_free(mctx);
            }
        }
        impl_->contextTokens = effectiveCtx;
        impl_->kvQuantMode = actualKv;
        impl_->slidingWindow = (preload.slidingWindow > 0 && preload.swaLayerCount > 0) ? preload.slidingWindow : 0;
        impl_->batchSize = actualBatch;
        impl_->loadedModelPath = modelPath;
        impl_->activeBackendLabel = backendLabel;
#if defined(OMNI_LLAMA_HAS_MTMD)
        if (!mmprojPath.empty() && std::filesystem::is_regular_file(mmprojPath, ec) && !ec) {
            mtmd_helper_log_set(LlamaCoreLog, nullptr);
            if (visionDev) {
                impl_->visionBackendKeepAlive = ggml_backend_dev_init(visionDev, nullptr);
                if (!impl_->visionBackendKeepAlive) visionDev = nullptr;
            }
            auto mp = mtmd_context_params_default();
            mp.use_gpu = (visionDev != nullptr); mp.device = visionDev; mp.n_threads = batThreads; mp.print_timings = false; mp.warmup = false; mp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
            impl_->mtmdCtx = mtmd_init_from_file(mmprojPath.c_str(), impl_->model, mp);
            if (!impl_->mtmdCtx && visionDev) {
                mp.use_gpu = false; mp.device = nullptr;
                impl_->mtmdCtx = mtmd_init_from_file(mmprojPath.c_str(), impl_->model, mp);
            }
            if (impl_->mtmdCtx) {
                impl_->hasVision.store(mtmd_support_vision(impl_->mtmdCtx));
                BAKO_LOGI(kLogTag, "Loaded mtmd projector (%s) supportsVision=%d", mmprojPath.c_str(), impl_->hasVision.load() ? 1 : 0);
            }
        }
#else
        (void)visionDev;
        (void)mmprojPath;
#endif
        BAKO_LOGI(kLogTag, "Loaded GGUF model arch=%s on [%s] n_ctx=%d kv=%d batch=%d/%d threads=%d vision=%d mtp=%d",
            impl_->modelArch.c_str(), backendLabel.c_str(), effectiveCtx, actualKv, actualBatch, actualUbatch, decThreads, impl_->hasVision.load() ? 1 : 0, impl_->mtpContext != nullptr ? 1 : 0);
        return true;
    } catch (const std::exception& e) {
        impl_->Clear();
        error = std::string("GGUF 模型加载异常：") + e.what(); return false;
    } catch (...) {
        impl_->Clear();
        error = "GGUF 模型加载发生未知异常"; return false;
    }
}
int LlamaChatSession::EffectiveContextTokens() const { return impl_->contextTokens.load(std::memory_order_relaxed); }
int LlamaChatSession::ModelTrainContextTokens() const { return impl_->trainContextTokens.load(std::memory_order_relaxed); }
bool LlamaChatSession::HasVisionLoaded() const { return impl_->hasVision.load(std::memory_order_relaxed); }
std::string LlamaChatSession::ActiveBackendLabel() const {
    std::lock_guard<std::mutex> lock(impl_->executionMutex);
    return impl_->activeBackendLabel;
}
LlamaChatResult LlamaChatSession::Generate(const LlamaChatRequest& request,
                                           const std::function<bool(const std::string&)>& onToken) {
    std::lock_guard<std::mutex> lock(impl_->executionMutex);
    impl_->cancelled.store(false);
    ClearLastNativeError();
    LlamaChatResult result;
    if (!impl_->model || !impl_->context || !impl_->vocab) { result.error = "GGUF 模型尚未加载"; return result; }
    if (request.messages.size() < 2 || request.messages.size() > 1002 || request.conversationId.empty() || request.messages.front().first != "system" ||
        request.messages.back().first != "user") {
        result.error = "对话必须以 system 开始，并以 user 消息结束"; return result;
    }
    if (request.maxNewTokens < 1 || request.maxNewTokens >= impl_->contextTokens) { result.error = "输出长度必须小于上下文预算"; return result; }
    auto* memory = llama_get_memory(impl_->context);
    bool promptOpenedThink = false;
    const bool isVisionTurn = !request.imagePaths.empty();
    int32_t currentPos = 0;
    if (isVisionTurn) {
#if defined(OMNI_LLAMA_HAS_MTMD)
        if (!impl_->mtmdCtx || !impl_->hasVision.load()) { result.error = "当前模型未绑定视觉投影文件（mmproj），请先在模型页导入或绑定配套的 mmproj*.gguf"; return result; }
        mtmd::bitmaps bitmaps;
        auto opt = mtmd_helper_init_opt_default();
        for (const auto& p : request.imagePaths) {
            auto w = mtmd_helper_bitmap_init_from_file(impl_->mtmdCtx, p.c_str(), false, opt);
            if (!w.bitmap) { result.error = "无法读取所选图片（支持 JPG / PNG / BMP 格式）"; return result; }
            bitmaps.entries.emplace_back(w.bitmap);
        }
        const std::string marker = mtmd_default_marker();
        LlamaChatMessages history = request.messages;
        size_t found = 0;
        for (size_t p = 0; (p = history.back().second.find(marker, p)) != std::string::npos; p += marker.size()) ++found;
        if (found < bitmaps.entries.size()) {
            std::string pfx;
            for (size_t i = found; i < bitmaps.entries.size(); ++i) pfx += marker + "\n";
            history.back().second = pfx + history.back().second;
        }
        auto bmpPtrs = bitmaps.c_ptr();
        mtmd::input_chunks chunks;
        auto tokVision = [&]() -> int32_t {
            auto [rendered, opened] = impl_->RenderPrompt(history, request.reasoningEffort);
            promptOpenedThink = opened;
            mtmd_input_text txt{rendered.c_str(), rendered.size(), ShouldAddBos(impl_->vocab, rendered), true};
            chunks.ptr.reset(mtmd_input_chunks_init()); return mtmd_tokenize(impl_->mtmdCtx, chunks.ptr.get(), &txt, bmpPtrs.data(), bmpPtrs.size());
        };
        int32_t rc = tokVision();
        while (rc == 0 && static_cast<int>(mtmd_helper_get_n_tokens(chunks.ptr.get())) + request.maxNewTokens > impl_->contextTokens && history.size() > 2) {
            result.droppedMessages += DropOldestTurn(history); rc = tokVision();
        }
        if (rc != 0 || !chunks.ptr) { result.error = "多模态图文输入编码失败（错误码 " + std::to_string(rc) + "）"; return result; }
        const size_t nVis = mtmd_helper_get_n_tokens(chunks.ptr.get());
        if (static_cast<int>(nVis) + request.maxNewTokens > impl_->contextTokens) { result.error = "图文输入超过当前上下文预算，请在设置中调大上下文窗口或缩短历史对话"; return result; }
        result.promptTokens = static_cast<int>(nVis); llama_memory_clear(memory, true);
        if (impl_->mtpContext) { llama_memory_clear(llama_get_memory(impl_->mtpContext), true); impl_->mtpKvSynced = false; }
        impl_->kvTokens.clear();
        impl_->conversationId = request.conversationId;
        impl_->reasoningEffort = static_cast<int>(ClampReasoningEffort(request.reasoningEffort));
        const int64_t t0 = NowUs();
        llama_pos newPast = 0;
        try {
            rc = mtmd_helper_eval_chunks(impl_->mtmdCtx, impl_->context, chunks.ptr.get(), 0, 0, impl_->batchSize, true, &newPast);
        } catch (const std::exception& e) {
            result.finish = LlamaChatFinish::Error; result.error = std::string("视觉编码计算异常：") + e.what(); return result;
        } catch (...) {
            result.finish = LlamaChatFinish::Error; result.error = "视觉编码发生未知计算异常"; return result;
        }
        if (impl_->cancelled.load()) { result.finish = LlamaChatFinish::Cancelled; return result; }
        if (rc != 0) { result.finish = LlamaChatFinish::Error; result.error = "多模态视觉前向计算失败（状态码 " + std::to_string(rc) + "）"; return result; }
        llama_set_causal_attn(impl_->context, true); result.prefillUs = std::max<int64_t>(0, NowUs() - t0); currentPos = static_cast<int32_t>(newPast);
#else
        result.error = "当前构建未启用多模态视觉支持（mtmd）"; return result;
#endif
    } else {
        const int clampedEffort = static_cast<int>(ClampReasoningEffort(request.reasoningEffort));
        LlamaChatMessages history = request.messages;
        auto [prompt, opened] = impl_->RenderPrompt(history, clampedEffort);
        promptOpenedThink = opened;
        std::vector<llama_token> promptTokens = impl_->Tokenize(prompt);
        while (static_cast<int>(promptTokens.size()) + request.maxNewTokens > impl_->contextTokens && history.size() > 2) {
            result.droppedMessages += DropOldestTurn(history);
            std::tie(prompt, promptOpenedThink) = impl_->RenderPrompt(history, clampedEffort);
            promptTokens = impl_->Tokenize(prompt);
        }
        if (promptTokens.empty()) { result.error = "对话输入分词失败"; return result; }
        // Automatically clamp output budget below remaining context headroom so short first-turn
        // messages (e.g. "你好") with Agent tool schemas never fail just because maxNewTokens is
        // close to n_ctx (e.g. 64K/64K, 8K/8K, or 4K/1K).
        const int maxAvail = impl_->contextTokens - static_cast<int>(promptTokens.size());
        if (maxAvail < 1) { result.error = "当前输入超过上下文预算，请缩短输入或新建会话"; return result; }
        result.promptTokens = static_cast<int>(promptTokens.size());
        auto commonPrefix = [&]() {
            size_t n = 0;
            while (n < impl_->kvTokens.size() && n + 1 < promptTokens.size() && impl_->kvTokens[n] == promptTokens[n]) ++n;
            return n;
        };
        const std::string kvPath = BuildKvCachePath(impl_->loadedModelPath, impl_->contextTokens.load(), impl_->kvQuantMode, request.conversationId, clampedEffort);
        bool restoredFromDisk = false;
        size_t common = 0;
        if (impl_->conversationId == request.conversationId && impl_->reasoningEffort == clampedEffort) {
            common = commonPrefix();
        } else {
            impl_->conversationId = request.conversationId;
            impl_->reasoningEffort = clampedEffort;
            impl_->kvTokens.clear();
            impl_->mtpKvSynced = false;
            std::error_code fEc;
            if (!kvPath.empty() && std::filesystem::is_regular_file(kvPath, fEc) && !fEc &&
                std::filesystem::file_size(kvPath, fEc) <= 256ULL * kMiB) {
                llama_memory_clear(memory, true);
                std::vector<llama_token> restored(static_cast<size_t>(impl_->contextTokens.load()));
                size_t nRestored = 0;
                if (llama_state_seq_load_file(impl_->context, kvPath.c_str(), 0, restored.data(), restored.size(), &nRestored) > 0 &&
                    nRestored > 0 && nRestored <= restored.size()) {
                    restored.resize(nRestored);
                    impl_->kvTokens = std::move(restored);
                    restoredFromDisk = true; common = commonPrefix();
                }
            }
        }
        auto resetMtp = [&]() {
            if (impl_->mtpContext) {
                llama_memory_clear(llama_get_memory(impl_->mtpContext), true);
                impl_->mtpPendingH.assign(static_cast<size_t>(impl_->mtpEmbdDim), 0.0f);
                impl_->mtpKvSynced = true;
            }
        };
        if (common == 0) {
            llama_memory_clear(memory, true);
            impl_->kvTokens.clear();
            resetMtp();
        } else if (common < impl_->kvTokens.size()) {
            const llama_pos minPos = llama_memory_seq_pos_min(memory, 0);
            // Under swa_full=false, rolling back near or past an evicted SWA boundary leaves fewer than
            // slidingWindow cells intact; clear and re-prefill cleanly instead of truncating local context.
            const bool swaGap = (minPos > 0) && (
                static_cast<llama_pos>(common) < minPos ||
                (impl_->slidingWindow > 0 &&
                 static_cast<int64_t>(common) - static_cast<int64_t>(minPos) < static_cast<int64_t>(impl_->slidingWindow)));
            if (swaGap || !llama_memory_seq_rm(memory, 0, static_cast<llama_pos>(common), -1)) {
                llama_memory_clear(memory, true);
                impl_->kvTokens.clear();
                common = 0; resetMtp();
            } else {
                impl_->kvTokens.resize(common);
                impl_->mtpKvSynced = false;
            }
        } else if (restoredFromDisk) {
            impl_->mtpKvSynced = false;
        }
        const int64_t t0 = NowUs();
        std::string decErr;
        if (!impl_->DecodeTokens(promptTokens.data() + common, promptTokens.size() - common,
                                 static_cast<int32_t>(common), decErr, /*syncMtp=*/impl_->mtpKvSynced)) {
            result.finish = impl_->cancelled.load() ? LlamaChatFinish::Cancelled : LlamaChatFinish::Error;
            if (!impl_->cancelled.load()) result.error = decErr;
            impl_->kvTokens.clear();
            return result;
        }
        result.prefillUs = std::max<int64_t>(0, NowUs() - t0);
        const size_t newPrefillTok = promptTokens.size() - common;
        BAKO_LOGI(kLogTag, "Prefill %zu/%zu tok (reused=%zu) in %.2fs (%.1f tok/s) effort=%d maxNew=%d ctx=%d", newPrefillTok, promptTokens.size(), common,
            static_cast<double>(result.prefillUs) / 1e6, result.prefillUs > 0 ? (static_cast<double>(newPrefillTok) * 1e6 / static_cast<double>(result.prefillUs)) : 0.0,
            clampedEffort, request.maxNewTokens, impl_->contextTokens.load());
        impl_->kvTokens = promptTokens;
        currentPos = static_cast<int32_t>(promptTokens.size());
    }
    ScopedSampler samplerGuard(llama_sampler_chain_init(llama_sampler_chain_default_params()));
    llama_sampler* sampler = samplerGuard.sampler;
    const float temp = std::clamp(request.temperature, 0.0f, 2.0f);
    const float pen = std::clamp(request.repeatPenalty, 1.0f, 2.0f);
    if (temp <= 0.01f) {
        if (pen > 1.001f) llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(impl_->vocab), 64, pen, 0.0f, 0.0f));
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(std::clamp(request.topK, 1, 200)));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(std::clamp(request.topP, 0.05f, 1.0f), 1)); llama_sampler_chain_add(sampler, llama_sampler_init_min_p(0.05f, 1));
        if (pen > 1.001f) llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(impl_->vocab), 64, pen, 0.0f, 0.0f));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temp)); llama_sampler_chain_add(sampler, llama_sampler_init_dist(static_cast<uint32_t>(NowUs() & 0xFFFFFFFFu)));
    }
    Utf8Emitter emitter(onToken);
    if (promptOpenedThink) emitter.Feed("<think>\n", 8);
    bool stoppedByCb = false, hitEog = false, inInklingThink = false;
    const bool isInkling = impl_->IsInklingModel();
    const bool isMuseGlimmer = !isInkling && impl_->IsMuseGlimmerModel();
    enum class MuseChannel { Header, Self, Commentary, User };
    MuseChannel museChannel = (ClampReasoningEffort(request.reasoningEffort) == ReasoningEffortLevel::Off) ? MuseChannel::User : MuseChannel::Header;
    std::string museHeaderBuf;
    int museEmptyEoms = 0;
    bool museSawBody = false;
    bool inStandardThink = promptOpenedThink && !isInkling && !isMuseGlimmer;
    int thinkTokens = 0;
    const int effectiveMaxOut = std::min(request.maxNewTokens, std::max(1, impl_->contextTokens - static_cast<int>(currentPos)));
    const int effectiveThinkBudget = ComputeEffectiveThinkingBudget(effectiveMaxOut, request.thinkingBudgetTokens, ClampReasoningEffort(request.reasoningEffort));
    int generated = 0;
    const int64_t decodeStart = NowUs();
    std::string decodeError;
    static constexpr const char* kStops[] = { "<|im_end|>", "<|eot_id|>", "<|eot|>", "<end_of_turn>", "<|endoftext|>", "<|end|>", "</s>", "<|content_model_end_sampling|>" };
    auto matchMuseRecipient = [](const std::string& hdr, const char* target) -> bool {
        const size_t tLen = std::strlen(target);
        size_t pos = 0;
        while ((pos = hdr.find(target, pos)) != std::string::npos) {
            const size_t end = pos + tLen;
            const bool endOk = (end == hdr.size()) || hdr[end] == ' ' || hdr[end] == '\n' || hdr[end] == '\r' || hdr[end] == '\t';
            if (endOk) return true;
            pos += tLen;
        }
        return false;
    };
    auto isStopToken = [&](llama_token tok, std::string& specialOut) -> bool {
        if (isMuseGlimmer) {
            specialOut = impl_->TokenToPiece(tok, true);
            if (specialOut == "<|eom|>") return false; // Message boundary between to=self / to=commentary / to=user
            if (llama_vocab_is_eog(impl_->vocab, tok)) return true;
        } else {
            if (llama_vocab_is_eog(impl_->vocab, tok)) return true;
            specialOut = impl_->TokenToPiece(tok, true);
        }
        for (const char* s : kStops) if (specialOut == s) return true;
        return false;
    };
    auto emitToken = [&](llama_token tok) -> bool {
        std::string sp;
        if (isStopToken(tok, sp)) {
            if (isMuseGlimmer && museChannel == MuseChannel::Self && inStandardThink) {
                inStandardThink = false;
                emitter.Feed("\n</think>\n\n", 11);
            }
            hitEog = true;
            return false;
        }
        std::string piece;
        if (isInkling) {
            if (sp == "<|content_thinking|>") { if (!inInklingThink) { inInklingThink = true; piece = "<think>\n"; } }
            else if (sp == "<|end_message|>") { if (inInklingThink) { inInklingThink = false; piece = "\n</think>\n\n"; } }
            else if (sp != "<|message_model|>" && sp != "<|content_text|>") piece = impl_->TokenToPiece(tok, false);
        } else if (isMuseGlimmer) {
            if (sp == "<|start|>") {
                if (museChannel == MuseChannel::Self && inStandardThink) { inStandardThink = false; piece = "\n</think>\n\n"; }
                museChannel = MuseChannel::Header;
                museHeaderBuf.clear();
                museSawBody = false;
            } else if (sp == "<|eom|>") {
                if (!museSawBody && ++museEmptyEoms >= 8) { hitEog = true; return false; }
                if (museSawBody) museEmptyEoms = 0;
                if (museChannel == MuseChannel::Self && inStandardThink) { inStandardThink = false; piece = "\n</think>\n\n"; }
                else if (museChannel == MuseChannel::Commentary && museSawBody) { piece = "\n\n"; }
                museChannel = MuseChannel::Header;
                museHeaderBuf.clear();
                museSawBody = false;
            } else if (sp == "<|message|>") {
                if (museChannel == MuseChannel::Header) {
                    if (matchMuseRecipient(museHeaderBuf, "to=self")) { museChannel = MuseChannel::Self; inStandardThink = true; piece = "<think>\n"; }
                    else if (matchMuseRecipient(museHeaderBuf, "to=commentary")) { museChannel = MuseChannel::Commentary; inStandardThink = false; }
                    else { museChannel = MuseChannel::User; inStandardThink = false; }
                    museHeaderBuf.clear();
                    museSawBody = false;
                } else {
                    const std::string txt = impl_->TokenToPiece(tok, false);
                    if (!txt.empty()) { museSawBody = true; museEmptyEoms = 0; }
                    if (museChannel == MuseChannel::Self) ++thinkTokens;
                    piece = txt;
                }
            } else if (museChannel == MuseChannel::Header) {
                museHeaderBuf += impl_->TokenToPiece(tok, false);
                if (museHeaderBuf.size() > 64) {
                    // Fallback if a degenerate generation skips <|message|>.
                    museChannel = MuseChannel::User;
                    piece.swap(museHeaderBuf);
                    museSawBody = true;
                }
            } else {
                const std::string txt = impl_->TokenToPiece(tok, false);
                if (!txt.empty()) { museSawBody = true; museEmptyEoms = 0; }
                if (museChannel == MuseChannel::Self) ++thinkTokens;
                piece = txt;
            }
        } else {
            if (sp == "<think>") { inStandardThink = true; piece = sp; } else if (sp == "</think>") { inStandardThink = false; piece = sp; } else {
                if (inStandardThink) ++thinkTokens;
                piece = impl_->TokenToPiece(tok, false);
            }
        }
        if (!piece.empty() && !emitter.Feed(piece.data(), piece.size())) {
            stoppedByCb = true;
            impl_->cancelled.store(true);
            return false;
        }
        ++generated;
        return generated < effectiveMaxOut && currentPos < impl_->contextTokens;
    };
    auto tryForceCloseThink = [&]() -> bool {
        if (!inStandardThink || effectiveThinkBudget <= 0 || thinkTokens < effectiveThinkBudget || impl_->cancelled.load()) { return false; }
        static constexpr const char kCloseThink[] = "\n</think>\n\n";
        static constexpr const char kMuseCloseThink[] = "<|eom|><|start|>assistant to=user<|message|>";
        const char* nativeClose = isMuseGlimmer ? kMuseCloseThink : kCloseThink;
        const auto closeToks = impl_->TokenizeFragment(nativeClose);
        if (closeToks.empty() || currentPos + static_cast<int32_t>(closeToks.size()) + 1 >= impl_->contextTokens) { return false; }
        if (!impl_->DecodeTokens(closeToks.data(), closeToks.size(), currentPos, decodeError)) {
            if (!impl_->cancelled.load()) result.error = decodeError;
            return true;
        }
        inStandardThink = false;
        if (isMuseGlimmer) { museChannel = MuseChannel::User; museHeaderBuf.clear(); museSawBody = false; }
        if (!emitter.Feed(kCloseThink, sizeof(kCloseThink) - 1)) {
            stoppedByCb = true;
            impl_->cancelled.store(true);
            return true;
        }
        if (!isVisionTurn) { impl_->kvTokens.insert(impl_->kvTokens.end(), closeToks.begin(), closeToks.end()); }
        impl_->mtpKvSynced = false;
        currentPos += static_cast<int32_t>(closeToks.size()); generated += static_cast<int>(closeToks.size());
        BAKO_LOGI(kLogTag, "Thinking budget reached (%d/%d tok), injected </think> cleanly at pos=%d", thinkTokens, effectiveThinkBudget, currentPos); return true;
    };
    const bool useMtpSpec = !isVisionTurn && impl_->mtpContext && impl_->mtpKvSynced && impl_->mtpEmbdDim > 0 && llama_n_rs_seq(impl_->context) >= 2;
    try {
        if (useMtpSpec && !impl_->cancelled.load() && generated < effectiveMaxOut && currentPos < impl_->contextTokens) {
            constexpr int kMaxDrafts = 4;
            constexpr float kDraftMinProb = 0.55f;
            const int32_t nVocab = llama_vocab_n_tokens(impl_->vocab);
            const size_t embdDim = static_cast<size_t>(impl_->mtpEmbdDim);
            const uint32_t nRsSeq = llama_n_rs_seq(impl_->context);
            auto* mtpMem = llama_get_memory(impl_->mtpContext);
            ScopedBatchExt mtpExt(impl_->mtpContext);
            int draftsTot = 0, accTot = 0, passes = 0;
            llama_token curToken = llama_sampler_sample(sampler, impl_->context, -1);
            bool keepGoing = emitToken(curToken);
            std::vector<llama_token> drafts, verifyTokens;
            std::vector<float> draftH(embdDim, 0.0f), verifyH, syncH;
            PromptNgramIndex ngramIndex;
            while (keepGoing && !impl_->cancelled.load() && generated < effectiveMaxOut && currentPos + 1 < impl_->contextTokens) {
                drafts.clear();
                const int maxStep = ComputeMtpMaxStepDrafts(kMaxDrafts, effectiveMaxOut, generated, impl_->contextTokens.load(), currentPos, nRsSeq);
                if (mtpExt.ext && maxStep >= 1 && impl_->mtpKvSynced) {
                    for (int d = 0; d < maxStep; ++d) {
                        if (impl_->cancelled.load()) break;
                        const llama_token tokIn = (d == 0) ? curToken : drafts[static_cast<size_t>(d - 1)];
                        const float* hIn = (d == 0) ? impl_->mtpPendingH.data() : draftH.data();
                        if (!impl_->ProcessMtpTokens(mtpExt.ext, &tokIn, hIn, 1, currentPos + d, /*outputLogits=*/true)) break;
                        const float* logits = llama_get_logits_ith(impl_->mtpContext, 0);
                        const float* hNext = llama_get_embeddings_nextn_ith(impl_->mtpContext, 0);
                        const auto cand = SelectMtpDraftCandidate(logits, nVocab, kDraftMinProb);
                        std::string sp;
                        if (!cand.accepted || !hNext || isStopToken(cand.tokenId, sp)) break;
                        drafts.push_back(static_cast<llama_token>(cand.tokenId));
                        std::memcpy(draftH.data(), hNext, embdDim * sizeof(float));
                    }
                    llama_memory_seq_rm(mtpMem, 0, static_cast<llama_pos>(currentPos), -1);
                }
                if (drafts.empty() && maxStep >= 1 && !impl_->kvTokens.empty()) {
                    for (int32_t t : ngramIndex.LookupWithNext(impl_->kvTokens, curToken, std::min(maxStep, 3), 3)) {
                        std::string sp;
                        if (isStopToken(t, sp)) break;
                        drafts.push_back(t);
                    }
                }
                verifyTokens.clear(); verifyTokens.push_back(curToken); verifyTokens.insert(verifyTokens.end(), drafts.begin(), drafts.end());
                const size_t nVerify = verifyTokens.size();
                draftsTot += static_cast<int>(drafts.size());
                ++passes;
                if (!impl_->DecodeTokens(verifyTokens.data(), nVerify, currentPos, decodeError, false, true)) {
                    if (!impl_->cancelled.load()) result.error = decodeError;
                    break;
                }
                const float* hVerifyBase = llama_get_embeddings_nextn(impl_->context);
                if (hVerifyBase) {
                    verifyH.resize(nVerify * embdDim);
                    std::memcpy(verifyH.data(), hVerifyBase, nVerify * embdDim * sizeof(float));
                }
                size_t nAccepted = 0;
                bool mismatch = false;
                llama_token nextTok = LLAMA_TOKEN_NULL;
                for (size_t j = 0; j < drafts.size(); ++j) {
                    const llama_token tgt = llama_sampler_sample(sampler, impl_->context, static_cast<int32_t>(j));
                    if (tgt == drafts[j]) {
                        keepGoing = emitToken(tgt);
                        if (!hitEog && !stoppedByCb) { ++nAccepted; ++accTot; }
                        if (!keepGoing) break;
                    } else { mismatch = true; nextTok = tgt; keepGoing = emitToken(tgt); break; }
                }
                if (!mismatch && keepGoing && !hitEog) { nextTok = llama_sampler_sample(sampler, impl_->context, static_cast<int32_t>(drafts.size())); keepGoing = emitToken(nextTok); }
                const size_t nCommitted = 1 + nAccepted;
                if (nCommitted < nVerify && !llama_memory_seq_rm(memory, 0, static_cast<llama_pos>(currentPos + static_cast<int32_t>(nCommitted)), -1)) {
                    impl_->mtpKvSynced = false;
                    impl_->kvTokens.clear();
                    break;
                }
                impl_->kvTokens.insert(impl_->kvTokens.end(), verifyTokens.begin(), verifyTokens.begin() + static_cast<ptrdiff_t>(nCommitted));
                if (hVerifyBase && impl_->mtpKvSynced && mtpExt.ext) {
                    syncH.resize(nCommitted * embdDim);
                    std::memcpy(syncH.data(), impl_->mtpPendingH.data(), embdDim * sizeof(float));
                    if (nCommitted > 1) std::memcpy(syncH.data() + embdDim, verifyH.data(), (nCommitted - 1) * embdDim * sizeof(float));
                    if (impl_->ProcessMtpTokens(mtpExt.ext, verifyTokens.data(), syncH.data(), nCommitted, currentPos, false)) {
                        std::memcpy(impl_->mtpPendingH.data(), verifyH.data() + (nCommitted - 1) * embdDim, embdDim * sizeof(float));
                    } else { impl_->mtpKvSynced = false; }
                } else { impl_->mtpKvSynced = false; }
                currentPos += static_cast<int32_t>(nCommitted);
                if (!keepGoing || hitEog || stoppedByCb || generated >= effectiveMaxOut || currentPos + 1 >= impl_->contextTokens) break;
                if (tryForceCloseThink()) {
                    if (impl_->cancelled.load() || !result.error.empty() || generated >= effectiveMaxOut || currentPos >= impl_->contextTokens) break;
                    curToken = llama_sampler_sample(sampler, impl_->context, -1); keepGoing = emitToken(curToken);
                    if (!keepGoing) break;
                    continue;
                }
                if (nextTok == LLAMA_TOKEN_NULL) break;
                curToken = nextTok;
            }
            if (passes > 0) {
                BAKO_LOGI(kLogTag, "MTP stats: accepted %d/%d drafts (%.1f%%), %.2f tok/pass (%d passes)", accTot, draftsTot, draftsTot ? 100.0f * accTot / draftsTot : 0.0f,
                    static_cast<float>(generated) / passes, passes);
            }
        } else if (!isVisionTurn && !llama_model_is_recurrent(impl_->model) && !llama_model_is_hybrid(impl_->model) &&
                   impl_->activeBackendLabel.find("CPU") != 0 && !impl_->cancelled.load() && generated < effectiveMaxOut && currentPos < impl_->contextTokens) {
            // Zero-RAM lossless Prompt-Lookup N-gram speculative decoding for dense NPU/GPU models.
            // On Snapdragon 8 Gen 3 HTP v75, verifying k=4 tokens yields up to 15.04 tok/s (+68%)
            // on repetitive tool calls, JSON/XML schemas, HTML/SVG tags, and code with 0 extra RAM.
            PromptNgramIndex ngramIndex;
            std::vector<llama_token> verifyTokens;
            llama_token curToken = llama_sampler_sample(sampler, impl_->context, -1);
            bool keepGoing = emitToken(curToken);
            int draftsTot = 0, accTot = 0, passes = 0;
            while (keepGoing && !impl_->cancelled.load() && generated < effectiveMaxOut && currentPos + 1 < impl_->contextTokens) {
                const int maxStep = std::min(3, std::min(effectiveMaxOut - generated, impl_->contextTokens.load() - currentPos - 1));
                std::vector<llama_token> drafts;
                if (maxStep >= 1 && !impl_->kvTokens.empty()) {
                    for (int32_t t : ngramIndex.LookupWithNext(impl_->kvTokens, curToken, maxStep, 3)) {
                        std::string sp;
                        if (isStopToken(t, sp)) break;
                        drafts.push_back(t);
                    }
                }
                verifyTokens.clear();
                verifyTokens.push_back(curToken);
                verifyTokens.insert(verifyTokens.end(), drafts.begin(), drafts.end());
                const size_t nVerify = verifyTokens.size();
                draftsTot += static_cast<int>(drafts.size());
                ++passes;
                if (!impl_->DecodeTokens(verifyTokens.data(), nVerify, currentPos, decodeError, false, nVerify > 1)) {
                    if (!impl_->cancelled.load()) result.error = decodeError;
                    break;
                }
                size_t nAccepted = 0;
                bool mismatch = false;
                llama_token nextTok = LLAMA_TOKEN_NULL;
                for (size_t j = 0; j < drafts.size(); ++j) {
                    const llama_token tgt = llama_sampler_sample(sampler, impl_->context, static_cast<int32_t>(j));
                    if (tgt == drafts[j]) {
                        keepGoing = emitToken(tgt);
                        if (!hitEog && !stoppedByCb) { ++nAccepted; ++accTot; }
                        if (!keepGoing) break;
                    } else { mismatch = true; nextTok = tgt; keepGoing = emitToken(tgt); break; }
                }
                if (!mismatch && keepGoing && !hitEog) {
                    nextTok = llama_sampler_sample(sampler, impl_->context, static_cast<int32_t>(drafts.size()));
                    keepGoing = emitToken(nextTok);
                }
                const size_t nCommitted = 1 + nAccepted;
                if (nCommitted < nVerify && !llama_memory_seq_rm(memory, 0, static_cast<llama_pos>(currentPos + static_cast<int32_t>(nCommitted)), -1)) {
                    impl_->kvTokens.clear();
                    break;
                }
                impl_->kvTokens.insert(impl_->kvTokens.end(), verifyTokens.begin(), verifyTokens.begin() + static_cast<ptrdiff_t>(nCommitted));
                currentPos += static_cast<int32_t>(nCommitted);
                if (!keepGoing || hitEog || stoppedByCb || generated >= effectiveMaxOut || currentPos + 1 >= impl_->contextTokens) break;
                if (tryForceCloseThink()) {
                    if (impl_->cancelled.load() || !result.error.empty() || generated >= effectiveMaxOut || currentPos >= impl_->contextTokens) break;
                    curToken = llama_sampler_sample(sampler, impl_->context, -1);
                    keepGoing = emitToken(curToken);
                    if (!keepGoing) break;
                    continue;
                }
                if (nextTok == LLAMA_TOKEN_NULL) break;
                curToken = nextTok;
            }
            if (passes > 0 && draftsTot > 0) {
                BAKO_LOGI(kLogTag, "N-gram lookup spec stats: accepted %d/%d drafts (%.1f%%), %.2f tok/pass (%d passes)",
                    accTot, draftsTot, 100.0f * accTot / draftsTot, static_cast<float>(generated) / passes, passes);
            }
        } else {
            while (!impl_->cancelled.load() && generated < effectiveMaxOut && currentPos < impl_->contextTokens) {
                if (tryForceCloseThink()) {
                    if (impl_->cancelled.load() || !result.error.empty() || generated >= effectiveMaxOut) break;
                    continue;
                }
                const llama_token nextTok = llama_sampler_sample(sampler, impl_->context, -1);
                if (!emitToken(nextTok)) break;
                if (generated >= effectiveMaxOut || currentPos + 1 >= impl_->contextTokens) break;
                if (!impl_->DecodeTokens(&nextTok, 1, currentPos, decodeError)) {
                    if (!impl_->cancelled.load()) result.error = decodeError;
                    break;
                }
                if (!isVisionTurn) impl_->kvTokens.push_back(nextTok);
                ++currentPos;
            }
        }
    } catch (const std::exception& e) {
        result.error = std::string("GGUF 生成异常：") + e.what();
    } catch (...) {
        result.error = "GGUF 生成发生未知异常";
    }
    result.decodeUs = std::max<int64_t>(0, NowUs() - decodeStart);
    BAKO_LOGI(kLogTag, "Decode %d tok in %.2fs (%.1f tok/s) finish=%s", generated, static_cast<double>(result.decodeUs) / 1e6,
        result.decodeUs > 0 ? (static_cast<double>(generated) * 1e6 / static_cast<double>(result.decodeUs)) : 0.0, hitEog ? "eog" : (stoppedByCb ? "cancelled" : "max_tokens"));
    emitter.Finish(impl_->cancelled.load() || stoppedByCb); result.text = emitter.text(); result.generatedTokens = generated;
    if (!result.error.empty()) { result.finish = LlamaChatFinish::Error; impl_->kvTokens.clear(); }
    else if (impl_->cancelled.load() || stoppedByCb) { result.finish = LlamaChatFinish::Cancelled; impl_->kvTokens.clear(); }
    else result.finish = hitEog ? LlamaChatFinish::Finished : LlamaChatFinish::MaxTokens;
    if (!isVisionTurn && (result.finish == LlamaChatFinish::Finished || result.finish == LlamaChatFinish::MaxTokens) &&
        impl_->kvTokens.size() >= 64 && impl_->kvTokens.size() <= static_cast<size_t>(impl_->contextTokens.load())) {
        const std::string kvPath = BuildKvCachePath(impl_->loadedModelPath, impl_->contextTokens.load(), impl_->kvQuantMode, request.conversationId,
            static_cast<int>(ClampReasoningEffort(request.reasoningEffort)));
        if (!kvPath.empty()) {
            const std::string tmp = kvPath + ".tmp";
            const size_t n = llama_state_seq_save_file(impl_->context, tmp.c_str(), 0, impl_->kvTokens.data(), impl_->kvTokens.size());
            std::error_code ec;
            if (n > 0 && n <= 384ULL * kMiB) {
                std::filesystem::rename(tmp, kvPath, ec);
                if (ec) std::filesystem::remove(tmp, ec);
                std::lock_guard<std::mutex> g(gKvCacheDirMutex);
                PruneKvCacheDir(gKvCacheDir);
            } else { std::filesystem::remove(tmp, ec); }
        }
    }
    return result;
}
void LlamaChatSession::Cancel() { impl_->cancelled.store(true); }
void LlamaChatSession::Reset() {
    std::lock_guard<std::mutex> lock(impl_->executionMutex);
    if (impl_->context) llama_memory_clear(llama_get_memory(impl_->context), true);
    if (impl_->mtpContext) { llama_memory_clear(llama_get_memory(impl_->mtpContext), true); impl_->mtpKvSynced = false; }
    impl_->kvTokens.clear();
    impl_->conversationId.clear();
}
} // namespace omni
