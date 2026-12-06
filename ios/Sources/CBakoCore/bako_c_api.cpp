#include "bako_c_api.h"

#include <bako/LlamaChatSession.h>
#include <bako/LlamaRuntimePlan.h>

#include <algorithm>
#include <cstring>
#include <exception>
#include <new>
#include <string>

struct bako_chat_session {
    omni::LlamaChatSession impl;
};

namespace {

void CopyCString(char* dst, size_t dstSize, const std::string& src) noexcept {
    if (dst == nullptr || dstSize == 0) return;
    const size_t n = std::min(dstSize - 1, src.size());
    if (n > 0) std::memcpy(dst, src.data(), n);
    dst[n] = '\0';
}

} // namespace

extern "C" {

bako_chat_session_t* bako_chat_create(void) {
    try {
        return new (std::nothrow) bako_chat_session();
    } catch (...) {
        return nullptr;
    }
}

void bako_chat_destroy(bako_chat_session_t* session) {
    delete session;
}

bool bako_chat_probe_backends(bako_backend_caps_t* out_caps) {
    if (out_caps == nullptr) return false;
    std::memset(out_caps, 0, sizeof(*out_caps));
    try {
        const auto caps = omni::LlamaChatSession::ProbeBackends();
        out_caps->has_metal = caps.hasMetal;
        out_caps->has_runtime_gpu = omni::LlamaChatSession::HasRuntimeGpuDevice();
        out_caps->recommended_threads = caps.recommendedThreads;
        CopyCString(out_caps->gpu_device_name,
                    sizeof(out_caps->gpu_device_name),
                    omni::LlamaChatSession::RuntimeGpuDeviceName());
        return true;
    } catch (...) {
        return false;
    }
}

int32_t bako_plan_thinking_budget(int32_t max_new_tokens,
                                  int32_t requested_budget,
                                  int32_t reasoning_effort) {
    const auto effort = omni::plan::ClampReasoningEffort(reasoning_effort);
    return omni::plan::ComputeEffectiveThinkingBudget(max_new_tokens, requested_budget, effort);
}

bool bako_plan_is_split_gguf(const char* model_path,
                             int32_t* out_shard_index,
                             int32_t* out_total_shards) {
    if (model_path == nullptr) return false;
    try {
        const auto info = omni::plan::ParseSplitGgufPath(model_path);
        if (out_shard_index != nullptr) *out_shard_index = info.shardIndex;
        if (out_total_shards != nullptr) *out_total_shards = info.totalShards;
        return info.isSplit;
    } catch (...) {
        return false;
    }
}

bool bako_chat_load(bako_chat_session_t* session,
                    const char* model_path,
                    int32_t thread_count,
                    int32_t context_tokens,
                    int32_t kv_quant_mode,
                    int32_t backend_pref,
                    char* error_buf,
                    size_t error_buf_size) {
    if (error_buf != nullptr && error_buf_size > 0) error_buf[0] = '\0';
    if (session == nullptr || model_path == nullptr || model_path[0] == '\0') {
        CopyCString(error_buf, error_buf_size, "Invalid session or model path");
        return false;
    }
    try {
        std::string err;
        const bool ok = session->impl.Load(
            model_path,
            thread_count,
            context_tokens,
            err,
            kv_quant_mode,
            backend_pref);
        if (!ok) CopyCString(error_buf, error_buf_size, err);
        return ok;
    } catch (const std::exception& e) {
        CopyCString(error_buf, error_buf_size, e.what());
        return false;
    } catch (...) {
        CopyCString(error_buf, error_buf_size, "Unknown native error during model load");
        return false;
    }
}

int32_t bako_chat_effective_context(const bako_chat_session_t* session) {
    return session != nullptr ? session->impl.EffectiveContextTokens() : 0;
}

void bako_chat_active_backend_label(const bako_chat_session_t* session,
                                    char* out_buf,
                                    size_t out_buf_size) {
    if (out_buf == nullptr || out_buf_size == 0) return;
    out_buf[0] = '\0';
    if (session == nullptr) return;
    try {
        CopyCString(out_buf, out_buf_size, session->impl.ActiveBackendLabel());
    } catch (...) {
        out_buf[0] = '\0';
    }
}

bool bako_chat_generate(bako_chat_session_t* session,
                        const bako_generate_params_t* params,
                        bako_token_callback_t on_token,
                        void* user_data,
                        bako_generate_result_t* out_result) {
    if (out_result != nullptr) {
        std::memset(out_result, 0, sizeof(*out_result));
        out_result->finish_code = BAKO_FINISH_ERROR;
    }
    if (session == nullptr || params == nullptr || params->messages == nullptr || params->message_count < 2) {
        if (out_result != nullptr) {
            CopyCString(out_result->error_message, sizeof(out_result->error_message), "Invalid generation parameters");
        }
        return false;
    }

    try {
        omni::LlamaChatRequest req;
        req.conversationId = (params->conversation_id != nullptr && params->conversation_id[0] != '\0')
            ? std::string(params->conversation_id)
            : std::string("ios-default");
        req.maxNewTokens = params->max_new_tokens > 0 ? params->max_new_tokens : 512;
        req.reasoningEffort = params->reasoning_effort;
        req.thinkingBudgetTokens = params->thinking_budget_tokens;
        req.temperature = params->temperature;
        req.topP = params->top_p > 0.0f ? params->top_p : 0.9f;
        req.topK = params->top_k > 0 ? params->top_k : 40;
        req.repeatPenalty = params->repeat_penalty >= 1.0f ? params->repeat_penalty : 1.1f;

        req.messages.reserve(params->message_count);
        for (size_t i = 0; i < params->message_count; ++i) {
            const char* role = params->messages[i].role ? params->messages[i].role : "user";
            const char* content = params->messages[i].content ? params->messages[i].content : "";
            req.messages.emplace_back(role, content);
        }

        const auto res = session->impl.Generate(
            req,
            [on_token, user_data](const std::string& piece) -> bool {
                if (on_token == nullptr) return true;
                return on_token(piece.c_str(), user_data);
            });

        if (out_result != nullptr) {
            out_result->finish_code = static_cast<bako_finish_code_t>(res.finish);
            out_result->prompt_tokens = res.promptTokens;
            out_result->generated_tokens = res.generatedTokens;
            out_result->dropped_messages = res.droppedMessages;
            out_result->prefill_us = res.prefillUs;
            out_result->decode_us = res.decodeUs;
            CopyCString(out_result->error_message, sizeof(out_result->error_message), res.error);
        }
        return res.finish != omni::LlamaChatFinish::Error;
    } catch (const std::exception& e) {
        if (out_result != nullptr) {
            CopyCString(out_result->error_message, sizeof(out_result->error_message), e.what());
        }
        return false;
    } catch (...) {
        if (out_result != nullptr) {
            CopyCString(out_result->error_message, sizeof(out_result->error_message), "Unknown native error during generation");
        }
        return false;
    }
}

void bako_chat_cancel(bako_chat_session_t* session) {
    if (session != nullptr) session->impl.Cancel();
}

void bako_chat_reset(bako_chat_session_t* session) {
    if (session != nullptr) session->impl.Reset();
}

} // extern "C"
