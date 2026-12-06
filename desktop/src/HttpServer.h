#pragma once

#include "McpHandler.h"

#include <bako/LlamaChatSession.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

namespace bako::desktop {

class HttpServer {
public:
    HttpServer(std::string host,
               uint16_t port,
               ServerRuntimeInfo runtimeInfo,
               omni::LlamaChatSession* chatSession = nullptr);
    ~HttpServer();

    HttpServer(const HttpServer&) = delete;
    HttpServer& operator=(const HttpServer&) = delete;

    // Starts listening and runs until Stop() is called.
    bool Run(std::string& outError);
    void Stop();

private:
    std::string host_;
    uint16_t port_;
    ServerRuntimeInfo runtimeInfo_;
    omni::LlamaChatSession* chatSession_ = nullptr;
    std::mutex chatMutex_;
    McpHandler mcp_;
    std::atomic<bool> stopRequested_{false};
    int listenFd_ = -1;

    void HandleClient(int clientFd);
};

} // namespace bako::desktop
