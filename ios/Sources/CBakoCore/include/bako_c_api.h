#ifndef BAKO_C_API_H
#define BAKO_C_API_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct bako_chat_session bako_chat_session_t;

typedef enum bako_backend_pref {
    BAKO_BACKEND_AUTO = 0,
    BAKO_BACKEND_CPU = 1,
    BAKO_BACKEND_METAL = 6,
} bako_backend_pref_t;

typedef enum bako_finish_code {
    BAKO_FINISH_FINISHED = 0,
    BAKO_FINISH_CANCELLED = 1,
    BAKO_FINISH_MAX_TOKENS = 2,
    BAKO_FINISH_ERROR = 3,
} bako_finish_code_t;

typedef struct bako_backend_caps {
    bool has_metal;
    bool has_runtime_gpu;
    int32_t recommended_threads;
    char gpu_device_name[128];
} bako_backend_caps_t;

typedef struct bako_chat_message {
    const char* role;
    const char* content;
} bako_chat_message_t;

typedef struct bako_generate_params {
    const char* conversation_id;
    const bako_chat_message_t* messages;
    size_t message_count;
    int32_t max_new_tokens;
    int32_t reasoning_effort;       // 0=off, 1=low, 2=medium, 3=high, 4=xhigh
    int32_t thinking_budget_tokens; // 0 = automatic tier guard
    float temperature;
    float top_p;
    int32_t top_k;
    float repeat_penalty;
} bako_generate_params_t;

typedef struct bako_generate_result {
    bako_finish_code_t finish_code;
    int32_t prompt_tokens;
    int32_t generated_tokens;
    int32_t dropped_messages;
    int64_t prefill_us;
    int64_t decode_us;
    char error_message[256];
} bako_generate_result_t;

typedef bool (*bako_token_callback_t)(const char* utf8_piece, void* user_data);

bako_chat_session_t* bako_chat_create(void);
void bako_chat_destroy(bako_chat_session_t* session);

bool bako_chat_probe_backends(bako_backend_caps_t* out_caps);

int32_t bako_plan_thinking_budget(int32_t max_new_tokens,
                                  int32_t requested_budget,
                                  int32_t reasoning_effort);
bool bako_plan_is_split_gguf(const char* model_path,
                             int32_t* out_shard_index,
                             int32_t* out_total_shards);

bool bako_chat_load(bako_chat_session_t* session,
                    const char* model_path,
                    int32_t thread_count,
                    int32_t context_tokens,
                    int32_t kv_quant_mode,
                    int32_t backend_pref,
                    char* error_buf,
                    size_t error_buf_size);

int32_t bako_chat_effective_context(const bako_chat_session_t* session);
void bako_chat_active_backend_label(const bako_chat_session_t* session,
                                    char* out_buf,
                                    size_t out_buf_size);

bool bako_chat_generate(bako_chat_session_t* session,
                        const bako_generate_params_t* params,
                        bako_token_callback_t on_token,
                        void* user_data,
                        bako_generate_result_t* out_result);

void bako_chat_cancel(bako_chat_session_t* session);
void bako_chat_reset(bako_chat_session_t* session);

#ifdef __cplusplus
} // extern "C"
#endif

#endif // BAKO_C_API_H
