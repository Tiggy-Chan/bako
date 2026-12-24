package com.tiggy.bako.engine

import com.tiggy.bako.data.LlmUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

fun interface LlmStreamCallback { fun onToken(token: String): Boolean }

/** Text chunks and native token counters intentionally have separate JNI entry points. */
internal class NativeLlmStream(private val callback: LlmStreamCallback, private val counter: ((Int) -> Unit)?) {
    fun onToken(text: String): Boolean = callback.onToken(text)
    fun onGenerated(total: Int) { counter?.invoke(total) }
}

data class NativeLlmResult(val finish: Int, val text: String, val error: String, val promptTokens: Int, val generatedTokens: Int, val droppedMessages: Int, val prefillUs: Long, val decodeUs: Long,
    val prefilledTokens: Int = promptTokens, val decodedTokens: Int = generatedTokens) {
    fun usage() = LlmUsage(promptTokens, generatedTokens, droppedMessages, prefillUs, decodeUs, prefilledTokens, decodedTokens)
}

data class ChatSamplingParams(val temperature: Float = 0.7f, val topP: Float = 0.9f, val topK: Int = 40, val repeatPenalty: Float = 1.1f)

enum class KvCachePrecision(val nativeMode: Int, val label: String, val detail: String) { Fp16(0, "FP16", "标准精度"), Q8_0(1, "Q8_0", "约省一半 KV 内存"), Q4_0(2, "Q4_0", "长上下文极致省内存") }

enum class ReasoningEffort(val nativeCode: Int, val apiValue: String) {
    Off(0, "off"),
    Low(1, "low"),
    Medium(2, "medium"),
    High(3, "high"),
    XHigh(4, "xhigh"); val isEnabled: Boolean get() = this != Off
    companion object {
        fun fromLegacy(thinking: Boolean): ReasoningEffort = if (thinking) High else Off
        fun fromRaw(raw: String?, fallback: ReasoningEffort = Off): ReasoningEffort {
            val key = raw?.trim()?.lowercase()?.ifBlank { null } ?: return fallback
            return when (key) {
                "off", "none", "disabled", "false", "0" -> Off; "low", "minimal", "1" -> Low; "medium", "med", "2" -> Medium; "high", "on", "enabled", "true", "3" -> High
                "xhigh", "max", "ultra", "extra_high", "4" -> XHigh; else -> fallback
            }
        }
    }
}

/** Single model-native reasoning effort tier option using standard English agent labels (off/on/low/medium/high/xhigh/max). */
data class ModelEffortOption(val effort: ReasoningEffort, val label: String)

/** Per-model native capabilities derived from GGUF header metadata (context_length + tokenizer.chat_template) or engine defaults. */
data class ModelCapabilityProfile(val nativeContextLength: Int? = null, val effortOptions: List<ModelEffortOption> = listOf(ModelEffortOption(ReasoningEffort.Off, "off")), val architecture: String? = null) {
    val supportsThinking: Boolean get() = effortOptions.any { it.effort != ReasoningEffort.Off }
    val maxEffort: ReasoningEffort get() = effortOptions.maxByOrNull { it.effort.nativeCode }?.effort ?: ReasoningEffort.Off
    fun normalize(effort: ReasoningEffort): ReasoningEffort {
        if (effortOptions.any { it.effort == effort }) return effort
        if (!effort.isEnabled) return ReasoningEffort.Off
        val enabled = effortOptions.filter { it.effort.isEnabled }
        if (enabled.isEmpty()) return ReasoningEffort.Off
        return enabled.minByOrNull { kotlin.math.abs(it.effort.nativeCode - effort.nativeCode) }?.effort ?: enabled.last().effort
    }
    fun labelFor(effort: ReasoningEffort): String { val norm = normalize(effort); return effortOptions.firstOrNull { it.effort == norm }?.label ?: norm.apiValue }
    fun formatContextShort(): String? {
        val ctx = nativeContextLength?.takeIf { it > 0 } ?: return null
        return when {
            ctx >= 1_048_576 && ctx % 1_048_576 == 0 -> "${ctx / 1_048_576}M"
            ctx >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", ctx / 1_048_576.0)
            ctx >= 1024 && ctx % 1024 == 0 -> "${ctx / 1024}K"
            ctx >= 1000 -> "${ctx / 1000}K"
            else -> ctx.toString()
        }
    }
    companion object {
        val OFF_ONLY = ModelCapabilityProfile(nativeContextLength = null, effortOptions = listOf(ModelEffortOption(ReasoningEffort.Off, "off")))
        val BINARY_THINKING = ModelCapabilityProfile(nativeContextLength = null, effortOptions = listOf(ModelEffortOption(ReasoningEffort.Off, "off"), ModelEffortOption(ReasoningEffort.High, "on")))
        val MULTI_TIER_THINKING = ModelCapabilityProfile(
            nativeContextLength = null,
            effortOptions = listOf(
                ModelEffortOption(ReasoningEffort.Off, "off"),
                ModelEffortOption(ReasoningEffort.Low, "low"),
                ModelEffortOption(ReasoningEffort.Medium, "medium"),
                ModelEffortOption(ReasoningEffort.High, "high"),
                ModelEffortOption(ReasoningEffort.XHigh, "max")
            )
        )
    }
}

