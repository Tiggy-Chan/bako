#include "WorkspaceOps.h"

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <fstream>
#include <regex>
#include <sstream>
#include <unistd.h>
#include <vector>

namespace bako::desktop {
namespace {

namespace fs = std::filesystem;

std::string Trim(const std::string& input) {
    size_t start = 0;
    while (start < input.size() && std::isspace(static_cast<unsigned char>(input[start]))) ++start;
    size_t end = input.size();
    while (end > start && std::isspace(static_cast<unsigned char>(input[end - 1]))) --end;
    return input.substr(start, end - start);
}

std::string ToLowerAscii(const std::string& s) {
    std::string out = s;
    for (char& c : out) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return out;
}

bool LooksBinary(const std::string& bytes) {
    const size_t probe = std::min<size_t>(bytes.size(), 4096);
    for (size_t i = 0; i < probe; ++i) {
        if (bytes[i] == '\0') return true;
    }
    return false;
}

std::string FormatBytes(uint64_t bytes) {
    char buf[64];
    if (bytes < 1024ULL) {
        std::snprintf(buf, sizeof(buf), "%lluB", static_cast<unsigned long long>(bytes));
    } else if (bytes < 1024ULL * 1024ULL) {
        std::snprintf(buf, sizeof(buf), "%.1fKB", static_cast<double>(bytes) / 1024.0);
    } else {
        std::snprintf(buf, sizeof(buf), "%.1fMB", static_cast<double>(bytes) / (1024.0 * 1024.0));
    }
    return std::string(buf);
}

std::vector<std::string> SplitLines(const std::string& text) {
    std::vector<std::string> lines;
    if (text.empty()) return lines;
    size_t pos = 0;
    while (true) {
        const size_t nl = text.find('\n', pos);
        if (nl == std::string::npos) {
            lines.push_back(text.substr(pos));
            break;
        }
        lines.push_back(text.substr(pos, nl - pos));
        pos = nl + 1;
    }
    return lines;
}

bool IsInsideCanonicalRoot(const fs::path& canonicalRoot, const fs::path& candidate) {
    const std::string rootStr = canonicalRoot.generic_string();
    const std::string candStr = candidate.generic_string();
    if (candStr == rootStr) return true;
    std::string prefix = rootStr;
    if (!prefix.empty() && prefix.back() != '/') prefix.push_back('/');
    return candStr.size() > prefix.size() && candStr.compare(0, prefix.size(), prefix) == 0;
}

bool ReadFileBytes(const fs::path& path, std::string& outBytes) {
    std::ifstream in(path, std::ios::binary);
    if (!in) return false;
    std::ostringstream ss;
    ss << in.rdbuf();
    if (in.bad()) return false;
    outBytes = ss.str();
    return true;
}

bool WriteFileBytes(const fs::path& path, const std::string& bytes) {
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    if (!out) return false;
    out.write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
    out.flush();
    return out.good();
}

std::string BuildCompactDiff(const std::string& relPath,
                             const std::string* before,
                             const std::string& after,
                             size_t maxLines = 60) {
    const auto newLines = SplitLines(after);
    if (before == nullptr) {
        std::ostringstream out;
        out << "--- /dev/null\n+++ " << relPath << "\n";
        const size_t shown = std::min(newLines.size(), maxLines);
        for (size_t i = 0; i < shown; ++i) out << '+' << newLines[i] << '\n';
        if (newLines.size() > maxLines) {
            out << "... (+" << (newLines.size() - maxLines) << " more lines)";
        }
        std::string s = out.str();
        while (!s.empty() && s.back() == '\n') s.pop_back();
        return s;
    }
    const auto oldLines = SplitLines(*before);
    const size_t minLen = std::min(oldLines.size(), newLines.size());
    size_t prefix = 0;
    while (prefix < minLen && oldLines[prefix] == newLines[prefix]) ++prefix;
    size_t suffix = 0;
    while (suffix < (minLen - prefix) &&
           oldLines[oldLines.size() - 1 - suffix] == newLines[newLines.size() - 1 - suffix]) {
        ++suffix;
    }
    const size_t remStart = prefix;
    const size_t remEnd = oldLines.size() - suffix;
    const size_t addStart = prefix;
    const size_t addEnd = newLines.size() - suffix;
    if (remStart == remEnd && addStart == addEnd) return {};

    std::ostringstream out;
    out << "--- a/" << relPath << "\n+++ b/" << relPath << "\n";
    out << "@@ -" << (prefix + 1) << "," << (remEnd - remStart)
        << " +" << (prefix + 1) << "," << (addEnd - addStart) << " @@\n";
    size_t changedEmitted = 0;
    if (prefix > 0) {
        out << ' ' << oldLines[prefix - 1] << '\n';
    }
    for (size_t i = remStart; i < remEnd && changedEmitted < maxLines; ++i) {
        out << '-' << oldLines[i] << '\n';
        ++changedEmitted;
    }
    for (size_t i = addStart; i < addEnd && changedEmitted < maxLines; ++i) {
        out << '+' << newLines[i] << '\n';
        ++changedEmitted;
    }
    const size_t totalChanged = (remEnd - remStart) + (addEnd - addStart);
    if (totalChanged > changedEmitted) {
        out << "... (" << (totalChanged - changedEmitted) << " more diff lines)";
    }
    std::string s = out.str();
    while (!s.empty() && s.back() == '\n') s.pop_back();
    return s;
}

size_t CountOccurrences(const std::string& haystack, const std::string& needle) {
    if (needle.empty()) return 0;
    size_t count = 0;
    size_t pos = 0;
    while ((pos = haystack.find(needle, pos)) != std::string::npos) {
        ++count;
        pos += needle.size();
    }
    return count;
}

} // namespace

bool WorkspaceOps::ResolveSafe(const fs::path& workspaceRoot,
                               const std::string& relativePath,
                               bool allowRoot,
                               fs::path& outResolved,
                               std::string& outError) {
    outError.clear();
    if (relativePath.find('\0') != std::string::npos) {
        outError = "Invalid null byte in path";
        return false;
    }

    const std::string raw = Trim(relativePath);
    if (!raw.empty()) {
        if (raw[0] == '/' || raw[0] == '\\' ||
            (raw.size() >= 2 && std::isalpha(static_cast<unsigned char>(raw[0])) && raw[1] == ':')) {
            outError = "Absolute paths are forbidden outside workspace: " + relativePath;
            return false;
        }
    }

    std::error_code ec;
    fs::create_directories(workspaceRoot, ec);
    const fs::path canonicalRoot = fs::weakly_canonical(workspaceRoot, ec);
    if (ec || canonicalRoot.empty()) {
        outError = "Workspace root cannot be resolved";
        return false;
    }

    std::string normalized = raw;
    std::replace(normalized.begin(), normalized.end(), '\\', '/');
    while (!normalized.empty() && normalized.front() == '/') normalized.erase(0, 1);

    if (normalized.empty()) {
        if (allowRoot) {
            outResolved = canonicalRoot;
            return true;
        }
        outError = "Path must not be empty";
        return false;
    }

    std::vector<std::string> segments;
    {
        size_t pos = 0;
        while (pos < normalized.size()) {
            const size_t slash = normalized.find('/', pos);
            const std::string seg = (slash == std::string::npos)
                ? normalized.substr(pos)
                : normalized.substr(pos, slash - pos);
            if (!seg.empty()) {
                if (seg == "." || seg == "..") {
                    outError = "Path traversal segments ('.' or '..') are forbidden: " + relativePath;
                    return false;
                }
                segments.push_back(seg);
            }
            if (slash == std::string::npos) break;
            pos = slash + 1;
        }
    }

    if (segments.empty()) {
        if (allowRoot) {
            outResolved = canonicalRoot;
            return true;
        }
        outError = "Path must not be empty";
        return false;
    }

    fs::path cursor = canonicalRoot;
    for (const auto& seg : segments) {
        cursor /= seg;

        // Explicitly catch dangling or live symlinks escaping workspace root.
        std::error_code symEc;
        const auto st = fs::symlink_status(cursor, symEc);
        if (!symEc && fs::is_symlink(st)) {
            const fs::path linkTarget = fs::read_symlink(cursor, symEc);
            if (symEc) {
                outError = "Failed to inspect symlink inside workspace: " + relativePath;
                return false;
            }
            const fs::path targetAbs = linkTarget.is_absolute()
                ? linkTarget
                : (cursor.parent_path() / linkTarget);
            const fs::path targetCanon = fs::weakly_canonical(targetAbs, symEc);
            if (symEc || !IsInsideCanonicalRoot(canonicalRoot, targetCanon)) {
                outError = "Path symlink escapes workspace sandbox: " + relativePath;
                return false;
            }
        }

        const fs::path resolved = fs::weakly_canonical(cursor, ec);
        if (ec || !IsInsideCanonicalRoot(canonicalRoot, resolved)) {
            outError = "Path escapes workspace sandbox: " + relativePath;
            return false;
        }
        cursor = resolved;
    }

    outResolved = cursor;
    return true;
}

WorkspaceOpResult WorkspaceOps::ListFiles(const fs::path& workspaceRoot,
                                          const std::string& relativePath,
                                          bool recursive,
                                          int maxEntries) {
    fs::path dir;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/true, dir, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    if (!fs::exists(dir, ec)) {
        return {"Directory not found: " + (relativePath.empty() ? std::string(".") : relativePath), {}, true};
    }
    if (!fs::is_directory(dir, ec)) {
        return {"Not a directory: " + relativePath, {}, true};
    }

    const fs::path canonicalRoot = fs::weakly_canonical(workspaceRoot, ec);
    const std::string rootPrefix = canonicalRoot.generic_string() + "/";
    const int limit = std::clamp(maxEntries, 1, kMaxListEntries);
    std::vector<std::string> entries;

    auto walk = [&](auto& self, const fs::path& current, int depth) -> void {
        if (static_cast<int>(entries.size()) >= limit) return;
        std::vector<fs::directory_entry> children;
        std::error_code itEc;
        for (const auto& de : fs::directory_iterator(current, itEc)) {
            children.push_back(de);
        }
        std::sort(children.begin(), children.end(), [](const fs::directory_entry& a, const fs::directory_entry& b) {
            std::error_code ea, eb;
            const bool da = a.is_directory(ea);
            const bool db = b.is_directory(eb);
            if (da != db) return da > db;
            return ToLowerAscii(a.path().filename().string()) < ToLowerAscii(b.path().filename().string());
        });

        for (const auto& child : children) {
            if (static_cast<int>(entries.size()) >= limit) break;
            std::error_code cEc;
            const fs::path canon = fs::weakly_canonical(child.path(), cEc);
            if (cEc || !IsInsideCanonicalRoot(canonicalRoot, canon)) continue;
            const std::string full = canon.generic_string();
            const std::string rel = (full.rfind(rootPrefix, 0) == 0) ? full.substr(rootPrefix.size()) : full;
            const bool isDir = child.is_directory(cEc);
            if (isDir) {
                entries.push_back(rel + "/");
                if (recursive && depth < 6 && child.path().filename() != ".git") {
                    self(self, canon, depth + 1);
                }
            } else {
                const uint64_t sz = child.file_size(cEc);
                entries.push_back(rel + " (" + FormatBytes(cEc ? 0ULL : sz) + ")");
            }
        }
    };
    walk(walk, dir, 0);

    std::ostringstream out;
    out << "Workspace '" << canonicalRoot.filename().string() << "' ("
        << (relativePath.empty() ? "." : relativePath) << "): " << entries.size() << " item(s)";
    if (entries.empty()) {
        out << "\n(empty)";
    } else {
        for (const auto& e : entries) out << '\n' << e;
    }
    return {out.str(), {}, false};
}

WorkspaceOpResult WorkspaceOps::ReadFile(const fs::path& workspaceRoot,
                                         const std::string& relativePath,
                                         int startLine,
                                         int endLine) {
    fs::path file;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/false, file, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    if (!fs::exists(file, ec) || !fs::is_regular_file(file, ec)) {
        return {"File not found: " + relativePath, {}, true};
    }
    const uint64_t len = fs::file_size(file, ec);
    if (!ec && len > kMaxReadBytes * 8ULL) {
        return {"File '" + relativePath + "' is too large (" + FormatBytes(len) + ") to read directly.", {}, true};
    }
    std::string bytes;
    if (!ReadFileBytes(file, bytes)) {
        return {"Failed to read file: " + relativePath, {}, true};
    }
    if (LooksBinary(bytes)) {
        return {"File '" + relativePath + "' appears to be binary (" + FormatBytes(bytes.size()) + ").", {}, true};
    }
    const auto lines = SplitLines(bytes);
    if (lines.empty()) {
        return {relativePath + " (0 lines, empty)", {}, false};
    }
    const int total = static_cast<int>(lines.size());
    const int s = std::clamp(startLine, 1, total);
    const int e = std::clamp(endLine, s, std::min(total, s + 400));
    std::ostringstream out;
    out << relativePath << " (lines " << s << "-" << e << " of " << total << "):\n";
    for (int idx = s; idx <= e; ++idx) {
        out << idx << ": " << lines[static_cast<size_t>(idx - 1)] << '\n';
    }
    std::string text = out.str();
    while (!text.empty() && text.back() == '\n') text.pop_back();
    if (text.size() > kMaxReadBytes) text.resize(kMaxReadBytes);
    return {std::move(text), {}, false};
}

WorkspaceOpResult WorkspaceOps::WriteFile(const fs::path& workspaceRoot,
                                          const std::string& relativePath,
                                          const std::string& content,
                                          bool overwrite) {
    if (content.size() > kMaxWriteBytes) {
        return {"Content exceeds workspace write limit (" + FormatBytes(content.size()) + " > " +
                FormatBytes(kMaxWriteBytes) + ").", {}, true};
    }
    fs::path file;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/false, file, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    const bool existed = fs::exists(file, ec);
    if (existed && !overwrite) {
        return {"File already exists and overwrite=false: " + relativePath, {}, true};
    }
    std::string beforeBuf;
    const std::string* beforePtr = nullptr;
    if (existed && fs::is_regular_file(file, ec) && fs::file_size(file, ec) <= kMaxReadBytes) {
        if (ReadFileBytes(file, beforeBuf)) beforePtr = &beforeBuf;
    }

    if (file.has_parent_path()) {
        fs::create_directories(file.parent_path(), ec);
    }
    if (!WriteFileBytes(file, content)) {
        return {"Failed to write file: " + relativePath, {}, true};
    }

    const std::string diff = BuildCompactDiff(relativePath, beforePtr, content);
    const auto lines = SplitLines(content);
    std::ostringstream out;
    out << (beforePtr == nullptr ? "Created " : "Updated ") << relativePath
        << " (" << content.size() << " bytes, " << lines.size() << " lines).";
    if (!diff.empty()) out << "\n\n" << diff;
    return {out.str(), diff, false};
}

WorkspaceOpResult WorkspaceOps::EditFile(const fs::path& workspaceRoot,
                                         const std::string& relativePath,
                                         const std::string& target,
                                         const std::string& replacement,
                                         bool replaceAll) {
    if (target.empty()) {
        return {"Target text must not be empty.", {}, true};
    }
    fs::path file;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/false, file, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    if (!fs::exists(file, ec) || !fs::is_regular_file(file, ec)) {
        return {"File not found: " + relativePath, {}, true};
    }
    std::string before;
    if (!ReadFileBytes(file, before)) {
        return {"Failed to read file: " + relativePath, {}, true};
    }
    const size_t occurrences = CountOccurrences(before, target);
    if (occurrences == 0) {
        return {"Target text not found in '" + relativePath + "'. Read the file first and copy exact matching text.", {}, true};
    }
    if (occurrences > 1 && !replaceAll) {
        return {"Target text matched " + std::to_string(occurrences) + " places in '" + relativePath +
                "'. Include more surrounding context or pass replace_all=true.", {}, true};
    }

    std::string after;
    if (replaceAll) {
        size_t pos = 0;
        while (true) {
            const size_t hit = before.find(target, pos);
            if (hit == std::string::npos) {
                after.append(before, pos, std::string::npos);
                break;
            }
            after.append(before, pos, hit - pos);
            after.append(replacement);
            pos = hit + target.size();
        }
    } else {
        const size_t hit = before.find(target);
        after = before.substr(0, hit) + replacement + before.substr(hit + target.size());
    }

    if (after.size() > kMaxWriteBytes) {
        return {"Edited file exceeds workspace write limit.", {}, true};
    }
    if (!WriteFileBytes(file, after)) {
        return {"Failed to save edited file: " + relativePath, {}, true};
    }

    const std::string diff = BuildCompactDiff(relativePath, &before, after);
    std::ostringstream out;
    out << "Edited " << relativePath << " (" << occurrences
        << " replacement" << (occurrences == 1 ? "" : "s") << ").";
    if (!diff.empty()) out << "\n\n" << diff;
    return {out.str(), diff, false};
}

WorkspaceOpResult WorkspaceOps::GrepSearch(const fs::path& workspaceRoot,
                                           const std::string& pattern,
                                           const std::string& relativePath,
                                           bool isRegex,
                                           bool caseSensitive,
                                           int maxMatches) {
    if (pattern.empty()) {
        return {"Search pattern must not be empty.", {}, true};
    }
    fs::path target;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/true, target, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    if (!fs::exists(target, ec)) {
        return {"Path not found: " + relativePath, {}, true};
    }

    std::regex compiledRegex;
    if (isRegex) {
        try {
            auto flags = std::regex::ECMAScript;
            if (!caseSensitive) flags |= std::regex::icase;
            compiledRegex = std::regex(pattern, flags);
        } catch (const std::regex_error& e) {
            return {std::string("Invalid regex: ") + e.what(), {}, true};
        }
    }

    const fs::path canonicalRoot = fs::weakly_canonical(workspaceRoot, ec);
    const std::string rootPrefix = canonicalRoot.generic_string() + "/";
    const int limit = std::clamp(maxMatches, 1, kMaxGrepMatches);
    const std::string lowerPattern = caseSensitive ? pattern : ToLowerAscii(pattern);
    std::vector<std::string> hits;

    auto searchFile = [&](const fs::path& file) {
        if (static_cast<int>(hits.size()) >= limit) return;
        std::error_code fEc;
        if (!fs::is_regular_file(file, fEc) || fs::file_size(file, fEc) > kMaxReadBytes * 2ULL) return;
        std::string bytes;
        if (!ReadFileBytes(file, bytes) || LooksBinary(bytes)) return;
        const std::string full = fs::weakly_canonical(file, fEc).generic_string();
        const std::string rel = (full.rfind(rootPrefix, 0) == 0) ? full.substr(rootPrefix.size()) : full;
        const auto lines = SplitLines(bytes);
        for (size_t i = 0; i < lines.size() && static_cast<int>(hits.size()) < limit; ++i) {
            const std::string& line = lines[i];
            bool matched = false;
            if (isRegex) {
                matched = std::regex_search(line, compiledRegex);
            } else if (caseSensitive) {
                matched = (line.find(pattern) != std::string::npos);
            } else {
                matched = (ToLowerAscii(line).find(lowerPattern) != std::string::npos);
            }
            if (matched) {
                std::string snippet = line;
                while (!snippet.empty() && (snippet.back() == '\r' || snippet.back() == ' ')) snippet.pop_back();
                if (snippet.size() > 200) snippet.resize(200);
                hits.push_back(rel + ":" + std::to_string(i + 1) + ": " + snippet);
            }
        }
    };

    auto walk = [&](auto& self, const fs::path& node, int depth) -> void {
        if (static_cast<int>(hits.size()) >= limit || depth > 8) return;
        std::error_code wEc;
        const fs::path canon = fs::weakly_canonical(node, wEc);
        if (wEc || !IsInsideCanonicalRoot(canonicalRoot, canon)) return;
        if (fs::is_regular_file(canon, wEc)) {
            searchFile(canon);
        } else if (fs::is_directory(canon, wEc) && canon.filename() != ".git") {
            std::vector<fs::path> children;
            for (const auto& de : fs::directory_iterator(canon, wEc)) {
                children.push_back(de.path());
            }
            std::sort(children.begin(), children.end(), [](const fs::path& a, const fs::path& b) {
                return ToLowerAscii(a.filename().string()) < ToLowerAscii(b.filename().string());
            });
            for (const auto& child : children) self(self, child, depth + 1);
        }
    };
    walk(walk, target, 0);

    if (hits.empty()) {
        return {"No matches for '" + pattern + "' in " + (relativePath.empty() ? std::string(".") : relativePath) + ".", {}, false};
    }
    std::ostringstream out;
    out << "Found " << hits.size() << " match(es):";
    for (const auto& h : hits) out << '\n' << h;
    if (static_cast<int>(hits.size()) >= limit) {
        out << "\n... (capped at " << limit << " matches)";
    }
    return {out.str(), {}, false};
}

WorkspaceOpResult WorkspaceOps::DeleteFile(const fs::path& workspaceRoot,
                                           const std::string& relativePath) {
    fs::path target;
    std::string err;
    if (!ResolveSafe(workspaceRoot, relativePath, /*allowRoot=*/false, target, err)) {
        return {err, {}, true};
    }
    std::error_code ec;
    const fs::path canonicalRoot = fs::weakly_canonical(workspaceRoot, ec);
    if (target == canonicalRoot) {
        return {"Refusing to delete workspace root.", {}, true};
    }
    if (!fs::exists(target, ec)) {
        return {"File not found: " + relativePath, {}, true};
    }
    const auto removed = fs::remove_all(target, ec);
    if (ec || removed == 0) {
        return {"Failed to delete " + relativePath + ".", {}, true};
    }
    return {"Deleted " + relativePath + ".", {}, false};
}

bool WorkspaceOps::RunSelfTests(std::string& outReport) {
    const fs::path ws = fs::temp_directory_path() / ("bako-desktop-selftest-" + std::to_string(getpid()));
    std::error_code ec;
    fs::remove_all(ws, ec);
    fs::create_directories(ws, ec);

    auto cleanup = [&]() {
        std::error_code cEc;
        fs::remove_all(ws, cEc);
    };

    // 1. CRUD lifecycle
    const auto w = WriteFile(ws, "src/hello.txt", "line one\nline two\nhello bako\n", true);
    if (w.isError || w.diff.empty()) { cleanup(); outReport = "WriteFile failed: " + w.text; return false; }

    const auto l = ListFiles(ws, "", true, 50);
    if (l.isError || l.text.find("src/hello.txt") == std::string::npos) {
        cleanup(); outReport = "ListFiles failed: " + l.text; return false;
    }

    const auto r = ReadFile(ws, "src/hello.txt", 1, 10);
    if (r.isError || r.text.find("3: hello bako") == std::string::npos) {
        cleanup(); outReport = "ReadFile failed: " + r.text; return false;
    }

    const auto e = EditFile(ws, "src/hello.txt", "hello bako", "hello metal", false);
    if (e.isError || e.diff.find("+hello metal") == std::string::npos) {
        cleanup(); outReport = "EditFile failed: " + e.text; return false;
    }

    const auto g = GrepSearch(ws, "metal", "", false, true, 10);
    if (g.isError || g.text.find("src/hello.txt:3: hello metal") == std::string::npos) {
        cleanup(); outReport = "GrepSearch failed: " + g.text; return false;
    }

    // 2. Lexical traversal & absolute path attacks MUST fail
    const std::vector<std::string> badPaths = {
        "../outside.txt",
        "src/../../outside.txt",
        "/etc/passwd",
        "src/./hello.txt",
        std::string("src/a\0b.txt", 11),
    };
    for (const auto& bad : badPaths) {
        const auto res = ReadFile(ws, bad, 1, 10);
        if (!res.isError) {
            cleanup(); outReport = "Traversal check failed to reject path: " + bad; return false;
        }
    }

    // 3. Symlink escape attack MUST fail (both live and dangling)
    fs::create_symlink("/etc/hosts", ws / "escape_live", ec);
    if (!ec) {
        const auto symRes = ReadFile(ws, "escape_live", 1, 5);
        if (!symRes.isError) {
            cleanup(); outReport = "Live symlink escape was NOT blocked"; return false;
        }
    }
    fs::create_symlink(fs::temp_directory_path() / "bako-dangling-outside.txt", ws / "escape_dangling", ec);
    if (!ec) {
        const auto symW = WriteFile(ws, "escape_dangling", "pwned", true);
        if (!symW.isError) {
            cleanup(); outReport = "Dangling symlink escape was NOT blocked"; return false;
        }
    }

    const auto d = DeleteFile(ws, "src/hello.txt");
    if (d.isError) { cleanup(); outReport = "DeleteFile failed: " + d.text; return false; }

    cleanup();
    outReport = "WorkspaceOps CRUD + lexical/absolute/symlink traversal guards PASSED";
    return true;
}

} // namespace bako::desktop
