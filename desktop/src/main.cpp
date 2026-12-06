#include "HttpServer.h"
#include "WorkspaceOps.h"

#include <bako/LlamaChatSession.h>
#include <bako/LlamaRuntimePlan.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <string>
#include <vector>

namespace {

std::atomic<omni::LlamaChatSession*> gActiveChat{nullptr};
std::atomic<bako::desktop::HttpServer*> gActiveServer{nullptr};

void HandleSignal(int) {
    if (auto* chat = gActiveChat.load()) chat->Cancel();
    if (auto* srv = gActiveServer.load()) srv->Stop();
}

std::string ToLower(std::string s) {
    for (char& c : s) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return s;
}

int ParseEffortArg(const std::string& raw, bool& ok) {
    const std::string v = ToLower(raw);
    ok = true;
    if (v == "off" || v == "none" || v == "0") return 0;
    if (v == "low" || v == "1") return 1;
    if (v == "medium" || v == "2") return 2;
    if (v == "high" || v == "3") return 3;
    if (v == "xhigh" || v == "max" || v == "4") return 4;
    ok = false;
    return 0;
}

int ParseBackendPref(const std::string& raw, bool& ok) {
    const std::string v = ToLower(raw);
    ok = true;
    if (v == "auto") return static_cast<int>(omni::GgufBackendPref::Auto);
    if (v == "cpu") return static_cast<int>(omni::GgufBackendPref::Cpu);
    if (v == "metal") return static_cast<int>(omni::GgufBackendPref::Metal);
    ok = false;
    return static_cast<int>(omni::GgufBackendPref::Auto);
}

std::string HostPlatformTag() {
#if defined(__APPLE__)
    return "macos";
#elif defined(__linux__)
    return "linux";
#else
    return "desktop";
#endif
}

void PrintUsage() {
    std::fprintf(stderr,
        "bako-desktop 0.1.0 - Native local AI CLI & Streamable HTTP MCP Server\n"
        "\n"
        "Usage:\n"
        "  bako-desktop --self-test\n"
        "  bako-desktop chat --model <path.gguf> --prompt <text> [options]\n"
        "  bako-desktop serve --workspace <dir> [options]\n"
        "\n"
        "Chat options:\n"
        "  --model <path.gguf>        Local GGUF model file (required)\n"
        "  --prompt <text>            User prompt (required)\n"
        "  --system <text>            System prompt (default: helpful assistant)\n"
        "  --effort <level>           off | low | medium | high | xhigh (default: off)\n"
        "  --ctx <tokens>             Context window tokens (default: 8192)\n"
        "  --max-tokens <n>           Max generated tokens (default: 1024)\n"
        "  --threads <n>              CPU thread count (default: auto)\n"
        "  --backend <mode>           auto | metal | cpu (default: auto)\n"
        "  --temperature <float>      Sampling temperature (default: 0.7)\n"
        "\n"
        "Serve options:\n"
        "  --workspace <dir>          Sandboxed code workspace root (default: current dir)\n"
        "  --host <ipv4>              Bind IPv4 address (default: 127.0.0.1)\n"
        "  --port <port>              TCP listen port (default: 11435)\n"
        "  --model <path.gguf>        Optional GGUF model to preload for /v1/chat/completions\n"
        "  --ctx <tokens>             Context window tokens when --model is set (default: 8192)\n"
        "  --threads <n>              CPU thread count (default: auto)\n"
        "  --backend <mode>           auto | metal | cpu (default: auto)\n");
}

int RunSelfTest() {
    std::printf("=== bako-desktop self-test ===\n");

    // 1. Backend probe
    const auto caps = omni::LlamaChatSession::ProbeBackends();
    const bool hasGpu = omni::LlamaChatSession::HasRuntimeGpuDevice();
    const std::string gpuName = omni::LlamaChatSession::RuntimeGpuDeviceName();
    std::printf("[PASS] Backend probe: platform=%s metal=%d gpu=%d device=\"%s\" recommendedThreads=%d\n",
                HostPlatformTag().c_str(),
                caps.hasMetal ? 1 : 0,
                hasGpu ? 1 : 0,
                gpuName.c_str(),
                caps.recommendedThreads);

    // 2. LlamaRuntimePlan invariants check
    using namespace omni::plan;
    const auto splitOk = ParseSplitGgufPath("Qwen4-35B-A3B-00001-of-00002.gguf");
    const auto splitBad = ParseSplitGgufPath("model-00003-of-00002.gguf");
    if (!splitOk.isSplit || splitOk.shardIndex != 1 || splitOk.totalShards != 2 || splitBad.isSplit) {
        std::fprintf(stderr, "[FAIL] ParseSplitGgufPath invariant failed\n");
        return 1;
    }
    const auto hexPlan = PlanHexagonOffload({4, 10200ULL * kMiB, 10200ULL * kMiB, 40, 256, true, true});
    if (!hexPlan.valid || hexPlan.neededSessions != 4 || hexPlan.nGpuLayers != -1 || hexPlan.spillDenseToOpenCl) {
        std::fprintf(stderr, "[FAIL] PlanHexagonOffload invariant failed\n");
        return 1;
    }
    const int budget = ComputeEffectiveThinkingBudget(8192, 0, ReasoningEffortLevel::High);
    if (budget <= 0 || budget >= 8192) {
        std::fprintf(stderr, "[FAIL] ComputeEffectiveThinkingBudget invariant failed\n");
        return 1;
    }
    float logits[3] = {10.0f, 0.0f, -1.0f};
    const auto cand = SelectMtpDraftCandidate(logits, 3, 0.55f);
    if (!cand.accepted || cand.tokenId != 0 || cand.prob < 0.99f) {
        std::fprintf(stderr, "[FAIL] SelectMtpDraftCandidate invariant failed\n");
        return 1;
    }
    const auto [q4Prompt, opened] = FormatQwen4Prompt({{"user", "ping"}}, ReasoningEffortLevel::High);
    if (!opened || q4Prompt.find("Reasoning effort is set to high.") == std::string::npos) {
        std::fprintf(stderr, "[FAIL] FormatQwen4Prompt invariant failed\n");
        return 1;
    }
    std::printf("[PASS] LlamaRuntimePlan core invariants verified\n");

    // 3. Sandboxed workspace operations & traversal guards
    std::string wsReport;
    if (!bako::desktop::WorkspaceOps::RunSelfTests(wsReport)) {
        std::fprintf(stderr, "[FAIL] %s\n", wsReport.c_str());
        return 1;
    }
    std::printf("[PASS] %s\n", wsReport.c_str());
    std::printf("ALL bako-desktop SELF-TESTS PASSED!\n");
    return 0;
}

int RunChat(int argc, char** argv) {
    std::string modelPath;
    std::string prompt;
    std::string systemPrompt = "You are Bako, a helpful, concise local AI assistant.";
    int effort = 0;
    int ctxTokens = 8192;
    int maxNewTokens = 1024;
    int threads = 0;
    int backendPref = static_cast<int>(omni::GgufBackendPref::Auto);
    float temperature = 0.7f;

    for (int i = 2; i < argc; ++i) {
        const std::string arg = argv[i];
        auto needVal = [&](std::string& out) -> bool {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "Missing value for %s\n", arg.c_str());
                return false;
            }
            out = argv[++i];
            return true;
        };
        std::string val;
        if (arg == "--model") {
            if (!needVal(modelPath)) return 2;
        } else if (arg == "--prompt") {
            if (!needVal(prompt)) return 2;
        } else if (arg == "--system") {
            if (!needVal(systemPrompt)) return 2;
        } else if (arg == "--effort") {
            if (!needVal(val)) return 2;
            bool ok = false;
            effort = ParseEffortArg(val, ok);
            if (!ok) {
                std::fprintf(stderr, "Invalid --effort value: %s (expected off|low|medium|high|xhigh)\n", val.c_str());
                return 2;
            }
        } else if (arg == "--ctx") {
            if (!needVal(val)) return 2;
            ctxTokens = std::atoi(val.c_str());
        } else if (arg == "--max-tokens") {
            if (!needVal(val)) return 2;
            maxNewTokens = std::atoi(val.c_str());
        } else if (arg == "--threads") {
            if (!needVal(val)) return 2;
            threads = std::atoi(val.c_str());
        } else if (arg == "--backend") {
            if (!needVal(val)) return 2;
            bool ok = false;
            backendPref = ParseBackendPref(val, ok);
            if (!ok) {
                std::fprintf(stderr, "Invalid --backend value: %s (expected auto|metal|cpu)\n", val.c_str());
                return 2;
            }
        } else if (arg == "--temperature") {
            if (!needVal(val)) return 2;
            temperature = std::strtof(val.c_str(), nullptr);
        } else {
            std::fprintf(stderr, "Unknown chat option: %s\n", arg.c_str());
            return 2;
        }
    }

    if (modelPath.empty() || prompt.empty()) {
        std::fprintf(stderr, "chat mode requires --model <path.gguf> and --prompt <text>\n");
        return 2;
    }

    const auto caps = omni::LlamaChatSession::ProbeBackends();
    if (threads <= 0) threads = caps.recommendedThreads;

    omni::LlamaChatSession session;
    gActiveChat.store(&session);
    std::string error;
    if (!session.Load(modelPath, threads, ctxTokens, error, /*kvQuantMode=*/0, backendPref)) {
        gActiveChat.store(nullptr);
        std::fprintf(stderr, "[bako-desktop] Failed to load model: %s\n", error.c_str());
        return 1;
    }

    std::fprintf(stderr, "[bako-desktop] Loaded %s on [%s] (ctx=%d)\n",
                 std::filesystem::path(modelPath).filename().c_str(),
                 session.ActiveBackendLabel().c_str(),
                 session.EffectiveContextTokens());

    omni::LlamaChatRequest req;
    req.conversationId = "cli-session";
    req.messages = {{"system", systemPrompt}, {"user", prompt}};
    req.maxNewTokens = std::clamp(maxNewTokens, 1, std::max(1, session.EffectiveContextTokens() - 64));
    req.reasoningEffort = effort;
    req.temperature = temperature;

    const auto res = session.Generate(req, [](const std::string& piece) -> bool {
        std::fwrite(piece.data(), 1, piece.size(), stdout);
        std::fflush(stdout);
        return true;
    });
    gActiveChat.store(nullptr);

    std::fputc('\n', stdout);
    std::fflush(stdout);

    if (res.finish == omni::LlamaChatFinish::Error) {
        std::fprintf(stderr, "[bako-desktop] Generation error: %s\n", res.error.c_str());
        return 1;
    }
    const double tokSec = (res.decodeUs > 0)
        ? (static_cast<double>(res.generatedTokens) * 1e6 / static_cast<double>(res.decodeUs))
        : 0.0;
    std::fprintf(stderr, "[bako-desktop] prompt=%d tok, generated=%d tok, decode=%.1f tok/s\n",
                 res.promptTokens, res.generatedTokens, tokSec);
    return 0;
}

