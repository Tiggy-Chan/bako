import Foundation
#if canImport(CBakoCore)
import CBakoCore
#endif

public enum ReasoningEffort: Int, CaseIterable, Identifiable {
    case off = 0
    case low = 1
    case medium = 2
    case high = 3
    case xhigh = 4

    public var id: Int { rawValue }

    public var title: String {
        switch self {
        case .off: return "关闭"
        case .low: return "低"
        case .medium: return "中"
        case .high: return "高"
        case .xhigh: return "极高"
        }
    }
}

public struct LocalModelItem: Identifiable, Hashable {
    public let id: String
    public let name: String
    public let url: URL
    public let fileSizeBytes: Int64

    public init(url: URL, fileSizeBytes: Int64) {
        self.id = url.path
        self.name = url.deletingPathExtension().lastPathComponent
        self.url = url
        self.fileSizeBytes = fileSizeBytes
    }

    public var formattedSize: String {
        ByteCountFormatter.string(fromByteCount: fileSizeBytes, countStyle: .file)
    }
}

public struct ChatMessage: Identifiable, Equatable {
    public enum Role: String {
        case user
        case assistant
    }

    public let id: UUID
    public let role: Role
    public var content: String
    public var thinking: String
    public var isStreaming: Bool
    public var metricsSummary: String?

    public init(
        id: UUID = UUID(),
        role: Role,
        content: String,
        thinking: String = "",
        isStreaming: Bool = false,
        metricsSummary: String? = nil
    ) {
        self.id = id
        self.role = role
        self.content = content
        self.thinking = thinking
        self.isStreaming = isStreaming
        self.metricsSummary = metricsSummary
    }
}

public struct BackendStatus: Equatable {
    public var usesMetal: Bool
    public var label: String
    public var deviceName: String
    public var recommendedThreads: Int

    public static let cpuDefault = BackendStatus(
        usesMetal: false,
        label: "CPU",
        deviceName: "",
        recommendedThreads: 4
    )
}

@MainActor
public final class BakoSessionStore: ObservableObject {
    @Published public var availableModels: [LocalModelItem] = []
    @Published public var selectedModel: LocalModelItem?
    @Published public var reasoningEffort: ReasoningEffort = .off
    @Published public var messages: [ChatMessage] = []
    @Published public var draftText: String = ""
    @Published public var isLoadingModel: Bool = false
    @Published public var isGenerating: Bool = false
    @Published public var statusMessage: String?
    @Published public var backendStatus: BackendStatus = .cpuDefault

    private let engineQueue = DispatchQueue(label: "com.tiggy.bako.ios.engine", qos: .userInitiated)
    private let conversationId = UUID().uuidString
    private let systemPrompt = "你是 Bako，运行在本地设备上的离线助手。请直接、清晰、克制地回答问题。"

    #if canImport(CBakoCore)
    private var nativeHandle: OpaquePointer?
    #endif

    public init() {
        refreshLocalModels()
        probeBackend()
    }

    deinit {
        #if canImport(CBakoCore)
        if let handle = nativeHandle {
            bako_chat_destroy(handle)
        }
        #endif
    }

    public func probeBackend() {
        engineQueue.async { [weak self] in
            var probed = BackendStatus.cpuDefault
            #if canImport(CBakoCore)
            var caps = bako_backend_caps_t()
            if bako_chat_probe_backends(&caps) {
                let deviceName = withUnsafePointer(to: &caps.gpu_device_name) { ptr in
                    ptr.withMemoryRebound(to: CChar.self, capacity: 128) { String(cString: $0) }
                }
                probed = BackendStatus(
                    usesMetal: caps.has_metal,
                    label: caps.has_metal ? "Metal" : "CPU",
                    deviceName: deviceName,
                    recommendedThreads: max(2, Int(caps.recommended_threads))
                )
            }
            #endif
            Task { @MainActor [weak self] in
                self?.backendStatus = probed
            }
        }
    }

    public func refreshLocalModels() {
        let fm = FileManager.default
        guard let docs = fm.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
        let modelsDir = docs.appendingPathComponent("Models", isDirectory: true)
        try? fm.createDirectory(at: modelsDir, withIntermediateDirectories: true)

        let entries = (try? fm.contentsOfDirectory(
            at: modelsDir,
            includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey],
            options: [.skipsHiddenFiles]
        )) ?? []

