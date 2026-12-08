#pragma once

#include <bako/LlamaChatSession.h>

#include <chrono>
#include <filesystem>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace bako::desktop {
struct ServerRuntimeInfo {
    std::string version = "0.1.0";
    std::string platform = "macos";
    std::string backend = "cpu";
    std::string gpuDevice;
    bool modelLoaded = false;
    std::string modelName;
    int effectiveContext = 0;
    std::filesystem::path workspaceRoot;
};
struct McpHttpResponse {
    int statusCode = 200;
    std::string body;
    std::vector<std::pair<std::string, std::string>> headers;
};
class McpHandler {
public:
    explicit McpHandler(ServerRuntimeInfo runtimeInfo);
    McpHttpResponse HandlePost(const std::string& rawBody);
    void CloseSession(const std::string& sessionId);
private:
    static constexpr size_t kMaxSessions = 128;
    ServerRuntimeInfo runtimeInfo_;
    std::mutex sessionMutex_;
    std::unordered_map<std::string, std::chrono::steady_clock::time_point> sessions_;
    uint64_t sessionCounter_ = 0;
    std::string CreateSessionId();
};
} // namespace bako::desktop
