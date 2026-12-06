#pragma once

#include <bako/LlamaChatSession.h>

#include <filesystem>
#include <mutex>
#include <string>
#include <unordered_set>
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
    ServerRuntimeInfo runtimeInfo_;
    std::mutex sessionMutex_;
    std::unordered_set<std::string> sessions_;
    uint64_t sessionCounter_ = 0;

    std::string CreateSessionId();
};

} // namespace bako::desktop