int RunServe(int argc, char** argv) {
    std::string host = "127.0.0.1";
    int port = 11435;
    std::filesystem::path workspace = std::filesystem::current_path();
    std::string modelPath;
    int ctxTokens = 8192;
    int threads = 0;
    int backendPref = static_cast<int>(omni::GgufBackendPref::Auto);

    for (int i = 2; i < argc; ++i) {
        const std::string arg = argv[i];
        auto needVal = [&](std::string& out) -> bool {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "Missing value for %s\n", arg.c_str());
                return false;
            }
            out = argv[++i];
            return true;
        };
        std::string val;
        if (arg == "--host") {
            if (!needVal(host)) return 2;
        } else if (arg == "--port") {
            if (!needVal(val)) return 2;
            port = std::atoi(val.c_str());
        } else if (arg == "--workspace") {
            if (!needVal(val)) return 2;
            workspace = val;
        } else if (arg == "--model") {
            if (!needVal(modelPath)) return 2;
        } else if (arg == "--ctx") {
            if (!needVal(val)) return 2;
            ctxTokens = std::atoi(val.c_str());
        } else if (arg == "--threads") {
            if (!needVal(val)) return 2;
            threads = std::atoi(val.c_str());
        } else if (arg == "--backend") {
            if (!needVal(val)) return 2;
            bool ok = false;
            backendPref = ParseBackendPref(val, ok);
            if (!ok) {
                std::fprintf(stderr, "Invalid --backend value: %s\n", val.c_str());
                return 2;
            }
        } else {
            std::fprintf(stderr, "Unknown serve option: %s\n", arg.c_str());
            return 2;
        }
    }

    if (port < 1 || port > 65535) {
        std::fprintf(stderr, "Invalid --port: %d\n", port);
        return 2;
    }

    std::error_code ec;
    std::filesystem::create_directories(workspace, ec);
    const std::filesystem::path canonicalWs = std::filesystem::weakly_canonical(workspace, ec);
    if (ec || canonicalWs.empty()) {
        std::fprintf(stderr, "Failed to resolve workspace directory: %s\n", workspace.c_str());
        return 1;
    }

    const auto caps = omni::LlamaChatSession::ProbeBackends();
    if (threads <= 0) threads = caps.recommendedThreads;

    bako::desktop::ServerRuntimeInfo info;
    info.version = "0.1.0";
    info.platform = HostPlatformTag();
    info.backend = caps.hasMetal ? "metal" : "cpu";
    info.gpuDevice = caps.hasMetal ? caps.metalName : std::string();
    info.workspaceRoot = canonicalWs;

    omni::LlamaChatSession session;
    omni::LlamaChatSession* sessionPtr = nullptr;
    if (!modelPath.empty()) {
        std::string err;
        if (!session.Load(modelPath, threads, ctxTokens, err, /*kvQuantMode=*/0, backendPref)) {
            std::fprintf(stderr, "[bako-desktop] Failed to preload model: %s\n", err.c_str());
            return 1;
        }
        info.modelLoaded = true;
        info.modelName = std::filesystem::path(modelPath).filename().string();
        info.effectiveContext = session.EffectiveContextTokens();
        const std::string active = session.ActiveBackendLabel();
        if (active.find("Metal") != std::string::npos) {
            info.backend = "metal";
        } else if (active.find("CPU") != std::string::npos) {
            info.backend = "cpu";
        }
        sessionPtr = &session;
    }

    bako::desktop::HttpServer server(host, static_cast<uint16_t>(port), info, sessionPtr);
    gActiveServer.store(&server);
    std::string err;
    const bool ok = server.Run(err);
    gActiveServer.store(nullptr);
    if (!ok) {
        std::fprintf(stderr, "[bako-desktop] Server error: %s\n", err.c_str());
        return 1;
    }
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    std::signal(SIGPIPE, SIG_IGN);
    std::signal(SIGINT, HandleSignal);
    std::signal(SIGTERM, HandleSignal);

    if (argc < 2) {
        PrintUsage();
        return 0;
    }

    const std::string cmd = argv[1];
    if (cmd == "--help" || cmd == "-h" || cmd == "help") {
        PrintUsage();
        return 0;
    }
    if (cmd == "--version" || cmd == "-v") {
        std::printf("bako-desktop 0.1.0\n");
        return 0;
    }
    if (cmd == "--self-test") {
        return RunSelfTest();
    }
    if (cmd == "chat") {
        return RunChat(argc, argv);
    }
    if (cmd == "serve") {
        return RunServe(argc, argv);
    }

    std::fprintf(stderr, "Unknown command: %s\n\n", cmd.c_str());
    PrintUsage();
    return 2;
}
