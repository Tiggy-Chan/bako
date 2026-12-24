package com.tiggy.bako.data

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.tiggy.bako.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.nio.file.Files
import java.util.Locale

data class ActiveDownloadState(val id: String, val title: String, val file: String, val downloadedBytes: Long, val totalBytes: Long, val bytesPerSecond: Long = 0L) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
}

data class QueuedDownloadInfo(val id: String, val title: String)

enum class DownloadHistoryStatus { Completed, Cancelled, Failed }

data class DownloadHistoryEntry(val id: String, val title: String, val status: DownloadHistoryStatus, val detail: String = "", val completedBytes: Long = 0L, val timestampMs: Long = System.currentTimeMillis())

data class ResumablePartFile(val path: String, val name: String, val bytes: Long, val lastModifiedMs: Long)

data class DownloadManagerState(val active: ActiveDownloadState? = null, val queue: List<QueuedDownloadInfo> = emptyList(), val lastError: String? = null, val lastCompletedTitle: String? = null, val revision: Long = 0L,
    val history: List<DownloadHistoryEntry> = emptyList()
    ) {
    val running: Boolean get() = active != null
    val pendingCount: Int get() = (if (active != null) 1 else 0) + queue.size
    fun isPendingOrActive(id: String): Boolean = active?.id == id || queue.any { it.id == id }
}

/**
 * Returns true if [partPath] might belong to the currently active download or verification step.
 * Conservatively locks deletions during non-filename phases (prepare/check/verify) to prevent
 * removing an active multi-GB `.part` file mid-hash or mid-rename.
 */
internal fun isPartFileLockedByActiveDownload(partPath: String, active: ActiveDownloadState?): Boolean {
    if (active == null) return false
    val normalizedPath = partPath.replace('\\', '/')
    val partFileName = normalizedPath.substringAfterLast('/')
    val baseName = if (partFileName.endsWith(".part", ignoreCase = true)) partFileName.dropLast(5) else partFileName
    val activeId = active.id
    if (activeId.startsWith("hub:")) {
        val modelId = activeId.removePrefix("hub:")
        if (modelId.isNotBlank() && normalizedPath.contains("/.$modelId.downloading/")) return true
    }
    if (activeId.startsWith("builtin:")) {
        val key = activeId.removePrefix("builtin:")
        if (key.isNotBlank() && normalizedPath.contains("/$key.downloading/")) return true
    }
    val legacyDir = when (activeId) {
        "builtin-video:wan22" -> "/wan22_turbo.downloading/"
        "builtin-music:yue2" -> "/yue2.downloading/"
        "builtin-image:moss" -> "/moss_image.downloading/"
        "builtin-image:qwen" -> "/qwen_image21.downloading/"
        "builtin-decision:elephant-1" -> "/elephant-1.downloading/"
        else -> if (activeId.startsWith("builtin-llm:")) "/${activeId.removePrefix("builtin-llm:")}.downloading/" else null
    }
    if (legacyDir != null && normalizedPath.contains(legacyDir)) return true
    val rawHint = active.file.trim()
    if (rawHint.isEmpty() ||
        rawHint.contains("准备下载") ||
        rawHint.contains("检查本地已有文件") ||
        rawHint.contains("校验完整性") ||
        rawHint.contains("校验完成") ||
        rawHint.startsWith("正在校验")
    ) {
        return true
    }
    val cleanedHint = rawHint
        .removePrefix("校验 ")
        .removePrefix("复用组件 ")
        .trim()
        .substringAfterLast('/')
    val hintBase = if (cleanedHint.endsWith(".part", ignoreCase = true)) cleanedHint.dropLast(5) else cleanedHint
    return hintBase.isNotEmpty() && baseName.equals(hintBase, ignoreCase = true)
}

/**
 * Scans managed model storage roots for non-empty `*.part` resumable download files while
 * skipping symlinks and bounding traversal depth.
 */
