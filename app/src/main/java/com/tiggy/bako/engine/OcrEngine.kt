package com.tiggy.bako.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.tiggy.bako.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Offline Document OCR & Layout Parsing engine backed by our already-bundled `llama.cpp` (`mtmd`)
 * runtime (`LocalLlamaChatEngine`), supporting PaddleOCR-VL 1.8, DeepSeek-OCR-2, dots.ocr, and any
 * installed Vision LLM with an `mmproj` projector — zero additional native libraries required.
 */
class OcrEngine(private val context: Context) {
    private val llamaLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ArmCpuCapabilities.requireArmv82DotprodFp16("文档扫描 OCR")
        LocalLlamaChatEngine()
    }
    private val llama: LocalLlamaChatEngine get() = llamaLazy.value
    private val runMutex = Mutex()
    private val rootDir: File get() = File(context.filesDir, "omni_ocr").apply { mkdirs() }
    private val historyFile: File get() = File(rootDir, "history.json")
    fun loadHistory(): List<OcrRecord> {
        if (!historyFile.isFile) return emptyList()
        return runCatching { val arr = JSONArray(historyFile.readText()); buildList { for (i in 0 until arr.length()) { arr.optJSONObject(i)?.let(OcrRecord::fromJson)?.let(::add) } } }.getOrDefault(emptyList())
    }
    fun saveHistory(records: List<OcrRecord>) {
        runCatching {
            rootDir.mkdirs(); val arr = JSONArray().apply { records.take(60).forEach { put(it.toJson()) } }; val tmp = File(rootDir, "history.json.tmp"); tmp.writeText(arr.toString())
            if (historyFile.exists()) historyFile.delete()
            tmp.renameTo(historyFile)
        }
    }
    fun deleteRecord(record: OcrRecord) {
        runCatching {
            val f = File(record.sourceImagePath)
            if (f.isFile && f.absolutePath.startsWith(rootDir.absolutePath)) { f.delete() }
        }
    }
    fun newCameraImageFile(): File = File(rootDir, "scan_${System.currentTimeMillis()}.jpg")
    fun cancelActive() { if (llamaLazy.isInitialized()) llamaLazy.value.cancel() }
    suspend fun unload() { if (llamaLazy.isInitialized()) llamaLazy.value.unload() }
    /** Copies and normalizes an image URI (downscaling extreme camera photos to <= 2048px) into private scan storage. */
    suspend fun prepareImageFromUri(uri: Uri): File = withContext(Dispatchers.IO) {
        val dest = File(rootDir, "doc_${System.currentTimeMillis()}.png"); val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            ?: throw IllegalStateException("无法读取所选图片")
        try {
            val maxSide = 672
            val bmp = if (raw.width > maxSide || raw.height > maxSide) {
                val scale = maxSide.toFloat() / maxOf(raw.width, raw.height).toFloat(); val w = (raw.width * scale).toInt().coerceAtLeast(64)
                val h = (raw.height * scale).toInt().coerceAtLeast(64); Bitmap.createScaledBitmap(raw, w, h, true)
            } else raw
            FileOutputStream(dest).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 95, out) }
            if (bmp !== raw) bmp.recycle()
        } finally {
            raw.recycle()
        }
        dest
    }
    private fun downscaleImageForOcrIfNeeded(source: File, maxSide: Int): File? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val srcW = bounds.outWidth; val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0 || (srcW <= maxSide && srcH <= maxSide)) return null
        val raw = BitmapFactory.decodeFile(source.absolutePath) ?: return null
        return try {
            val scale = maxSide.toFloat() / maxOf(raw.width, raw.height).toFloat()
            val w = (raw.width * scale).toInt().coerceAtLeast(64)
            val h = (raw.height * scale).toInt().coerceAtLeast(64)
            val bmp = Bitmap.createScaledBitmap(raw, w, h, true)
            val tmp = File(context.cacheDir, "ocr_scaled_${System.currentTimeMillis()}.png")
            try {
                FileOutputStream(tmp).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 92, out) }
            } finally {
                if (bmp !== raw) bmp.recycle()
            }
            tmp
        } finally {
            raw.recycle()
        }
    }
    /** Renders a page of a PDF document URI to a crisp PNG via Android's native `PdfRenderer`. */
    suspend fun renderPdfPageFromUri(uri: Uri, pageIndex: Int = 0): Pair<File, Int> = withContext(Dispatchers.IO) {
        val tmpPdf = File(context.cacheDir, "ocr_pdf_${System.currentTimeMillis()}.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(tmpPdf).use { output -> input.copyTo(output) } } ?: throw IllegalStateException("无法读取 PDF 文件")
            val pfd = android.os.ParcelFileDescriptor.open(tmpPdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    val count = renderer.pageCount; check(count > 0) { "PDF 文件无有效页面" }; val safeIdx = pageIndex.coerceIn(0, count - 1)
                    renderer.openPage(safeIdx).use { page ->
                        // Render at ~200 DPI capped at 1800px so formulas and small table text stay razor sharp.
                        val scale = (1600f / maxOf(page.width, page.height).coerceAtLeast(1)).coerceIn(1.5f, 3.0f); val width = (page.width * scale).toInt().coerceIn(256, 2048)
                        val height = (page.height * scale).toInt().coerceIn(256, 2048); val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bitmap); canvas.drawColor(Color.WHITE); page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val dest = File(rootDir, "pdf_p${safeIdx + 1}_${System.currentTimeMillis()}.png"); FileOutputStream(dest).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 95, out) }; bitmap.recycle()
                        dest to count
                    }
                }
            }
        } finally {
            tmpPdf.delete()
        }
    }
    suspend fun recognize(imageFile: File, title: String, mode: OcrTaskMode, modelFile: File, mmprojFile: File, modelId: String, modelName: String, flavor: OcrModelFlavor, threads: Int = 6,
        preferredBackend: GgufComputeBackend = GgufComputeBackend.Auto, onStreamText: (String) -> Unit, onUpdate: (EngineUpdate) -> Unit): OcrRecord = runMutex.withLock {
        withContext(Dispatchers.IO) {
            ArmCpuCapabilities.requireArmv82DotprodFp16("文档扫描 OCR")
            check(modelFile.isFile && modelFile.length() > 1_000_000L) { "OCR 模型主权重缺失：${modelFile.name}" }
            check(mmprojFile.isFile && mmprojFile.length() > 1_000_000L) { "OCR 视觉投影权重缺失：${mmprojFile.name}" }; check(imageFile.isFile && imageFile.length() > 100L) { "待识别图片不存在" }
            val totalBytes = modelFile.length() + mmprojFile.length()
            val guard = MemoryGuardrails.checkBeforeRun(context = context, requiredTotalRamBytes = (totalBytes * 1.5).toLong() + 1_200_000_000L,
                requiredAvailRamBytes = (totalBytes * 1.2).toLong() + 512L * 1024L * 1024L, taskLabel = "文档扫描 ($modelName)")
            if (guard.blocked) { throw IllegalStateException(guard.message ?: "可用内存不足以运行 $modelName") }
            val startedMs = System.currentTimeMillis(); onUpdate(EngineUpdate(0.12f, "正在加载 $modelName…", "加载文档视觉模型"))
            LocalLlamaChatEngine.configureCacheDir(File(context.cacheDir, "llama_ocr_cache")); LocalLlamaChatEngine.configureKvCacheDir(File(context.cacheDir, "llama_ocr_kv"))
            LocalLlamaChatEngine.configureHexagonSkels(context, "burst")
            val caps = runCatching { LocalLlamaChatEngine.probeBackends() }.getOrNull()
            val requestedInitial = when (preferredBackend) {
                GgufComputeBackend.Auto -> when {
                    caps?.hasHexagonRuntime == true -> LocalLlamaChatEngine.resolveEffectiveBackend(GgufComputeBackend.HexagonNpu)
                    caps?.hasVulkan == true -> LocalLlamaChatEngine.resolveEffectiveBackend(GgufComputeBackend.Vulkan)
                    else -> GgufComputeBackend.Cpu
                }
                GgufComputeBackend.Cpu -> GgufComputeBackend.Cpu
                GgufComputeBackend.HexagonNpu, GgufComputeBackend.Vulkan, GgufComputeBackend.OpenCl -> LocalLlamaChatEngine.resolveEffectiveBackend(preferredBackend)
                else -> GgufComputeBackend.Cpu
            }
            val safeThreads = threads.coerceIn(2, 4)
            var activeBackend = requestedInitial
            val loadErr = llama.load(modelFile = modelFile, modelKey = "ocr:$modelId:${activeBackend.prefKey}", threads = safeThreads, contextTokens = 4096, kvPrecision = KvCachePrecision.Q8_0,
                backend = activeBackend, mmprojFile = mmprojFile) ?: if (!llama.hasVisionLoaded) "mtmd ${activeBackend.prefKey} vision unavailable" else null
            val finalLoadErr = if (loadErr != null && activeBackend != GgufComputeBackend.Cpu) {
                if (activeBackend == GgufComputeBackend.Vulkan || activeBackend == GgufComputeBackend.OpenCl) {
                    LocalLlamaChatEngine.recordFailedBackend(activeBackend)
                }
                runCatching { llama.unload() }
                activeBackend = GgufComputeBackend.Cpu
                onUpdate(EngineUpdate(0.18f, "NPU/GPU 不可用，自动回退至 CPU 加载 $modelName…", loadErr))
                llama.load(modelFile = modelFile, modelKey = "ocr:$modelId:cpu", threads = safeThreads, contextTokens = 4096, kvPrecision = KvCachePrecision.Fp16,
                    backend = GgufComputeBackend.Cpu, mmprojFile = mmprojFile)
            } else loadErr
            if (finalLoadErr != null) { throw IllegalStateException("OCR 模型加载失败：$finalLoadErr") }
            if (!llama.hasVisionLoaded) { throw IllegalStateException("未能初始化视觉编码器（mmproj），请检查模型文件是否配对") }
            val backendTag = llama.activeBackendLabel.ifBlank { activeBackend.prefKey.uppercase(Locale.ROOT) }
            val maxOcrSide = if (backendTag.startsWith("CPU", ignoreCase = true)) 512 else 768
            val stagedOcrFile = downscaleImageForOcrIfNeeded(imageFile, maxOcrSide)
            val effectiveImagePath = (stagedOcrFile ?: imageFile).absolutePath
            onUpdate(EngineUpdate(0.35f, "正在解析文档版面与文字（$backendTag）…", "视觉编码与解码")); val prompt = OcrPromptBuilder.buildPrompt(mode, flavor); val sb = StringBuilder(); var tokenCount = 0
            suspend fun runOnce(): NativeLlmResult {
                sb.clear(); tokenCount = 0
                val ocrBackend = llama.activeBackendLabel.ifBlank { backendTag }
                val ocrTeleToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginStageWorkload(
                    modality = "ocr",
                    backendLabel = ocrBackend,
                    phase = com.tiggy.bako.telemetry.InferencePhase.Vision,
                    stageLabel = "识别"
                )
                return try {
                    llama.generate(
                        conversationId = "ocr_${UUID.randomUUID().toString().take(8)}",
                        messages = listOf("system" to "", "user" to prompt),
                        maxNewTokens = 2048,
                        thinking = false,
                        sampling = ChatSamplingParams(temperature = 0.0f, topP = 1.0f, topK = 1, repeatPenalty = 1.05f),
                        imagePaths = listOf(effectiveImagePath),
                        callback = object : LlmStreamCallback {
                            override fun onToken(piece: String): Boolean {
                                sb.append(piece)
                                tokenCount++
                                // Guard against pathological EOS loops on small specialized OCR models.
                                if (tokenCount > 64 && sb.length >= 120) {
                                    val tail = sb.substring(sb.length - 120); val chunk = tail.takeLast(20)
                                    if (chunk.isNotBlank() && tail.split(chunk).size >= 5) { return false }
                                }
                                onStreamText(sb.toString())
                                if (tokenCount % 8 == 0) {
                                    val p = (0.4f + (tokenCount / 512f).coerceAtMost(0.55f))
                                    com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "${tokenCount}t", turnToken = ocrTeleToken)
                                    onUpdate(EngineUpdate(p, "正在输出文档内容（$tokenCount tokens）…", ""))
                                }
                                return true
                            }
                        }
                    )
                } catch (err: Throwable) {
                    NativeLlmResult(finish = 3, text = "", error = err.message ?: err.javaClass.simpleName, promptTokens = 0, generatedTokens = 0, droppedMessages = 0, prefillUs = 0L, decodeUs = 0L)
                } finally {
                    com.tiggy.bako.telemetry.PerformanceTelemetryHub.endStageWorkload(ocrTeleToken)
                }
            }
            var result = try {
                var r = runOnce()
                // If Vulkan/OpenCL hits mobile GPU TDR / ErrorDeviceLost during vision encoding or decode,
                // poison that backend for this process and retry cleanly on CPU (never back to Auto/Vulkan!).
                if (!r.error.isNullOrBlank() && sb.isEmpty() && activeBackend != GgufComputeBackend.Cpu) {
                    if (activeBackend == GgufComputeBackend.Vulkan || activeBackend == GgufComputeBackend.OpenCl) {
                        LocalLlamaChatEngine.recordFailedBackend(activeBackend)
                    }
                    onUpdate(EngineUpdate(0.25f, "GPU 视觉计算异常（已降级），切换 CPU 继续解析…", r.error)); runCatching { llama.unload() }
                    activeBackend = GgufComputeBackend.Cpu
                    val cpuErr = llama.load(modelFile = modelFile, modelKey = "ocr:$modelId:cpu-fallback", threads = safeThreads, contextTokens = 4096,
                        kvPrecision = KvCachePrecision.Fp16, backend = GgufComputeBackend.Cpu, mmprojFile = mmprojFile)
                    if (cpuErr == null && llama.hasVisionLoaded) { r = runOnce() }
                }
                r
            } finally {
                runCatching { stagedOcrFile?.delete() }
            }
            // Unload OCR weights after finishing so memory is returned immediately for Chat/Image/TTS.
            llama.unload(); val elapsedSec = ((System.currentTimeMillis() - startedMs) / 1000f).coerceAtLeast(0.1f)
            if (!result.error.isNullOrBlank() && sb.isEmpty()) { throw IllegalStateException("文档识别失败：${result.error}") }
            val finalContent = cleanOcrOutput(sb.toString().ifBlank { result.text }); onUpdate(EngineUpdate(progress = 1f, stage = "文档解析完成", log = "用时 ${String.format(Locale.US, "%.1f", elapsedSec)}s"))
            OcrRecord(id = UUID.randomUUID().toString(), title = title.ifBlank { "文档扫描" }, sourceImagePath = imageFile.absolutePath, mode = mode, modelId = modelId,
                modelName = modelName, content = finalContent.ifBlank { "（未识别到文字内容）" }, elapsedSec = elapsedSec, createdAtMs = System.currentTimeMillis())
        }
    }
    /** Writes an OCR record to a clean `.md` file so it can be shared or imported into local RAG Knowledge Base. */
    fun exportMarkdownFile(record: OcrRecord): File {
        val safeTitle = record.title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").take(40).ifBlank { "ocr_scan" }; val file = File(rootDir, "${safeTitle}_${record.id.take(6)}.md")
        file.writeText(buildString { append("# ").append(record.title).append("\n\n"); append(record.content.trim()).append('\n') }); return file
    }
    companion object {
        private val DEEPSEEK_GROUNDING_TAG = Regex("""<\|ref\|>|<\|/ref\|>|<\|det\|>\[\[[^\]]*\]\]<\|/det\|>""")
        internal fun cleanOcrOutput(raw: String): String = DEEPSEEK_GROUNDING_TAG.replace(raw, "").replace("\r\n", "\n").replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
