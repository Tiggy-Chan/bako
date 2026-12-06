#pragma once

#include <filesystem>
#include <string>

namespace bako::desktop {

struct WorkspaceOpResult {
    std::string text;
    std::string diff;
    bool isError = false;
};

class WorkspaceOps {
public:
    static constexpr size_t kMaxReadBytes = 128 * 1024;
    static constexpr size_t kMaxWriteBytes = 512 * 1024;
    static constexpr int kMaxListEntries = 250;
    static constexpr int kMaxGrepMatches = 100;

    static bool ResolveSafe(const std::filesystem::path& workspaceRoot,
                            const std::string& relativePath,
                            bool allowRoot,
                            std::filesystem::path& outResolved,
                            std::string& outError);

    static WorkspaceOpResult ListFiles(const std::filesystem::path& workspaceRoot,
                                       const std::string& relativePath = "",
                                       bool recursive = false,
                                       int maxEntries = 200);

    static WorkspaceOpResult ReadFile(const std::filesystem::path& workspaceRoot,
                                      const std::string& relativePath,
                                      int startLine = 1,
                                      int endLine = 200);

    static WorkspaceOpResult WriteFile(const std::filesystem::path& workspaceRoot,
                                       const std::string& relativePath,
                                       const std::string& content,
                                       bool overwrite = true);

    static WorkspaceOpResult EditFile(const std::filesystem::path& workspaceRoot,
                                      const std::string& relativePath,
                                      const std::string& target,
                                      const std::string& replacement,
                                      bool replaceAll = false);

    static WorkspaceOpResult GrepSearch(const std::filesystem::path& workspaceRoot,
                                        const std::string& pattern,
                                        const std::string& relativePath = "",
                                        bool isRegex = false,
                                        bool caseSensitive = true,
                                        int maxMatches = 60);

    static WorkspaceOpResult DeleteFile(const std::filesystem::path& workspaceRoot,
                                        const std::string& relativePath);

    static bool RunSelfTests(std::string& outReport);
};

} // namespace bako::desktop
