#include "McpHandler.h"
#include "WorkspaceOps.h"

#include "json.hpp"

#include <chrono>
#include <cstdio>
#include <sstream>

namespace bako::desktop {
namespace {

using json = nlohmann::json;

constexpr const char* kLatestProtocolVersion = "2025-03-26";
constexpr const char* kCompatProtocolVersion = "2024-11-05";

json JsonRpcResult(const json& id, const json& result) {
    return json{
        {"jsonrpc", "2.0"},
        {"id", id},
        {"result", result},
    };
}

json JsonRpcError(const json& id, int code, const std::string& message) {
    return json{
        {"jsonrpc", "2.0"},
        {"id", id},
        {"error", json{{"code", code}, {"message", message}}},
    };
}

json BuildToolAnnotations(const std::string& name) {
    const bool readOnly = (name == "list_local_capabilities" ||
                           name == "list_files" ||
                           name == "read_file" ||
                           name == "grep_search");
    const bool destructive = (name == "delete_file");
    return json{
        {"readOnlyHint", readOnly},
        {"destructiveHint", destructive},
        {"idempotentHint", readOnly},
        {"openWorldHint", false},
    };
}

json BuildToolsList() {
    auto tool = [](const std::string& name, const std::string& desc, json schema) {
        return json{
            {"name", name},
            {"description", desc},
            {"inputSchema", std::move(schema)},
            {"annotations", BuildToolAnnotations(name)},
        };
    };

    json arr = json::array();
    arr.push_back(tool(
        "list_local_capabilities",
        "Inspect local Bako desktop backend capabilities (Metal/CPU), loaded GGUF model, and active workspace root.",
        json{{"type", "object"}, {"properties", json::object()}}));

    arr.push_back(tool(
        "list_files",
        "List files and directories inside the sandboxed workspace.",
        json{
            {"type", "object"},
            {"properties", {
                {"path", {{"type", "string"}, {"description", "Optional workspace-relative directory path (default root)"}}},
                {"recursive", {{"type", "boolean"}, {"description", "Recurse into subdirectories (default false)"}}},
                {"max_entries", {{"type", "integer"}, {"description", "Maximum entries to return (1-250, default 200)"}}},
            }},
        }));

    arr.push_back(tool(
        "read_file",
        "Read a UTF-8 text file inside the sandboxed workspace with 1-based line numbers.",
        json{
            {"type", "object"},
            {"properties", {
                {"path", {{"type", "string"}, {"description", "Workspace-relative file path"}}},
                {"start_line", {{"type", "integer"}, {"description", "1-based start line (default 1)"}}},
                {"end_line", {{"type", "integer"}, {"description", "1-based inclusive end line (default 200)"}}},
            }},
            {"required", json::array({"path"})},
        }));

    arr.push_back(tool(
        "write_file",
        "Create or overwrite a UTF-8 file inside the sandboxed workspace and return a compact unified diff.",
        json{
            {"type", "object"},
            {"properties", {
                {"path", {{"type", "string"}, {"description", "Workspace-relative file path"}}},
                {"content", {{"type", "string"}, {"description", "Full UTF-8 file contents"}}},
                {"overwrite", {{"type", "boolean"}, {"description", "Allow overwriting an existing file (default true)"}}},
            }},
            {"required", json::array({"path", "content"})},
        }));

    arr.push_back(tool(
        "edit_file",
        "Apply an exact search-and-replace edit to an existing workspace file and return a compact unified diff.",
        json{
            {"type", "object"},
            {"properties", {
                {"path", {{"type", "string"}, {"description", "Workspace-relative file path"}}},
                {"target", {{"type", "string"}, {"description", "Exact existing text to replace"}}},
                {"replacement", {{"type", "string"}, {"description", "Replacement text"}}},
                {"replace_all", {{"type", "boolean"}, {"description", "Replace all occurrences instead of requiring a unique match (default false)"}}},
            }},
            {"required", json::array({"path", "target", "replacement"})},
        }));

    arr.push_back(tool(
        "grep_search",
        "Search text or regular expression matches across text files in the sandboxed workspace.",
        json{
            {"type", "object"},
            {"properties", {
                {"pattern", {{"type", "string"}, {"description", "Literal text or regular expression pattern"}}},
                {"path", {{"type", "string"}, {"description", "Optional workspace-relative file or directory to scope search"}}},
                {"is_regex", {{"type", "boolean"}, {"description", "Treat pattern as ECMAScript regex (default false)"}}},
                {"case_sensitive", {{"type", "boolean"}, {"description", "Case-sensitive search (default true)"}}},
                {"max_matches", {{"type", "integer"}, {"description", "Maximum matches to return (1-100, default 60)"}}},
            }},
            {"required", json::array({"pattern"})},
        }));

    arr.push_back(tool(
        "delete_file",
        "Delete a file or subdirectory inside the sandboxed workspace (workspace root itself cannot be deleted).",
        json{
            {"type", "object"},
            {"properties", {
                {"path", {{"type", "string"}, {"description", "Workspace-relative file or directory path"}}},
            }},
            {"required", json::array({"path"})},
        }));

    return arr;
}

} // namespace

McpHandler::McpHandler(ServerRuntimeInfo runtimeInfo)
    : runtimeInfo_(std::move(runtimeInfo)) {}

std::string McpHandler::CreateSessionId() {
    std::lock_guard<std::mutex> lock(sessionMutex_);
    ++sessionCounter_;
    const auto now = std::chrono::steady_clock::now().time_since_epoch().count();
    char buf[64];
    std::snprintf(buf, sizeof(buf), "bako-desktop-%08llx%04llx",
                  static_cast<unsigned long long>(now & 0xFFFFFFFFULL),
                  static_cast<unsigned long long>(sessionCounter_ & 0xFFFFULL));
    std::string sid(buf);
    sessions_.insert(sid);
    return sid;
}

void McpHandler::CloseSession(const std::string& sessionId) {
    if (sessionId.empty()) return;
    std::lock_guard<std::mutex> lock(sessionMutex_);
    sessions_.erase(sessionId);
}

McpHttpResponse McpHandler::HandlePost(const std::string& rawBody) {
    std::string trimmed = rawBody;
    while (!trimmed.empty() && std::isspace(static_cast<unsigned char>(trimmed.front()))) trimmed.erase(0, 1);
    while (!trimmed.empty() && std::isspace(static_cast<unsigned char>(trimmed.back()))) trimmed.pop_back();
    if (trimmed.empty()) {
        return {400, JsonRpcError(nullptr, -32700, "Empty JSON-RPC body").dump(), {}};
    }

    json parsed;
    try {
        parsed = json::parse(trimmed);
    } catch (const std::exception& e) {
        return {400, JsonRpcError(nullptr, -32700, std::string("Parse error: ") + e.what()).dump(), {}};
    }

    auto handleOne = [&](const json& msg, std::vector<std::pair<std::string, std::string>>& headers) -> json {
        if (!msg.is_object()) {
            return JsonRpcError(nullptr, -32600, "Invalid Request");
        }
        const bool hasId = msg.contains("id") && !msg["id"].is_null();
        const json id = hasId ? msg["id"] : json(nullptr);
        const std::string method = msg.value("method", std::string());
        if (method.empty()) {
            return hasId ? JsonRpcError(id, -32600, "Missing JSON-RPC method") : json();
        }
        if (!hasId || method == "notifications/initialized" || method.rfind("notifications/", 0) == 0) {
            return json(); // Notification: HTTP 202 Accepted with empty body
        }

        const json params = (msg.contains("params") && msg["params"].is_object()) ? msg["params"] : json::object();

        if (method == "initialize") {
            const std::string requested = params.value("protocolVersion", std::string());
            const std::string negotiated = (requested == kLatestProtocolVersion || requested == kCompatProtocolVersion)
                ? requested : kLatestProtocolVersion;
            const std::string sid = CreateSessionId();
            headers.emplace_back("Mcp-Session-Id", sid);
            headers.emplace_back("MCP-Protocol-Version", negotiated);

            json res = {
                {"protocolVersion", negotiated},
                {"capabilities", {{"tools", {{"listChanged", false}}}}},
                {"serverInfo", {
                    {"name", "bako-desktop"},
                    {"title", "Bako Desktop Local AI"},
                    {"version", runtimeInfo_.version},
                }},
                {"instructions", "Bako native desktop local AI & sandboxed code workspace MCP server. "
                                 "Call list_local_capabilities first to inspect active Metal/CPU backend and loaded GGUF model."},
            };
            return JsonRpcResult(id, res);
        }

        if (method == "ping") {
            return JsonRpcResult(id, json::object());
        }

        if (method == "tools/list") {
            return JsonRpcResult(id, json{{"tools", BuildToolsList()}});
        }

        if (method == "tools/call") {
            const std::string toolName = params.value("name", std::string());
            if (toolName.empty()) {
                return JsonRpcError(id, -32602, "Missing required params.name for tools/call");
            }
            json args = json::object();
            if (params.contains("arguments") && !params["arguments"].is_null()) {
                if (params["arguments"].is_object()) {
                    args = params["arguments"];
                } else if (params["arguments"].is_string()) {
                    try {
                        args = json::parse(params["arguments"].get<std::string>());
                    } catch (...) {
                        return JsonRpcError(id, -32602, "params.arguments string is not valid JSON");
                    }
                } else {
                    return JsonRpcError(id, -32602, "params.arguments must be a JSON object");
                }
            }

            WorkspaceOpResult op;
            if (toolName == "list_local_capabilities") {
                std::ostringstream ss;
                ss << "Service: bako-desktop " << runtimeInfo_.version << "\n"
                   << "Platform: " << runtimeInfo_.platform << "\n"
                   << "Backend: " << runtimeInfo_.backend;
                if (!runtimeInfo_.gpuDevice.empty()) ss << " (" << runtimeInfo_.gpuDevice << ")";
                ss << "\nModel loaded: " << (runtimeInfo_.modelLoaded ? runtimeInfo_.modelName : "none");
                if (runtimeInfo_.modelLoaded) ss << " (ctx=" << runtimeInfo_.effectiveContext << ")";
                ss << "\nWorkspace: " << runtimeInfo_.workspaceRoot.string();
                op = {ss.str(), {}, false};
            } else if (toolName == "list_files") {
                op = WorkspaceOps::ListFiles(
                    runtimeInfo_.workspaceRoot,
                    args.value("path", std::string()),
                    args.value("recursive", false),
                    args.value("max_entries", 200));
            } else if (toolName == "read_file") {
                op = WorkspaceOps::ReadFile(
                    runtimeInfo_.workspaceRoot,
                    args.value("path", std::string()),
                    args.value("start_line", 1),
                    args.value("end_line", 200));
            } else if (toolName == "write_file") {
                if (!args.contains("content") || !args["content"].is_string()) {
                    op = {"Missing required string argument: content", {}, true};
                } else {
                    op = WorkspaceOps::WriteFile(
                        runtimeInfo_.workspaceRoot,
                        args.value("path", std::string()),
                        args["content"].get<std::string>(),
                        args.value("overwrite", true));
                }
            } else if (toolName == "edit_file") {
                if (!args.contains("target") || !args["target"].is_string() ||
                    !args.contains("replacement") || !args["replacement"].is_string()) {
                    op = {"Missing required string arguments: target and replacement", {}, true};
                } else {
                    op = WorkspaceOps::EditFile(
                        runtimeInfo_.workspaceRoot,
                        args.value("path", std::string()),
                        args["target"].get<std::string>(),
                        args["replacement"].get<std::string>(),
                        args.value("replace_all", false));
                }
            } else if (toolName == "grep_search") {
                op = WorkspaceOps::GrepSearch(
                    runtimeInfo_.workspaceRoot,
                    args.value("pattern", std::string()),
                    args.value("path", std::string()),
                    args.value("is_regex", false),
                    args.value("case_sensitive", true),
                    args.value("max_matches", 60));
            } else if (toolName == "delete_file") {
                op = WorkspaceOps::DeleteFile(
                    runtimeInfo_.workspaceRoot,
                    args.value("path", std::string()));
            } else {
                op = {"Unknown tool: " + toolName, {}, true};
            }

            json callResult = {
                {"content", json::array({json{{"type", "text"}, {"text", op.text}}})},
                {"isError", op.isError},
            };
            if (!op.diff.empty()) {
                callResult["structuredContent"] = json{{"diff", op.diff}};
            }
            return JsonRpcResult(id, callResult);
        }

        return JsonRpcError(id, -32601, "Method not found: " + method);
    };

    std::vector<std::pair<std::string, std::string>> headers;
    if (parsed.is_array()) {
        if (parsed.empty()) {
            return {400, JsonRpcError(nullptr, -32600, "Empty JSON-RPC batch").dump(), {}};
        }
        json responses = json::array();
        for (const auto& item : parsed) {
            json resp = handleOne(item, headers);
            if (!resp.is_null()) responses.push_back(std::move(resp));
        }
        if (responses.empty()) {
            return {202, "", std::move(headers)};
        }
        return {200, responses.dump(), std::move(headers)};
    }

    json single = handleOne(parsed, headers);
    if (single.is_null()) {
        return {202, "", std::move(headers)};
    }
    return {200, single.dump(), std::move(headers)};
}

} // namespace bako::desktop
