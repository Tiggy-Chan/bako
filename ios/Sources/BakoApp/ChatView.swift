import SwiftUI
import UniformTypeIdentifiers

public struct ChatView: View {
    @ObservedObject private var store: BakoSessionStore
    @State private var showModelImporter = false

    public init(store: BakoSessionStore) {
        self.store = store
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                headerControlStrip
                Divider()
                transcriptArea
                if let status = store.statusMessage, !status.isEmpty {
                    statusBanner(status)
                }
                Divider()
                composerBar
            }
            .navigationTitle("Bako")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .automatic) {
                    backendBadge
                }
                ToolbarItem(placement: .automatic) {
                    Button {
                        store.resetConversation()
                    } label: {
                        Image(systemName: "square.and.pencil")
                    }
                    .accessibilityLabel("新建对话")
                    .disabled(store.messages.isEmpty && !store.isGenerating)
                }
            }
            .fileImporter(
                isPresented: $showModelImporter,
                allowedContentTypes: [UTType(filenameExtension: "gguf") ?? .data],
                allowsMultipleSelection: false
            ) { result in
                if case .success(let urls) = result, let url = urls.first {
                    store.importModel(from: url)
                }
            }
        }
    }

    private var backendBadge: some View {
        HStack(spacing: 5) {
            Circle()
                .fill(store.backendStatus.usesMetal ? Color.primary.opacity(0.75) : Color.secondary.opacity(0.6))
                .frame(width: 6, height: 6)
            Text(store.backendStatus.usesMetal ? "Metal" : "CPU")
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 9)
        .padding(.vertical, 4)
        .background(Color.secondary.opacity(0.12), in: Capsule())
        .accessibilityLabel(store.backendStatus.deviceName.isEmpty ? store.backendStatus.label : "\(store.backendStatus.label) \(store.backendStatus.deviceName)")
    }

    private var headerControlStrip: some View {
        HStack(spacing: 12) {
            Menu {
                if store.availableModels.isEmpty {
                    Text("Documents/Models 中暂无 GGUF 模型")
                } else {
                    ForEach(store.availableModels) { item in
                        Button {
                            store.selectAndLoadModel(item)
                        } label: {
                            HStack {
                                Text("\(item.name) (\(item.formattedSize))")
                                if store.selectedModel?.id == item.id {
                                    Image(systemName: "checkmark")
                                }
                            }
                        }
                    }
                }
                Divider()
                Button {
                    showModelImporter = true
                } label: {
                    Label("导入本地模型…", systemImage: "doc.badge.plus")
                }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "cube")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Text(store.selectedModel?.name ?? "选择模型")
                        .font(.subheadline.weight(.medium))
                        .lineLimit(1)
                    Image(systemName: "chevron.up.chevron.down")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(Color.secondary.opacity(0.10), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
            .buttonStyle(.plain)
            .disabled(store.isLoadingModel || store.isGenerating)

            Spacer()

            Menu {
                ForEach(ReasoningEffort.allCases) { level in
                    Button {
                        store.reasoningEffort = level
                    } label: {
                        HStack {
                            Text(level.title)
                            if store.reasoningEffort == level {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
            } label: {
                HStack(spacing: 4) {
                    Text("思考：\(store.reasoningEffort.title)")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Image(systemName: "chevron.up.chevron.down")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(Color.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
            .buttonStyle(.plain)
            .disabled(store.isGenerating)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
    }

    private var transcriptArea: some View {
        ScrollViewReader { proxy in
            ScrollView {
                if store.messages.isEmpty {
                    VStack(spacing: 8) {
                        Spacer(minLength: 96)
                        Text("本地离线对话")
                            .font(.title3.weight(.semibold))
                            .foregroundStyle(.primary)
                        Text(store.selectedModel == nil ? "选择或导入本地 GGUF 模型后即可开始对话。" : "模型已就绪，输入内容即可在设备端运行。")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 32)
                        if !store.backendStatus.deviceName.isEmpty {
                            Text(store.backendStatus.deviceName)
                                .font(.caption)
                                .foregroundStyle(.tertiary)
                                .padding(.top, 4)
                        }
                    }
                    .frame(maxWidth: .infinity)
                } else {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        ForEach(store.messages) { msg in
                            MessageRow(message: msg)
                                .id(msg.id)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 14)
                }
            }
            .onChange(of: store.messages.last?.content) { _, _ in
                if let lastId = store.messages.last?.id {
                    withAnimation(.easeOut(duration: 0.15)) {
                        proxy.scrollTo(lastId, anchor: .bottom)
                    }
                }
            }
        }
    }

    private func statusBanner(_ text: String) -> some View {
        HStack(spacing: 8) {
            if store.isLoadingModel {
                ProgressView()
                    .controlSize(.small)
            }
            Text(text)
                .font(.caption)
                .foregroundStyle(.secondary)
                .lineLimit(2)
            Spacer()
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 7)
        .background(Color.secondary.opacity(0.06))
    }

    private var composerBar: some View {
        HStack(alignment: .bottom, spacing: 10) {
            TextField("输入消息…", text: $store.draftText, axis: .vertical)
                .lineLimit(1...5)
                .textFieldStyle(.plain)
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(Color.secondary.opacity(0.10), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .disabled(store.isLoadingModel)

            if store.isGenerating {
                Button {
                    store.cancelGeneration()
                } label: {
                    Image(systemName: "stop.fill")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(width: 34, height: 34)
                        .background(Color.primary, in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("停止生成")
            } else {
                let canSend = !store.draftText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !store.isLoadingModel
                Button {
                    store.sendDraft()
                } label: {
                    Image(systemName: "arrow.up")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.white)
                        .frame(width: 34, height: 34)
                        .background(canSend ? Color.accentColor : Color.secondary.opacity(0.35), in: Circle())
                }
                .buttonStyle(.plain)
                .disabled(!canSend)
                .accessibilityLabel("发送")
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }
}

private struct MessageRow: View {
    let message: ChatMessage
    @State private var showThinking = false

    var body: some View {
        HStack {
            if message.role == .user {
                Spacer(minLength: 48)
                Text(message.content)
                    .font(.body)
                    .foregroundStyle(.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .background(Color.accentColor, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .textSelection(.enabled)
            } else {
                VStack(alignment: .leading, spacing: 8) {
                    if !message.thinking.isEmpty {
                        DisclosureGroup("思考过程", isExpanded: $showThinking) {
                            Text(message.thinking)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.top, 4)
                        }
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                    }

                    if !message.content.isEmpty {
                        Text(message.content)
                            .font(.body)
                            .foregroundStyle(.primary)
                            .textSelection(.enabled)
                    } else if message.isStreaming {
                        ProgressView()
                            .controlSize(.small)
                    }

                    if let metrics = message.metricsSummary {
                        Text(metrics)
                            .font(.caption2)
                            .foregroundStyle(.tertiary)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(Color.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                Spacer(minLength: 32)
            }
        }
    }
}
