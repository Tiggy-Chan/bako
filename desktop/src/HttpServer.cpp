#include "HttpServer.h"

#include "json.hpp"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <map>
#include <sstream>
#include <vector>

namespace bako::desktop {
namespace {
using json = nlohmann::json;
constexpr size_t kMaxHttpRequestBytes = 8 * 1024 * 1024;
constexpr size_t kMaxHttpHeaderBytes = 64 * 1024;
struct RawHttpRequest {
    std::string method;
    std::string path;
    std::map<std::string, std::string> headers; // lowercased keys
    std::string body;
};
std::string ToLower(std::string s) {
    for (char& c : s) { if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a'); }
    return s;
}
std::string TrimAscii(const std::string& s) {
    size_t a = 0;
    while (a < s.size() && (s[a] == ' ' || s[a] == '\t' || s[a] == '\r' || s[a] == '\n')) ++a;
    size_t b = s.size();
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\r' || s[b - 1] == '\n')) --b;
    return s.substr(a, b - a);
}
const char* StatusReason(int code) {
    switch (code) {
        case 200: return "OK";
        case 202: return "Accepted";
        case 204: return "No Content";
        case 400: return "Bad Request";
        case 404: return "Not Found";
        case 405: return "Method Not Allowed";
        case 413: return "Payload Too Large";
        case 500: return "Internal Server Error";
        default:  return "OK";
    }
}
bool SendAll(int fd, const std::string& data) {
    size_t sent = 0;
    while (sent < data.size()) {
        const ssize_t n = ::send(fd, data.data() + sent, data.size() - sent, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}
bool IsLoopbackOrigin(const std::string& origin) {
    if (origin.empty()) return false;
    auto checkPrefix = [&](const char* prefix) {
        const size_t n = std::strlen(prefix);
        if (origin.size() < n || origin.compare(0, n, prefix) != 0) return false;
        if (origin.size() == n) return true;
        const char next = origin[n];
        return next == ':' || next == '/';
    };
    return checkPrefix("http://127.0.0.1") || checkPrefix("http://localhost") || checkPrefix("http://[::1]") ||
           checkPrefix("https://127.0.0.1") || checkPrefix("https://localhost") || checkPrefix("https://[::1]");
}
void WriteHttpResponse(int fd,
                       int statusCode,
                       const std::string& body,
                       const std::vector<std::pair<std::string, std::string>>& extraHeaders = {},
                       const std::string& requestOrigin = "") {
    std::ostringstream oss;
    oss << "HTTP/1.1 " << statusCode << " " << StatusReason(statusCode) << "\r\n";
    if (IsLoopbackOrigin(requestOrigin)) {
        oss << "Access-Control-Allow-Origin: " << requestOrigin << "\r\n";
        oss << "Vary: Origin\r\n";
    }
    oss << "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n";
    oss << "Access-Control-Allow-Headers: Content-Type, Authorization, Mcp-Session-Id, MCP-Protocol-Version\r\n";
    oss << "Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n";
    for (const auto& [k, v] : extraHeaders) { oss << k << ": " << v << "\r\n"; }
    if (!body.empty()) { oss << "Content-Type: application/json; charset=utf-8\r\n"; }
    oss << "Content-Length: " << body.size() << "\r\n";
    oss << "Connection: close\r\n\r\n";
    oss << body;
    SendAll(fd, oss.str());
}
// Strict hex parser + subtraction bounds check (immune to 64-bit size_t wraparound & negative stoul).
bool DecodeChunked(const std::string& raw, std::string& decoded, bool& malformed) {
    decoded.clear();
    malformed = false;
    size_t pos = 0;
    while (pos < raw.size()) {
        const size_t crlf = raw.find("\r\n", pos);
        if (crlf == std::string::npos) return false;
        std::string sizeHex = raw.substr(pos, crlf - pos);
        const size_t semi = sizeHex.find(';');
        if (semi != std::string::npos) sizeHex.resize(semi);
        sizeHex = TrimAscii(sizeHex);
        if (sizeHex.empty() || sizeHex.size() > 8) { malformed = true; return false; }
        size_t chunkLen = 0;
        for (char ch : sizeHex) {
            size_t digit = 0;
            if (ch >= '0' && ch <= '9') digit = static_cast<size_t>(ch - '0');
            else if (ch >= 'a' && ch <= 'f') digit = static_cast<size_t>(10 + (ch - 'a'));
            else if (ch >= 'A' && ch <= 'F') digit = static_cast<size_t>(10 + (ch - 'A'));
            else { malformed = true; return false; }
            chunkLen = (chunkLen << 4) | digit;
            if (chunkLen > kMaxHttpRequestBytes) { malformed = true; return false; }
        }
        pos = crlf + 2;
        if (chunkLen == 0) return true;
        if (chunkLen > kMaxHttpRequestBytes - decoded.size()) { malformed = true; return false; }
        if (raw.size() - pos < chunkLen + 2) return false;
        if (raw[pos + chunkLen] != '\r' || raw[pos + chunkLen + 1] != '\n') { malformed = true; return false; }
        decoded.append(raw, pos, chunkLen); pos += chunkLen + 2;
    }
    return false;
}
bool ReadHttpRequest(int fd, RawHttpRequest& outReq, int& outErrStatus) {
    outErrStatus = 400;
    std::string buf;
    char tmp[4096];
    size_t headerEnd = std::string::npos;
    while (headerEnd == std::string::npos) {
        struct pollfd pfd{};
        pfd.fd = fd; pfd.events = POLLIN;
        const int pr = ::poll(&pfd, 1, 5000);
        if (pr <= 0) return false;
        const ssize_t n = ::recv(fd, tmp, sizeof(tmp), 0);
        if (n <= 0) return false;
        buf.append(tmp, static_cast<size_t>(n)); headerEnd = buf.find("\r\n\r\n");
        if (headerEnd == std::string::npos && buf.size() > kMaxHttpHeaderBytes) { outErrStatus = 413; return false; }
    }
    const std::string headerBlock = buf.substr(0, headerEnd);
    std::istringstream hs(headerBlock);
    std::string requestLine;
    if (!std::getline(hs, requestLine)) return false;
    if (!requestLine.empty() && requestLine.back() == '\r') requestLine.pop_back();
    {
        std::istringstream rl(requestLine);
        std::string version;
        if (!(rl >> outReq.method >> outReq.path >> version)) return false;
        const size_t q = outReq.path.find('?');
        if (q != std::string::npos) outReq.path.resize(q);
    }
    std::string line;
    while (std::getline(hs, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        const size_t colon = line.find(':');
        if (colon == std::string::npos) continue;
        outReq.headers[ToLower(TrimAscii(line.substr(0, colon)))] = TrimAscii(line.substr(colon + 1));
    }
    std::string bodyBuf = buf.substr(headerEnd + 4);
    const auto teIt = outReq.headers.find("transfer-encoding");
    const bool isChunked = (teIt != outReq.headers.end() && ToLower(teIt->second).find("chunked") != std::string::npos);
    if (isChunked) {
        std::string decoded;
        bool malformed = false;
        while (!DecodeChunked(bodyBuf, decoded, malformed)) {
            if (malformed) { outErrStatus = 400; return false; }
            if (bodyBuf.size() > kMaxHttpRequestBytes) { outErrStatus = 413; return false; }
            struct pollfd pfd{};
            pfd.fd = fd; pfd.events = POLLIN;
            const int pr = ::poll(&pfd, 1, 5000);
            if (pr <= 0) return false;
            const ssize_t n = ::recv(fd, tmp, sizeof(tmp), 0);
            if (n <= 0) return false;
            bodyBuf.append(tmp, static_cast<size_t>(n));
        }
        outReq.body = std::move(decoded); return true;
    }
    size_t contentLength = 0;
    const auto clIt = outReq.headers.find("content-length");
    if (clIt != outReq.headers.end()) {
        try {
            contentLength = std::stoul(clIt->second);
        } catch (...) {
            return false;
        }
        if (contentLength > kMaxHttpRequestBytes) { outErrStatus = 413; return false; }
    }
    while (bodyBuf.size() < contentLength) {
        struct pollfd pfd{};
        pfd.fd = fd; pfd.events = POLLIN;
        const int pr = ::poll(&pfd, 1, 5000);
        if (pr <= 0) return false;
        const ssize_t n = ::recv(fd, tmp, sizeof(tmp), 0);
        if (n <= 0) return false;
        bodyBuf.append(tmp, static_cast<size_t>(n));
    }
    if (bodyBuf.size() > contentLength) bodyBuf.resize(contentLength);
    outReq.body = std::move(bodyBuf); return true;
}
int ParseReasoningEffort(const std::string& raw) {
    const std::string lower = ToLower(raw);
    if (lower == "low") return 1;
    if (lower == "medium") return 2;
    if (lower == "high") return 3;
    if (lower == "xhigh" || lower == "max") return 4;
    return 0;
}
} // namespace
HttpServer::HttpServer(std::string host, uint16_t port, ServerRuntimeInfo runtimeInfo, omni::LlamaChatSession* chatSession)
    : host_(std::move(host)),
      port_(port),
      runtimeInfo_(runtimeInfo),
      chatSession_(chatSession),
      mcp_(std::move(runtimeInfo)) {}
HttpServer::~HttpServer() {
    Stop();
    if (listenFd_ >= 0) {
        ::close(listenFd_);
        listenFd_ = -1;
    }
}
void HttpServer::Stop() { stopRequested_.store(true); }
bool HttpServer::Run(std::string& outError) {
    listenFd_ = ::socket(AF_INET, SOCK_STREAM, 0);
    if (listenFd_ < 0) { outError = std::string("socket() failed: ") + std::strerror(errno); return false; }
    int opt = 1;
    ::setsockopt(listenFd_, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    sockaddr_in addr{};
    addr.sin_family = AF_INET; addr.sin_port = htons(port_);
    if (::inet_pton(AF_INET, host_.c_str(), &addr.sin_addr) != 1) {
        outError = "Invalid bind IPv4 host address: " + host_;
        ::close(listenFd_);
        listenFd_ = -1; return false;
    }
    if (::bind(listenFd_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        outError = "bind(" + host_ + ":" + std::to_string(port_) + ") failed: " + std::strerror(errno);
        ::close(listenFd_);
        listenFd_ = -1; return false;
    }
    if (::listen(listenFd_, 32) != 0) {
        outError = std::string("listen() failed: ") + std::strerror(errno);
        ::close(listenFd_);
        listenFd_ = -1; return false;
    }
    std::fprintf(stderr, "[bako-desktop] listening on http://%s:%u (backend=%s%s%s, workspace=%s, model=%s)\n", host_.c_str(), static_cast<unsigned>(port_),
        runtimeInfo_.backend.c_str(), runtimeInfo_.gpuDevice.empty() ? "" : ":", runtimeInfo_.gpuDevice.c_str(), runtimeInfo_.workspaceRoot.c_str(),
        runtimeInfo_.modelLoaded ? runtimeInfo_.modelName.c_str() : "none");
    std::fflush(stderr);
    while (!stopRequested_.load()) {
        struct pollfd pfd{};
        pfd.fd = listenFd_; pfd.events = POLLIN;
        const int pr = ::poll(&pfd, 1, 200);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;
        sockaddr_in clientAddr{};
        socklen_t clientLen = sizeof(clientAddr);
        const int clientFd = ::accept(listenFd_, reinterpret_cast<sockaddr*>(&clientAddr), &clientLen);
        if (clientFd < 0) {
            if (errno == EINTR) continue;
            continue;
        }
        HandleClient(clientFd);
        ::close(clientFd);
    }
    ::close(listenFd_);
    listenFd_ = -1; return true;
}
void HttpServer::HandleClient(int clientFd) {
    RawHttpRequest req;
    int errStatus = 400;
    if (!ReadHttpRequest(clientFd, req, errStatus)) {
        WriteHttpResponse(clientFd, errStatus, json{{"error", "Invalid HTTP request"}}.dump());
        return;
    }
    const std::string origin = req.headers.count("origin") ? req.headers["origin"] : "";
    if (!origin.empty() && !IsLoopbackOrigin(origin)) {
        WriteHttpResponse(clientFd, 403, json{{"error", "Cross-origin browser requests are forbidden"}}.dump());
        return;
    }
    if (req.method == "OPTIONS") {
        WriteHttpResponse(clientFd, 204, "", {}, origin);
        return;
    }
    if (req.method == "GET" && req.path == "/health") {
        json body = {
            {"status", "ok"},
            {"service", "bako-desktop"},
            {"version", runtimeInfo_.version},
            {"platform", runtimeInfo_.platform},
            {"backend", runtimeInfo_.backend},
            {"gpu_device", runtimeInfo_.gpuDevice},
            {"model_loaded", runtimeInfo_.modelLoaded},
            {"model", runtimeInfo_.modelLoaded ? runtimeInfo_.modelName : ""},
            {"effective_context", runtimeInfo_.effectiveContext},
            {"workspace", runtimeInfo_.workspaceRoot.string()},
        };
        WriteHttpResponse(clientFd, 200, body.dump());
        return;
    }
    if (req.method == "GET" && req.path == "/v1/models") {
        json data = json::array();
        if (runtimeInfo_.modelLoaded) {
            data.push_back({
                {"id", runtimeInfo_.modelName},
                {"object", "model"},
                {"owned_by", "bako-local"},
                {"backend", runtimeInfo_.backend},
                {"context_window", runtimeInfo_.effectiveContext},
            });
        }
        WriteHttpResponse(clientFd, 200, json{{"object", "list"}, {"data", data}}.dump());
        return;
    }
    if (req.method == "POST" && req.path == "/v1/chat/completions") {
        if (!runtimeInfo_.modelLoaded || chatSession_ == nullptr) {
            WriteHttpResponse(
                clientFd,
                400,
                json{{"error", {
                    {"message", "No GGUF model loaded. Start bako-desktop serve with --model <path.gguf>."},
                    {"type", "invalid_request_error"},
                }}}.dump());
            return;
        }
        json payload;
        try {
            payload = json::parse(req.body);
        } catch (const std::exception& e) {
            WriteHttpResponse(clientFd, 400, json{{"error", {{"message", std::string("Invalid JSON: ") + e.what()}, {"type", "invalid_request_error"}}}}.dump());
            return;
        }
        if (!payload.is_object() || !payload.contains("messages") || !payload["messages"].is_array()) {
            WriteHttpResponse(clientFd, 400, json{{"error", {{"message", "Missing required 'messages' array"}, {"type", "invalid_request_error"}}}}.dump());
            return;
        }
        omni::LlamaChatRequest chatReq;
        chatReq.conversationId = payload.value("conversation_id", std::string("http-default"));
        chatReq.maxNewTokens = std::clamp(payload.value("max_tokens", 512), 1, std::max(1, runtimeInfo_.effectiveContext - 64));
        chatReq.temperature = payload.value("temperature", 0.7f); chatReq.topP = payload.value("top_p", 0.9f); chatReq.topK = payload.value("top_k", 40);
        chatReq.repeatPenalty = payload.value("repeat_penalty", 1.1f);
        if (payload.contains("reasoning_effort") && payload["reasoning_effort"].is_string()) { chatReq.reasoningEffort = ParseReasoningEffort(payload["reasoning_effort"].get<std::string>()); }
        for (const auto& m : payload["messages"]) {
            if (!m.is_object()) continue;
            const std::string role = m.value("role", std::string("user"));
            std::string content;
            if (m.contains("content") && m["content"].is_string()) { content = m["content"].get<std::string>(); }
            chatReq.messages.emplace_back(role, content);
        }
        if (chatReq.messages.empty() || chatReq.messages.front().first != "system") { chatReq.messages.insert(chatReq.messages.begin(), {"system", "You are Bako, a helpful local AI assistant."}); }
        if (chatReq.messages.back().first != "user") {
            WriteHttpResponse(clientFd, 400, json{{"error", {{"message", "The last message must have role 'user'"}, {"type", "invalid_request_error"}}}}.dump());
            return;
        }
        omni::LlamaChatResult gen;
        {
            std::lock_guard<std::mutex> lock(chatMutex_);
            gen = chatSession_->Generate(chatReq, nullptr);
        }
        if (gen.finish == omni::LlamaChatFinish::Error) {
            WriteHttpResponse(clientFd, 500, json{{"error", {{"message", gen.error}, {"type", "server_error"}}}}.dump());
            return;
        }
        const auto created = std::chrono::duration_cast<std::chrono::seconds>(std::chrono::system_clock::now().time_since_epoch()).count();
        const std::string finishReason = (gen.finish == omni::LlamaChatFinish::MaxTokens) ? "length" : "stop";
        json resp = {
            {"id", "chatcmpl-bako-" + std::to_string(created)},
            {"object", "chat.completion"},
            {"created", created},
            {"model", runtimeInfo_.modelName},
            {"choices", json::array({
                {
                    {"index", 0},
                    {"message", {{"role", "assistant"}, {"content", gen.text}}},
                    {"finish_reason", finishReason},
                },
            })},
            {"usage", {
                {"prompt_tokens", gen.promptTokens},
                {"completion_tokens", gen.generatedTokens},
                {"total_tokens", gen.promptTokens + gen.generatedTokens},
            }},
        };
        WriteHttpResponse(clientFd, 200, resp.dump());
        return;
    }
    if (req.path == "/mcp") {
        if (req.method == "POST") {
            const auto out = mcp_.HandlePost(req.body);
            WriteHttpResponse(clientFd, out.statusCode, out.body, out.headers);
            return;
        }
        if (req.method == "DELETE") {
            const auto it = req.headers.find("mcp-session-id");
            if (it != req.headers.end()) mcp_.CloseSession(it->second);
            WriteHttpResponse(clientFd, 204, "");
            return;
        }
        WriteHttpResponse(clientFd, 405, json{{"error", "Method not allowed on /mcp"}}.dump());
        return;
    }
    WriteHttpResponse(clientFd, 404, json{{"error", "Not found: " + req.path}}.dump());
}
} // namespace bako::desktop
