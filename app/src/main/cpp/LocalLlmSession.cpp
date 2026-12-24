#include "LocalLlmSession.h"

#include <algorithm>
#include <chrono>
#include <cctype>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <utility>
#include <vector>

namespace omni {
namespace {
constexpr char kEndMarker[] = "<eop>";
constexpr char kReplacement[] = "\xEF\xBF\xBD";
std::string JsonString(const std::string& value) {
    std::string result;
    result.reserve(value.size() + 2); result += '"';
    for (unsigned char c : value) {
        switch (c) {
            case '"': result += "\\\""; break;
            case '\\': result += "\\\\"; break;
            case '\n': result += "\\n"; break;
            case '\r': result += "\\r"; break;
            case '\t': result += "\\t"; break;
            default:
                if (c < 0x20) {
                    constexpr char digits[] = "0123456789abcdef";
                    result += "\\u00"; result += digits[c >> 4]; result += digits[c & 15];
                } else { result += static_cast<char>(c); }
        }
    }
    result += '"'; return result;
}
std::string ExtractJsonStringField(const std::string& json, const char* key) {
    const std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return {};
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return {};
    ++pos;
    while (pos < json.size() && std::isspace(static_cast<unsigned char>(json[pos]))) ++pos;
    if (pos >= json.size() || json[pos] != '"') return {};
    ++pos;
    std::string out;
    while (pos < json.size() && json[pos] != '"') {
        if (json[pos] == '\\' && pos + 1 < json.size()) { ++pos; }
        out.push_back(json[pos++]);
    }
    return out;
}
std::string CheckMnnConfigFiles(const std::string& configPath) {
    namespace fs = std::filesystem;
    std::error_code ec;
    const fs::path cfgFile(configPath);
    if (!fs::is_regular_file(cfgFile, ec) || ec) { return "找不到 MNN 模型配置文件：" + cfgFile.filename().string(); }
    std::ifstream in(cfgFile);
    if (!in.is_open()) { return "无法读取 MNN 配置文件：" + cfgFile.filename().string(); }
    std::ostringstream ss;
    ss << in.rdbuf();
    const std::string body = ss.str();
    const fs::path baseDir = cfgFile.parent_path();
    auto checkRef = [&](const char* key, const char* fallback, bool required) -> std::string {
        std::string val = ExtractJsonStringField(body, key);
        if (val.empty() && fallback != nullptr) val = fallback;
        if (val.empty()) return {};
        fs::path target(val);
        if (target.is_relative()) target = baseDir / target;
        std::error_code fec;
        if (!fs::is_regular_file(target, fec) || fec) {
            if (!required) return {};
            return "MNN 模型缺少必需文件：" + target.filename().string();
        }
        return {};
    };
    if (auto err = checkRef("llm_model", "llm.mnn", true); !err.empty()) return err;
    if (auto err = checkRef("llm_weight", "llm.mnn.weight", true); !err.empty()) return err;
    const std::string tokVal = ExtractJsonStringField(body, "tokenizer_file");
    if (!tokVal.empty()) {
        if (auto err = checkRef("tokenizer_file", nullptr, true); !err.empty()) return err;
    } else {
        const bool hasMtok = fs::is_regular_file(baseDir / "tokenizer.mtok", ec) && !ec;
        const bool hasTxt = fs::is_regular_file(baseDir / "tokenizer.txt", ec) && !ec;
        if (!hasMtok && !hasTxt) { return "MNN 模型缺少词表文件（tokenizer.mtok / tokenizer.txt）"; }
    }
    const std::string embVal = ExtractJsonStringField(body, "embedding_file");
    if (!embVal.empty()) {
        const bool isDirectPleRef = embVal.rfind("ple_embeddings_", 0) == 0;
        const bool hasAnyPleFile =
            (fs::is_regular_file(baseDir / "ple_embeddings_int4.bin", ec) && !ec) ||
            (fs::is_regular_file(baseDir / "ple_embeddings_int8.bin", ec) && !ec) ||
            (fs::is_regular_file(baseDir / "ple_embeddings_bf16.bin", ec) && !ec) ||
            (fs::is_regular_file(baseDir / "ple_embeddings_fp16.bin", ec) && !ec);
        if (isDirectPleRef) {
            return "该 MNN 包（如 Gemma-4）使用了 PLE 词表格式（ple_embeddings_*.bin），当前内置 MNN 运行时暂未兼容该新格式，请在模型页改用 GGUF 版本（unsloth/gemma-4-*-GGUF）";
        }
        if (auto err = checkRef("embedding_file", nullptr, true); !err.empty()) {
            // Upstream MNN Gemma-4 packages declare "embeddings_*.bin" in config.json while shipping "ple_embeddings_*.bin".
            if (embVal.rfind("embeddings_", 0) == 0 && hasAnyPleFile) {
                return "该 MNN 包（如 Gemma-4）使用了 PLE 词表格式（ple_embeddings_*.bin），当前内置 MNN 运行时暂未兼容该新格式，请在模型页改用 GGUF 版本（unsloth/gemma-4-*-GGUF）";
            }
            return err;
        }
    }
    // Guard against newer MNN .mtok normalizer tags (e.g. type 9 emitted by upstream MNN 3.x+,
    // including nested inside SequenceNormalizer type 4) that trigger OOB/SIGSEGV inside
    // Tokenizer::createTokenizer() on bundled libMNN.so.
    const std::string tokPathStr = [&]() -> std::string {
        fs::path p = tokVal.empty() ? (baseDir / "tokenizer.mtok") : (fs::path(tokVal).is_relative() ? (baseDir / tokVal) : fs::path(tokVal));
        return p.string();
    }();
    if (fs::is_regular_file(tokPathStr, ec) && !ec && fs::path(tokPathStr).extension() == ".mtok") {
        std::ifstream mtok(tokPathStr, std::ios::binary);
        if (mtok.is_open()) {
            std::string headerLine, countLine, idsLine;
            if (std::getline(mtok, headerLine) && std::getline(mtok, countLine) && std::getline(mtok, idsLine)) {
                std::istringstream hs(headerLine);
                int magic = 0, tokType = 0;
                // MAGIC_NUMBER = 430, PIPELINE = 4 in MNN tokenizer.hpp
                if (hs >> magic >> tokType && magic == 430 && tokType == 4) {
                    auto readU8 = [&](uint8_t& out) { const int c = mtok.get(); if (c == EOF) return false; out = static_cast<uint8_t>(c); return true; };
                    auto readU16 = [&](uint16_t& out) { uint8_t b[2]; if (!mtok.read(reinterpret_cast<char*>(b), 2)) return false; out = static_cast<uint16_t>(b[0] | (b[1] << 8)); return true; };
                    auto readU32 = [&](uint32_t& out) { uint8_t b[4]; if (!mtok.read(reinterpret_cast<char*>(b), 4)) return false; out = static_cast<uint32_t>(b[0]) | (static_cast<uint32_t>(b[1]) << 8) | (static_cast<uint32_t>(b[2]) << 16) | (static_cast<uint32_t>(b[3]) << 24); return true; };
                    auto skipStr = [&]() { uint16_t len = 0; if (!readU16(len)) return false; return static_cast<bool>(mtok.ignore(len)); };
                    auto skipNormTable = [&]() {
                        uint32_t cnt = 0;
                        if (!readU32(cnt) || cnt > 200000u) return false;
                        for (uint32_t i = 0; i < cnt; ++i) {
                            uint32_t cp = 0;
                            if (!readU32(cp) || !skipStr()) return false;
                        }
                        return true;
                    };
                    int unsupportedType = -1;
                    std::function<bool(int)> checkNorm = [&](int depth) -> bool {
                        if (depth > 8) return false;
                        uint8_t t = 0;
                        if (!readU8(t)) return false;
                        if (t > 8) { unsupportedType = static_cast<int>(t); return false; }
                        switch (t) {
                            case 0: case 1: return true;
                            case 2: return skipStr();
                            case 3: return skipStr() && skipStr();
                            case 4: {
                                uint32_t cnt = 0;
                                if (!readU32(cnt) || cnt > 64u) return false;
                                for (uint32_t i = 0; i < cnt; ++i) { if (!checkNorm(depth + 1)) return false; }
                                return true;
                            }
                            case 5: { uint8_t dummy = 0; return readU8(dummy) && readU8(dummy) && readU8(dummy) && readU8(dummy); }
                            case 6: return skipNormTable();
                            case 7: {
                                uint8_t cl = 0, ch = 0, st = 0, lo = 0;
                                if (!readU8(cl) || !readU8(ch) || !readU8(st) || !readU8(lo)) return false;
                                return st == 0 || skipNormTable();
                            }
                            case 8: { uint8_t dummy = 0; return readU8(dummy) && readU8(dummy); }
                            default: return false;
                        }
                    };
                    (void)checkNorm(0);
                    if (unsupportedType >= 0) {
                        return "该 MNN 模型的 tokenizer.mtok 使用了新版词表格式（normalizer type " + std::to_string(unsupportedType) + "），当前内置 MNN 引擎暂不支持，请在模型页改用对应 GGUF 版本";
                    }
                }
            }
        }
    }
    return {};
}
int SequenceLength(const std::string& text, size_t offset) {
    const auto first = static_cast<unsigned char>(text[offset]);
    if (first <= 0x7F) return 1;
    if (first >= 0xC2 && first <= 0xDF) return 2;
    if (first >= 0xE0 && first <= 0xEF) return 3;
    if (first >= 0xF0 && first <= 0xF4) return 4;
    return 0;
}
bool ValidSequence(const std::string& text, size_t offset, int length) {
    if (length == 1) return true;
    if (offset + length > text.size()) return false;
    const auto first = static_cast<unsigned char>(text[offset]);
    const auto second = static_cast<unsigned char>(text[offset + 1]);
    if (second < 0x80 || second > 0xBF) return false;
    if (first == 0xE0 && second < 0xA0) return false;
    if (first == 0xED && second > 0x9F) return false;
    if (first == 0xF0 && second < 0x90) return false;
    if (first == 0xF4 && second > 0x8F) return false;
    for (int i = 2; i < length; ++i) {
        const auto next = static_cast<unsigned char>(text[offset + i]);
        if (next < 0x80 || next > 0xBF) return false;
    }
    return true;
}
bool HasValidPrefix(const std::string& text, size_t offset, int length) {
    if (offset + 1 >= text.size()) return true;
    const auto first = static_cast<unsigned char>(text[offset]);
    const auto second = static_cast<unsigned char>(text[offset + 1]);
    if (second < 0x80 || second > 0xBF) return false;
    if (first == 0xE0 && second < 0xA0) return false;
    if (first == 0xED && second > 0x9F) return false;
    if (first == 0xF0 && second < 0x90) return false;
    if (first == 0xF4 && second > 0x8F) return false;
    for (size_t i = offset + 2; i < text.size() && i < offset + length; ++i) {
        const auto next = static_cast<unsigned char>(text[i]);
        if (next < 0x80 || next > 0xBF) return false;
    }
    return true;
}
class OutputProcessor : public std::streambuf {
public:
    explicit OutputProcessor(std::function<bool(const std::string&)> callback)
        : utf8_([this](const std::string& text) { return Emit(text); }), callback_(std::move(callback)) {}
protected:
    std::streamsize xsputn(const char* data, std::streamsize size) override { Feed(data, static_cast<size_t>(size)); return size; }
    int overflow(int value) override {
        if (value == traits_type::eof()) return traits_type::not_eof(value);
        const char data = static_cast<char>(value);
        return Feed(&data, 1) ? value : traits_type::eof();
    }
public:
    bool Feed(const char* data, size_t size) {
        if (ended_ || stopped_) return false;
        pending_.append(data, size);
        const auto marker = pending_.find(kEndMarker);
        if (marker != std::string::npos) {
            ended_ = true;
            const bool keepGoing = utf8_.Feed(pending_.data(), marker);
            pending_.clear(); utf8_.Finish(); return keepGoing;
        }
        size_t keep = 0;
        const size_t markerLength = sizeof(kEndMarker) - 1;
        const size_t limit = std::min(markerLength - 1, pending_.size());
        for (size_t length = 1; length <= limit; ++length) { if (pending_.compare(pending_.size() - length, length, kEndMarker, length) == 0) { keep = length; } }
        if (pending_.size() > keep) {
            const size_t count = pending_.size() - keep;
            if (!utf8_.Feed(pending_.data(), count)) { stopped_ = true; pending_.clear(); return false; }
            pending_.erase(0, count);
        }
        return !stopped_;
    }
    bool Finish(bool discardIncomplete = false) {
        if (!pending_.empty()) {
            if (!discardIncomplete) utf8_.Feed(pending_.data(), pending_.size());
            pending_.clear();
        }
        utf8_.Finish(discardIncomplete); return !stopped_;
    }
    bool ended() const { return ended_; }
    bool stopped() const { return stopped_; }
    const std::string& text() const { return text_; }
private:
    bool Emit(const std::string& text) {
        text_ += text;
        if (callback_ && !callback_(text)) { stopped_ = true; return false; }
        return true;
    }
    Utf8Chunker utf8_;
    std::function<bool(const std::string&)> callback_;
    std::string pending_;
    std::string text_;
    bool ended_ = false;
    bool stopped_ = false;
};
} // namespace
Utf8Chunker::Utf8Chunker(std::function<bool(const std::string&)> callback)
    : callback_(std::move(callback)) {}
bool Utf8Chunker::Emit(const std::string& text) { return text.empty() || !callback_ || callback_(text); }
bool Utf8Chunker::Feed(const char* data, size_t size) {
    pending_.append(data, size);
    std::string complete;
    size_t offset = 0;
    while (offset < pending_.size()) {
        const int length = SequenceLength(pending_, offset);
        if (length == 0) {
            complete += kReplacement;
            ++offset;
            continue;
        }
        if (offset + length > pending_.size()) {
            if (!HasValidPrefix(pending_, offset, length)) {
                complete += kReplacement;
                ++offset;
            }
            break;
        }
        if (!ValidSequence(pending_, offset, length)) {
            complete += kReplacement;
            ++offset;
            continue;
        }
        complete.append(pending_, offset, length);
        offset += length;
    }
    pending_.erase(0, offset);
    return Emit(complete);
}
bool Utf8Chunker::Finish(bool discardIncomplete) {
    if (!pending_.empty()) { pending_.clear(); return discardIncomplete || Emit(kReplacement); }
    return true;
}
bool LocalLlmSession::Load(const std::string& configPath, const std::string& cachePath,
                           int threadCount, int contextTokens, std::string& error,
                           bool useOpenCl) {
    std::lock_guard<std::mutex> lock(executionMutex_);
    cancelled_.store(false); error.clear();
    if (threadCount < 1 || threadCount > 16 || contextTokens < 512 || contextTokens > 65536) { error = "推理线程或上下文预算无效（支持 512–65536 tokens）"; return false; }
    std::error_code directoryError;
    std::filesystem::create_directories(cachePath, directoryError);
    if (directoryError || !std::filesystem::is_directory(cachePath)) { error = "无法创建 LLM 缓存目录"; return false; }
    if (auto missingErr = CheckMnnConfigFiles(configPath); !missingErr.empty()) { error = missingErr; return false; }
    auto tryLoadBackend = [&](const char* backendType, bool useMmap) -> bool {
        llm_.reset(MNN::Transformer::Llm::createLLM(configPath));
        if (!llm_) { error = "无法解析 MNN 模型配置，请确认 config.json 与 llm_config.json 格式完整"; return false; }
        std::ostringstream config;
        config << "{\"backend_type\":\"" << backendType << "\",\"thread_num\":" << threadCount
               << ",\"precision\":\"low\",\"memory\":\"low\""
               << ",\"async\":false,\"use_mmap\":" << (useMmap ? "true" : "false")
               << ",\"tmp_path\":" << JsonString(cachePath)
               << ",\"max_all_tokens\":" << contextTokens
               << ",\"presence_penalty\":1.5,\"repetition_penalty\":1.0"
               << ",\"reuse_kv\":true,\"prompt_cache\":true}";
        if (!llm_->set_config(config.str())) { error = "无法应用 MNN 运行配置"; llm_.reset(); return false; }
        if (!llm_->load()) { error = "MNN 模型加载失败（可能因模型格式与当前 MNN 运行时不兼容、文件不完整或可用内存不足）"; llm_.reset(); return false; }
        if (!llm_->set_config("{\"jinja\":{\"context\":{\"enable_thinking\":false}}}")) { error = "无法配置对话模板"; llm_.reset(); return false; }
        return true;
    };
    auto tryLoadWithMmapFallback = [&](const char* backendType) -> bool {
        if (tryLoadBackend(backendType, true)) return true;
        if (cancelled_.load()) return false;
        // Retry without mmap weight staging in case cache storage or external fused ops reject mmap.
        error.clear(); return tryLoadBackend(backendType, false);
    };
    activeOpenCl_ = false;
    if (useOpenCl) {
        if (tryLoadWithMmapFallback("opencl")) {
            activeOpenCl_ = true;
        } else if (!cancelled_.load()) {
            // Gracefully fall back to CPU when device OpenCL driver rejects the graph.
            error.clear();
            if (!tryLoadWithMmapFallback("cpu")) return false;
        } else { return false; }
    } else { if (!tryLoadWithMmapFallback("cpu")) return false; }
    contextTokens_ = contextTokens;
    if (!activeOpenCl_) {
        auto activation = llm_->getExecutor()->activte();
        llm_->tuning(MNN::Transformer::OP_ENCODER_NUMBER, {1, 5, 10, 20, 30, 50, 100});
    }
    if (cancelled_.load()) { error = "模型加载已取消"; llm_.reset(); return false; }
    conversationId_.clear(); return true;
}
void LocalLlmSession::Cancel() { cancelled_.store(true); }
void LocalLlmSession::Reset() {
    std::lock_guard<std::mutex> lock(executionMutex_);
    if (llm_) llm_->reset();
    conversationId_.clear();
}
int LocalLlmSession::PromptTokenCount(const ChatMessages& messages) { return static_cast<int>(llm_->tokenizer_encode(llm_->apply_chat_template(messages), !llm_->has_chat_template()).size()); }
std::string LocalLlmSession::RenderPrompt(const ChatMessages& messages) { return llm_->apply_chat_template(messages); }
void LocalLlmSession::RestoreStepState() {
    auto* context = llm_->getContext();
    if (context->status == MNN::Transformer::LlmStatus::MAX_TOKENS_FINISHED ||
        context->status == MNN::Transformer::LlmStatus::NORMAL_FINISHED) {
        // This prebuilt runtime marks each single-token call as a terminal step.
        const_cast<MNN::Transformer::LlmContext*>(context)->status = MNN::Transformer::LlmStatus::RUNNING;
    }
}
LlmResult LocalLlmSession::Generate(const LlmRequest& request,
                                    const std::function<bool(const std::string&)>& onToken,
                                    const std::function<void(int)>& onGenerated) {
    std::lock_guard<std::mutex> lock(executionMutex_);
    cancelled_.store(false);
    LlmResult result;
    if (!llm_) { result.error = "模型尚未加载"; return result; }
    if (request.messages.size() < 2 || request.messages.size() > 1002 || request.conversationId.empty() || request.messages.front().first != "system" ||
        request.messages.back().first != "user") {
        result.error = "对话必须以 system 开始，并以 user 消息结束"; return result;
    }
    for (size_t i = 1; i < request.messages.size(); ++i) {
        const char* expected = i % 2 == 1 ? "user" : "assistant";
        if (request.messages[i].first != expected || request.messages[i].second.empty()) { result.error = "对话中的用户和助手消息必须交替排列，且内容不能为空"; return result; }
    }
    if (request.maxNewTokens < 1 || request.maxNewTokens >= contextTokens_) { result.error = "输出长度必须小于上下文预算"; return result; }
    if (conversationId_ != request.conversationId || thinking_ != request.thinking) {
        llm_->reset();
        conversationId_ = request.conversationId; thinking_ = request.thinking;
        llm_->set_config(std::string("{\"jinja\":{\"context\":{\"enable_thinking\":") + (thinking_ ? "true" : "false") + "}}}");
    }
    {
        const float clampedTemp = std::clamp(request.temperature, 0.0f, 2.0f);
        const float clampedTopP = std::clamp(request.topP, 0.05f, 1.0f);
        const float clampedPenalty = std::clamp(request.repeatPenalty, 1.0f, 2.0f);
        std::ostringstream samplerCfg;
        if (clampedTemp <= 0.01f) {
            samplerCfg << "{\"sampler_type\":\"greedy\"}";
        } else {
            samplerCfg << "{\"sampler_type\":\"mixed\",\"temperature\":" << clampedTemp
                       << ",\"top_p\":" << clampedTopP
                       << ",\"repetition_penalty\":" << clampedPenalty << "}";
        }
        llm_->set_config(samplerCfg.str());
    }
    ChatMessages history = request.messages;
    // Coarse pre-filter using 5 bytes/token so UTF-8 Chinese (3 bytes/char, ~1 token/char)
    // is never dropped prematurely before the exact tokenizer check below.
    const size_t characterBudget = static_cast<size_t>(contextTokens_ - request.maxNewTokens) * 5;
    size_t estimatedCharacters = history.front().second.size() + 64;
    for (size_t i = 1; i < history.size(); ++i) estimatedCharacters += history[i].second.size() + 16;
    while (estimatedCharacters > characterBudget && history.size() > 2) {
        const size_t count = history.size() > 3 ? 2 : 1;
        for (size_t i = 0; i < count; ++i) estimatedCharacters -= history[1 + i].second.size() + 16;
        history.erase(history.begin() + 1, history.begin() + 1 + count); result.droppedMessages += static_cast<int>(count);
    }
    result.promptTokens = PromptTokenCount(history);
    while (result.promptTokens + request.maxNewTokens > contextTokens_ && history.size() > 2) {
        size_t count = 1;
        if (history.size() > 3 && history[1].first == "user" && history[2].first == "assistant") count = 2;
        history.erase(history.begin() + 1, history.begin() + 1 + count); result.droppedMessages += static_cast<int>(count); result.promptTokens = PromptTokenCount(history);
    }
    // Automatically clamp output budget below remaining context headroom so short messages
    // with system prompts never fail solely because maxNewTokens is close to contextTokens.
    const int maxAvail = contextTokens_ - result.promptTokens;
    if (maxAvail < 1) { result.error = "当前输入超过上下文预算，请缩短输入或新建会话"; return result; }
    const int effectiveMaxNewTokens = std::min(request.maxNewTokens, maxAvail);
    OutputProcessor output(onToken);
    std::ostream stream(&output);
    RestoreStepState();
    llm_->response(history, &stream, kEndMarker, 0);
    result.prefilledTokens = llm_->getContext()->prompt_len;
    const auto decodeStart = std::chrono::steady_clock::now();
    int generated = 0;
    while (!cancelled_.load() && !output.ended() && generated < effectiveMaxNewTokens) {
        const auto* context = llm_->getContext();
        if (context->status == MNN::Transformer::LlmStatus::INTERNAL_ERROR || context->status == MNN::Transformer::LlmStatus::TIMEOUT ||
            context->status == MNN::Transformer::LlmStatus::NOT_LOADED) {
            result.error = "LLM 推理引擎返回错误状态"; break;
        }
        if (llm_->stoped()) break;
        RestoreStepState();
        llm_->generate(1);
        ++generated;
        // MNN increments gen_seq_len before testing the end-of-sequence token.
        if (onGenerated && !llm_->stoped()) onGenerated(llm_->getContext()->gen_seq_len);
        if (output.stopped()) cancelled_.store(true);
    }
    output.Finish(cancelled_.load() || output.stopped());
    const auto* context = llm_->getContext();
    result.text = output.text();
    result.generatedTokens = std::max(0, context->gen_seq_len - (llm_->stoped() ? 1 : 0));
    result.decodedTokens = result.generatedTokens;
    result.prefillUs = context->prefill_us;
    // Include sampling and output delivery, not just the forward pass measured by MNN.
    result.decodeUs = std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now() - decodeStart).count();
    if (!result.error.empty()) {
        result.finish = LlmFinish::Error;
    } else if (context->status == MNN::Transformer::LlmStatus::INTERNAL_ERROR ||
               context->status == MNN::Transformer::LlmStatus::TIMEOUT) {
        result.finish = LlmFinish::Error; result.error = "LLM 推理中断，请重试";
    } else if (cancelled_.load() || output.stopped()) {
        result.finish = LlmFinish::Cancelled;
    } else if (output.ended() || llm_->stoped()) {
        result.finish = LlmFinish::Finished;
    } else { result.finish = LlmFinish::MaxTokens; }
    if (result.finish != LlmFinish::Error && !result.text.empty()) {
        history.emplace_back("assistant", result.text);
        llm_->syncPromptCache(history);
    }
    if (result.finish != LlmFinish::Finished) conversationId_.clear();
    return result;
}
} // namespace omni