fun scanResumablePartFiles(roots: List<File>, maxDepth: Int = 6, maxResults: Int = 50): List<ResumablePartFile> {
    if (roots.isEmpty() || maxDepth < 0 || maxResults <= 0) return emptyList()
    val seen = LinkedHashSet<String>()
    val found = mutableListOf<ResumablePartFile>()
    fun walk(dir: File, depth: Int) {
        if (depth > maxDepth || !dir.isDirectory) return
        if (runCatching { Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false)) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) continue
            if (child.isDirectory) {
                walk(child, depth + 1)
            } else if (child.isFile && child.name.endsWith(".part", ignoreCase = true) && child.length() > 0L) {
                val canonical = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                if (seen.add(canonical)) {
                    found += ResumablePartFile(path = canonical, name = child.name, bytes = child.length(), lastModifiedMs = child.lastModified())
                }
            }
        }
    }
    for (root in roots) { walk(root, 0) }
    return found.sortedByDescending { it.lastModifiedMs }.take(maxResults)
}

/**
 * Verifies [target] is a regular `.part` file strictly inside one of [allowedRoots] after
 * canonical path resolution so callers can never delete arbitrary files or escape root boundaries.
 */
fun isSafeDeletablePartFile(target: File, allowedRoots: List<File>): Boolean {
    if (!target.name.endsWith(".part", ignoreCase = true)) return false
    if (runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(true)) return false
    if (!target.isFile) return false
    val targetPath = runCatching { target.canonicalFile.toPath() }.getOrNull() ?: return false
    return allowedRoots.any { root ->
        val rootPath = runCatching { root.canonicalFile.toPath() }.getOrNull() ?: return@any false
        targetPath.startsWith(rootPath) && targetPath != rootPath
    }
}

private data class PendingDownloadTask(val id: String, val title: String, val run: suspend (onProgress: (file: String, downloaded: Long, total: Long) -> Unit) -> Unit, val onSuccess: () -> Unit = {})

/**
 * Process-wide download coordinator backed by [ModelDownloadService] so multi-GB model downloads
 * survive app backgrounding, show real notification progress, and never block inference.
 */
object ModelDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val pending = ArrayDeque<PendingDownloadTask>()
    private var currentTask: PendingDownloadTask? = null
    private var currentJob: Job? = null
    private var currentCancelled = false
    private val _state = MutableStateFlow(DownloadManagerState())
    val state: StateFlow<DownloadManagerState> = _state.asStateFlow()
    fun enqueue(context: Context, id: String, title: String, onSuccess: () -> Unit = {}, run: suspend (onProgress: (file: String, downloaded: Long, total: Long) -> Unit) -> Unit): Boolean {
        val appContext = context.applicationContext
        val startNext: PendingDownloadTask?
        synchronized(lock) {
            if (currentTask?.id == id || pending.any { it.id == id }) return false
            val task = PendingDownloadTask(id, title, run, onSuccess)
            if (currentTask == null) { currentTask = task; currentCancelled = false; startNext = task } else { pending.addLast(task); startNext = null }
            publishQueueLocked()
        }
        startForegroundServiceSafe(appContext)
        if (startNext != null) launchTask(appContext, startNext)
        return true
    }
    fun cancelActive() { synchronized(lock) { currentCancelled = true; currentJob?.cancel() } }
    fun cancelAll() {
        synchronized(lock) {
            pending.clear()
            publishQueueLocked()
            if (currentTask != null) currentCancelled = true
            currentJob?.cancel()
        }
    }
    fun cancelQueued(id: String) {
        synchronized(lock) {
            if (currentTask?.id == id) {
                currentCancelled = true
                currentJob?.cancel()
                return
            }
            val iterator = pending.iterator()
            while (iterator.hasNext()) { if (iterator.next().id == id) { iterator.remove(); break } }
            publishQueueLocked()
        }
    }
    fun clearError() { _state.update { it.copy(lastError = null) } }
    fun clearHistory() { _state.update { it.copy(history = emptyList()) } }
    private fun launchTask(appContext: Context, task: PendingDownloadTask) {
        _state.update { it.copy(active = ActiveDownloadState(task.id, task.title, "准备下载…", 0L, 0L, 0L), lastError = null) }; var lastTimeMs = System.currentTimeMillis(); var lastBytes = 0L; var smoothedSpeed = 0L
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var errorMessage: String? = null; var completed = false; var cancelled = false; var lastDoneBytes = 0L
            try {
                task.run { file, done, total ->
                    lastDoneBytes = done.coerceAtLeast(lastDoneBytes)
                    val now = System.currentTimeMillis(); val dt = now - lastTimeMs
                    if (dt >= 400L) {
                        val delta = (done - lastBytes).coerceAtLeast(0L); val instant = (delta * 1000L) / dt
                        smoothedSpeed = if (smoothedSpeed == 0L) instant else (smoothedSpeed * 7 + instant * 3) / 10; lastTimeMs = now; lastBytes = done
                    }
                    _state.update { current -> current.copy(active = ActiveDownloadState(id = task.id, title = task.title, file = file, downloadedBytes = done, totalBytes = total, bytesPerSecond = smoothedSpeed)) }
                }
                completed = true; runCatching { task.onSuccess() }
            } catch (_: CancellationException) {
                cancelled = true
                // User cancelled; keep partial file for future resume.
            } catch (error: Throwable) {
                val mirrorHint = if (HubPreferences.get(appContext).current().mode == HubMirrorMode.Official) {
                    "（如在国内网络环境，可在右上角切换至 HF-Mirror）"
                } else ""
                errorMessage = "${task.title} 下载失败：${error.message ?: error.toString()}$mirrorHint"
            } finally {
                val historyStatus = when {
                    completed -> DownloadHistoryStatus.Completed
                    cancelled -> DownloadHistoryStatus.Cancelled
                    else -> DownloadHistoryStatus.Failed
                }
                val historyEntry = DownloadHistoryEntry(
                    id = task.id,
                    title = task.title,
                    status = historyStatus,
                    detail = errorMessage.orEmpty(),
                    completedBytes = lastDoneBytes,
                    timestampMs = System.currentTimeMillis()
                )
                val next: PendingDownloadTask?
                synchronized(lock) {
                    currentTask = null; currentJob = null
                    next = if (pending.isNotEmpty()) {
                        pending.removeFirst().also { currentTask = it; currentCancelled = false }
                    } else { currentCancelled = false; null }
                    publishQueueLocked()
                }
                _state.update { current ->
                    val updatedHistory = (listOf(historyEntry) + current.history).take(MAX_HISTORY_ENTRIES)
                    current.copy(active = if (next == null) null else current.active, lastError = errorMessage ?: current.lastError,
                        lastCompletedTitle = if (completed) task.title else current.lastCompletedTitle, revision = current.revision + 1, history = updatedHistory)
                }
                if (next != null) { launchTask(appContext, next) }
                // Never call context.stopService() here: if a task fails before Android delivers
                // onStartCommand(), stopping the service before startForeground() triggers
                // ForegroundServiceDidNotStartInTimeException on Android 12+.
                // ModelDownloadService always promotes itself first and then self-stops when active == null.
            }
        }
        val shouldStart = synchronized(lock) {
            if (currentTask === task) {
                currentJob = job
                if (currentCancelled) job.cancel()
                true
            } else {
                false
            }
        }
        if (shouldStart) job.start()
    }
    private const val MAX_HISTORY_ENTRIES = 20
    private fun publishQueueLocked() { val queued = pending.map { QueuedDownloadInfo(it.id, it.title) }; _state.update { it.copy(queue = queued) } }
    private fun startForegroundServiceSafe(context: Context) {
        runCatching {
            val intent = Intent(context, ModelDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) { context.startForegroundService(intent) } else { context.startService(intent) }
        }
    }
}

internal data class DownloadFgsDecision(val mustPromoteForegroundFirst: Boolean, val cancelActiveDownload: Boolean, val stopImmediatelyAfterPromote: Boolean)

internal fun resolveDownloadFgsCommand(action: String?, hasActiveTask: Boolean): DownloadFgsDecision {
    val isCancel = action == ModelDownloadService.ACTION_CANCEL; return DownloadFgsDecision(mustPromoteForegroundFirst = true, cancelActiveDownload = isCancel, stopImmediatelyAfterPromote = !hasActiveTask || isCancel)
}

class ModelDownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    @Volatile private var timedOut = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); ensureChannel() }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        timedOut = false
        val activeBefore = ModelDownloadManager.state.value.active; val decision = resolveDownloadFgsCommand(intent?.action, activeBefore != null)
        // Always satisfy startForegroundService() contract before cancelling or self-stopping.
        if (decision.mustPromoteForegroundFirst) { promoteToForeground(activeBefore) }
        if (decision.cancelActiveDownload) { ModelDownloadManager.cancelActive() }
        val activeAfter = ModelDownloadManager.state.value.active
        if (decision.stopImmediatelyAfterPromote && activeAfter == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId); return START_NOT_STICKY }
        if (activeAfter == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId); return START_NOT_STICKY }
        if (collector == null) {
            var lastNotifyMs = 0L
            collector = serviceScope.launch {
                ModelDownloadManager.state.collect { state ->
                    if (timedOut) return@collect
                    val current = state.active
                    if (current == null) {
                        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 500L || current.downloadedBytes >= current.totalBytes) {
                            lastNotifyMs = now; val manager = getSystemService(NotificationManager::class.java); runCatching { manager.notify(NOTIFICATION_ID, buildNotification(current)) }
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }
    // Manifest explicitly declares android:foregroundServiceType="dataSync"; AGP 8.9 Lint
    // misattributes other non-FGS <service> declarations in the same manifest.
    @SuppressLint("ForegroundServiceType")
    private fun promoteToForeground(active: ActiveDownloadState?) {
        val initial = buildNotification(active)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        collector?.cancel()
        collector = null
        ModelDownloadManager.cancelAll()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }
    override fun onDestroy() {
        collector?.cancel()
        collector = null; super.onDestroy()
    }
    private fun ensureChannel() {
        val localized = AppLanguageManager.localizedContext(this); val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(CHANNEL_ID, localized.getString(com.tiggy.bako.R.string.download_notif_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = localized.getString(com.tiggy.bako.R.string.download_notif_channel_desc); setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
    private fun buildNotification(active: ActiveDownloadState?): Notification {
        val localized = AppLanguageManager.localizedContext(this)
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancelIntent = PendingIntent.getService(this, 1, Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL_ID)
        val title = active?.let { localized.getString(com.tiggy.bako.R.string.download_notif_downloading, it.title) } ?: localized.getString(com.tiggy.bako.R.string.download_notif_channel)
        val text = if (active == null) {
            localized.getString(com.tiggy.bako.R.string.download_notif_preparing)
        } else {
            val doneStr = formatBytesCompact(active.downloadedBytes); val totalStr = if (active.totalBytes > 0L) formatBytesCompact(active.totalBytes)
            else localized.getString(com.tiggy.bako.R.string.common_unknown)
            val speedStr = if (active.bytesPerSecond > 0L) " · ${formatBytesCompact(active.bytesPerSecond)}/s" else ""
            "$doneStr / $totalStr$speedStr"
        }
        builder.setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(title).setContentText(text).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, localized.getString(com.tiggy.bako.R.string.common_cancel), cancelIntent).build())
        val fraction = if (active != null && active.totalBytes > 0L) active.fraction else null; val chipText = fraction?.let { "${(it * 100f).toInt().coerceIn(0, 100)}%" }
        LiveUpdateNotificationHelper.applyProgressAndLiveUpdate(builder = builder, fraction = fraction, shortChipText = chipText, title = title, content = text, business = "bako_download"); return builder.build()
    }
    companion object {
        private const val CHANNEL_ID = "omni_model_download"
        private const val NOTIFICATION_ID = 4102
        internal const val ACTION_CANCEL = "com.tiggy.bako.action.CANCEL_DOWNLOAD"
    }
}

fun formatBytesCompact(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(Locale.getDefault(), "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> String.format(Locale.getDefault(), "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1_000.0)
    else -> "$bytes B"
}