        let items: [LocalModelItem] = entries.compactMap { url in
            guard url.pathExtension.lowercased() == "gguf" else { return nil }
            let values = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
            guard values?.isRegularFile == true else { return nil }
            return LocalModelItem(url: url, fileSizeBytes: Int64(values?.fileSize ?? 0))
        }.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }

        availableModels = items
    }

    public func importModel(from sourceURL: URL) {
        let access = sourceURL.startAccessingSecurityScopedResource()
        defer {
            if access { sourceURL.stopAccessingSecurityScopedResource() }
        }
        let fm = FileManager.default
        guard let docs = fm.urls(for: .documentDirectory, in: .userDomainMask).first else { return }
        let modelsDir = docs.appendingPathComponent("Models", isDirectory: true)
        try? fm.createDirectory(at: modelsDir, withIntermediateDirectories: true)
        let dest = modelsDir.appendingPathComponent(sourceURL.lastPathComponent)
        do {
            if fm.fileExists(atPath: dest.path) {
                try fm.removeItem(at: dest)
            }
            try fm.copyItem(at: sourceURL, to: dest)
            refreshLocalModels()
            if let imported = availableModels.first(where: { $0.url == dest }) {
                selectAndLoadModel(imported)
            }
        } catch {
            statusMessage = "模型导入失败：\(error.localizedDescription)"
        }
    }

    public func selectAndLoadModel(_ model: LocalModelItem) {
        guard !isLoadingModel && !isGenerating else { return }
        selectedModel = model
        isLoadingModel = true
        statusMessage = "正在加载 \(model.name)…"

        let path = model.url.path
        let threads = Int32(backendStatus.recommendedThreads)
        let preferredBackend: Int32 = backendStatus.usesMetal ? 6 : 0 // Metal or Auto

        engineQueue.async { [weak self] in
            guard let self else { return }
            #if canImport(CBakoCore)
            if self.nativeHandle == nil {
                self.nativeHandle = bako_chat_create()
            }
            guard let handle = self.nativeHandle else {
                Task { @MainActor in
                    self.isLoadingModel = false
                    self.statusMessage = "无法初始化本地推理会话"
                }
                return
            }
            var errBuf = [CChar](repeating: 0, count: 256)
            let ok = bako_chat_load(
                handle,
                path,
                threads,
                4096,
                1, // Q8_0 KV cache
                preferredBackend,
                &errBuf,
                errBuf.count
            )
            var labelBuf = [CChar](repeating: 0, count: 128)
            bako_chat_active_backend_label(handle, &labelBuf, labelBuf.count)
            let activeLabel = String(cString: labelBuf)
            let errText = String(cString: errBuf)
            let ctxTokens = Int(bako_chat_effective_context(handle))

            Task { @MainActor in
                self.isLoadingModel = false
                if ok {
                    self.backendStatus.label = activeLabel.isEmpty ? self.backendStatus.label : activeLabel
                    self.backendStatus.usesMetal = activeLabel.localizedCaseInsensitiveContains("Metal")
                    self.statusMessage = "已就绪 · 上下文 \(ctxTokens) tokens"
                } else {
                    self.statusMessage = errText.isEmpty ? "模型加载失败" : errText
                }
            }
            #else
            Task { @MainActor in
                self.isLoadingModel = false
                self.statusMessage = "当前构建未链接 CBakoCore 原生引擎"
            }
            #endif
        }
    }

    public func sendDraft() {
        let prompt = draftText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !prompt.isEmpty, !isGenerating, !isLoadingModel else { return }
        guard selectedModel != nil else {
            statusMessage = "请先选择本地 GGUF 模型"
            return
        }

        draftText = ""
        messages.append(ChatMessage(role: .user, content: prompt))
        let assistantId = UUID()
        messages.append(ChatMessage(role: .assistant, content: "", thinking: "", isStreaming: true))
        isGenerating = true
        statusMessage = nil

        let historySnapshot = messages.dropLast()
        let effortRaw = Int32(reasoningEffort.rawValue)
        let convId = conversationId
        let sysPrompt = systemPrompt

        engineQueue.async { [weak self] in
            guard let self else { return }
            #if canImport(CBakoCore)
            guard let handle = self.nativeHandle else {
                Task { @MainActor in
                    self.finishAssistantMessage(
                        id: assistantId,
                        rawText: "",
                        error: "请先完成本地模型加载",
                        metrics: nil
                    )
                }
                return
            }

            var pairs: [(String, String)] = [("system", sysPrompt)]
            for msg in historySnapshot {
                pairs.append((msg.role.rawValue, msg.content))
            }

            let cRoles = pairs.map { strdup($0.0) }
            let cContents = pairs.map { strdup($0.1) }
            defer {
                cRoles.forEach { free($0) }
                cContents.forEach { free($0) }
            }

            var cMsgs: [bako_chat_message_t] = zip(cRoles, cContents).map { r, c in
                bako_chat_message_t(role: r, content: c)
            }

            final class StreamBox {
                var accumulated = ""
                let onUpdate: (String) -> Void
                init(onUpdate: @escaping (String) -> Void) { self.onUpdate = onUpdate }
            }

            let box = StreamBox { [weak self] text in
                Task { @MainActor [weak self] in
                    self?.updateStreamingMessage(id: assistantId, rawText: text)
                }
            }
            let boxPtr = Unmanaged.passRetained(box).toOpaque()
            defer { Unmanaged<StreamBox>.fromOpaque(boxPtr).release() }

            var result = bako_generate_result_t()
            let convCStr = strdup(convId)
            defer { free(convCStr) }

            let ok: Bool = cMsgs.withUnsafeBufferPointer { buf in
                var params = bako_generate_params_t(
                    conversation_id: convCStr,
                    messages: buf.baseAddress,
                    message_count: buf.count,
                    max_new_tokens: 1024,
                    reasoning_effort: effortRaw,
                    thinking_budget_tokens: 0,
                    temperature: 0.7,
                    top_p: 0.9,
                    top_k: 40,
                    repeat_penalty: 1.1
                )
                return bako_chat_generate(
                    handle,
                    &params,
                    { piecePtr, userData in
                        guard let piecePtr, let userData else { return true }
                        let streamBox = Unmanaged<StreamBox>.fromOpaque(userData).takeUnretainedValue()
                        streamBox.accumulated.append(String(cString: piecePtr))
                        streamBox.onUpdate(streamBox.accumulated)
                        return true
                    },
                    boxPtr,
                    &result
                )
            }

            let errText = withUnsafePointer(to: &result.error_message) { ptr in
                ptr.withMemoryRebound(to: CChar.self, capacity: 256) { String(cString: $0) }
            }
            let decodeSec = Double(result.decode_us) / 1_000_000.0
            let tokPerSec = decodeSec > 0 ? Double(result.generated_tokens) / decodeSec : 0.0
            let metrics = result.generated_tokens > 0
                ? String(format: "%d tokens · %.1f tok/s", result.generated_tokens, tokPerSec)
                : nil

            Task { @MainActor in
                self.finishAssistantMessage(
                    id: assistantId,
                    rawText: box.accumulated,
                    error: ok ? nil : (errText.isEmpty ? "推理失败" : errText),
                    metrics: metrics
                )
            }
            #else
            Task { @MainActor in
                self.finishAssistantMessage(
                    id: assistantId,
                    rawText: "",
                    error: "当前构建未链接 CBakoCore 原生引擎",
                    metrics: nil
                )
            }
            #endif
        }
    }

    public func cancelGeneration() {
        #if canImport(CBakoCore)
        if let handle = nativeHandle {
            bako_chat_cancel(handle)
        }
        #endif
    }

    public func resetConversation() {
        cancelGeneration()
        messages.removeAll()
        statusMessage = nil
        engineQueue.async { [weak self] in
            #if canImport(CBakoCore)
            if let handle = self?.nativeHandle {
                bako_chat_reset(handle)
            }
            #endif
        }
    }

    private func updateStreamingMessage(id: UUID, rawText: String) {
        guard let idx = messages.firstIndex(where: { $0.id == id }) else { return }
        let (thinking, answer) = splitThinkSegments(rawText)
        messages[idx].thinking = thinking
        messages[idx].content = answer
    }

    private func finishAssistantMessage(id: UUID, rawText: String, error: String?, metrics: String?) {
        isGenerating = false
        if let idx = messages.firstIndex(where: { $0.id == id }) {
            let (thinking, answer) = splitThinkSegments(rawText)
            messages[idx].thinking = thinking
            messages[idx].content = answer.isEmpty ? (error ?? "") : answer
            messages[idx].isStreaming = false
            messages[idx].metricsSummary = metrics
        }
        if let error, !error.isEmpty {
            statusMessage = error
        }
    }

    private func splitThinkSegments(_ raw: String) -> (String, String) {
        guard raw.hasPrefix("<think>") else { return ("", raw) }
        let bodyStart = raw.index(raw.startIndex, offsetBy: 7)
        if let closeRange = raw.range(of: "</think>", range: bodyStart..<raw.endIndex) {
            let think = String(raw[bodyStart..<closeRange.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
            let answer = String(raw[closeRange.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
            return (think, answer)
        }
        let think = String(raw[bodyStart...]).trimmingCharacters(in: .whitespacesAndNewlines)
        return (think, "")
    }
}