enum class GgufComputeBackend(val nativeCode: Int, val prefKey: String) {
    Auto(0, "auto"),
    Cpu(1, "cpu"),
    Vulkan(2, "vulkan"),
    OpenCl(3, "opencl"),
    HexagonNpu(4, "hexagon"),
    HeteroNpuGpuCpu(5, "hetero");
    companion object {
        fun fromPref(raw: String?, legacyGpuFlag: Boolean = false): GgufComputeBackend {
            if (!raw.isNullOrBlank()) {
                entries.firstOrNull { it.prefKey.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                    ?.let { return it }
            }
            return if (legacyGpuFlag) OpenCl else Auto
        }
    }
}

data class GgufBackendCapabilities(val hasKleidiAi: Boolean = false, val hasVulkan: Boolean = false, val vulkanName: String = "", val hasOpenCl: Boolean = false, val openClName: String = "",
    val hasHexagonCompiled: Boolean = false, val hasHexagonRuntime: Boolean = false, val hasHexagonFastRpc: Boolean = false, val recommendedThreads: Int = 4) {
    fun isSelectable(backend: GgufComputeBackend): Boolean = when (backend) {
        GgufComputeBackend.Auto, GgufComputeBackend.Cpu -> true; GgufComputeBackend.Vulkan -> hasVulkan; GgufComputeBackend.OpenCl -> hasOpenCl
        GgufComputeBackend.HexagonNpu -> hasHexagonRuntime; GgufComputeBackend.HeteroNpuGpuCpu -> hasHexagonRuntime && hasOpenCl
    }
}

class LocalLlmEngine(private val cacheDirectory: File) : AutoCloseable {
    private val execution = Mutex()
    private val lifecycle = ReentrantReadWriteLock()
    @Volatile private var handle = 0L
    private var loadedKey: String? = null
    @Volatile var effectiveContextTokens: Int = 0
        private set
    suspend fun load(config: File, modelKey: String, threads: Int, contextTokens: Int, useOpenCl: Boolean = false): String? =
        execution.withLock {
            withContext(Dispatchers.Default) {
                val effectiveKey = "$modelKey:$threads:$contextTokens:$useOpenCl"
                if (handle != 0L && loadedKey == effectiveKey) return@withContext null
                replaceHandle(0L); val created = nativeCreate(); check(created != 0L) { "无法创建 LLM 会话" }
                // Publish the handle first so cancel() can interrupt the load; only the write lock may free it.
                replaceHandle(created); val modelCacheDir = isolatedCacheDir(config, modelKey)
                val error = lifecycle.read { nativeLoad(created, config.absolutePath, modelCacheDir.absolutePath, threads, contextTokens, useOpenCl) }
                if (error != null) replaceHandle(0L) else { loadedKey = effectiveKey; effectiveContextTokens = contextTokens }
                error
            }
        }
    private fun isolatedCacheDir(config: File, modelKey: String): File {
        val safeKey = "${config.parentFile?.name.orEmpty()}_${modelKey}".replace(Regex("[^A-Za-z0-9._-]"), "_").take(48).ifBlank { "default" }
        val hash = Integer.toHexString("${config.absolutePath}:$modelKey".hashCode()); val dir = File(cacheDirectory, "${safeKey}_$hash"); dir.mkdirs()
        // Keep at most 2 model runtime caches to prevent stale mmap/OpenCL cache collisions and disk bloat.
        runCatching {
            val siblings = cacheDirectory.listFiles()?.filter { it.isDirectory && it != dir }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            siblings.drop(1).forEach { it.deleteRecursively() }
        }
        return dir
    }
    private fun replaceHandle(next: Long) = lifecycle.write {
        val previous = handle; handle = next; loadedKey = null
        if (next == 0L) effectiveContextTokens = 0
        if (previous != next) nativeDestroy(previous)
    }
    suspend fun generate(conversationId: String, messages: List<Pair<String, String>>, maxNewTokens: Int, thinking: Boolean, sampling: ChatSamplingParams = ChatSamplingParams(), onGenerated: ((Int) -> Unit)? = null, callback: LlmStreamCallback
        ): NativeLlmResult = execution.withLock {
        withContext(Dispatchers.Default) {
            lifecycle.readLock().lock()
            try {
                val current = handle; check(current != 0L) { "模型尚未加载" }
                val cleanMessages = ChatEngineGuards.normalizeAlternatingMessages(messages)
                val safeMaxNewTokens = ChatEngineGuards.clampMaxNewTokens(
                    maxNewTokens,
                    effectiveContextTokens,
                    reservedPromptTokens = maxOf(256, ChatEngineGuards.estimatePromptTokens(cleanMessages) + 128)
                )
                nativeGenerate(current, conversationId, cleanMessages.map { it.first }.toTypedArray(), cleanMessages.map { it.second }.toTypedArray(), safeMaxNewTokens, thinking,
                    sampling.temperature, sampling.topP, sampling.repeatPenalty, NativeLlmStream(callback, onGenerated))
            } finally {
                lifecycle.readLock().unlock()
            }
        }
    }
    fun cancel() {
        lifecycle.readLock().lock()
        try {
            if (handle != 0L) nativeCancel(handle)
        } finally {
            lifecycle.readLock().unlock()
        }
    }
    suspend fun unload() = execution.withLock { withContext(Dispatchers.IO) { close() } }
    override fun close() = replaceHandle(0L)
    private companion object {
        init { System.loadLibrary("omni_llm") }
        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeLoad(handle: Long, config: String, cache: String, threads: Int, contextTokens: Int, useOpenCl: Boolean): String?
        @JvmStatic private external fun nativeGenerate(handle: Long, conversationId: String, roles: Array<String>, contents: Array<String>,
            maxNewTokens: Int, thinking: Boolean, temperature: Float, topP: Float, repeatPenalty: Float, callback: NativeLlmStream): NativeLlmResult
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeDestroy(handle: Long)
    }
}
