#pragma once

#include <cstdarg>
#include <cstdio>
#include <cstring>

#if defined(__ANDROID__)
#include <android/log.h>
#endif

namespace bako::log {

enum class Level {
    Info,
    Warn,
    Error,
};

#if defined(__GNUC__) || defined(__clang__)
__attribute__((format(printf, 3, 4)))
#endif
inline void Print(Level level, const char* tag, const char* fmt, ...) noexcept {
    if (fmt == nullptr) return;
    const char* safeTag = (tag != nullptr && tag[0] != '\0') ? tag : "BakoCore";
    char buf[2048];
    va_list args;
    va_start(args, fmt);
    const int written = std::vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    if (written < 0) return;

    size_t len = (written >= static_cast<int>(sizeof(buf))) ? (sizeof(buf) - 1) : static_cast<size_t>(written);
    while (len > 0 && (buf[len - 1] == '\n' || buf[len - 1] == '\r')) {
        buf[--len] = '\0';
    }
    if (len == 0) return;

#if defined(__ANDROID__)
    const int prio = (level == Level::Error) ? ANDROID_LOG_ERROR
                   : (level == Level::Warn)  ? ANDROID_LOG_WARN
                                             : ANDROID_LOG_INFO;
    __android_log_print(prio, safeTag, "%s", buf);
#else
    const char prefix = (level == Level::Error) ? 'E'
                      : (level == Level::Warn)  ? 'W'
                                                : 'I';
    std::fprintf(stderr, "[%c/%s] %s\n", prefix, safeTag, buf);
#endif
}

} // namespace bako::log

#define BAKO_LOGI(tag, ...) ::bako::log::Print(::bako::log::Level::Info, (tag), __VA_ARGS__)
#define BAKO_LOGW(tag, ...) ::bako::log::Print(::bako::log::Level::Warn, (tag), __VA_ARGS__)
#define BAKO_LOGE(tag, ...) ::bako::log::Print(::bako::log::Level::Error, (tag), __VA_ARGS__)
