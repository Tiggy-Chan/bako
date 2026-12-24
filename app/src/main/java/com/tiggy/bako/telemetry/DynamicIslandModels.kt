package com.tiggy.bako.telemetry

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Prioritized live activities displayed inside the cutout-aware Bako Dynamic Island. */
enum class DynamicIslandActivityKind {
    Approval,
    Recording,
    Inference,
    Download,
    Playback,
    Connectivity,
    Hardware
}

/** Pure geometric description of the top-center status bar and hardware camera cutout. */
data class DynamicIslandCutoutSpec(
    val hasCenterCutout: Boolean,
    val cutoutWidthDp: Float,
    val statusBarHeightDp: Float,
    val cutoutBottomDp: Float,
    val safeSideMarginDp: Float = 96f
)

/** Real-time snapshot aggregated from existing app coordinators (zero synthetic data). */
data class DynamicIslandInput(
    val telemetry: PerformanceDockState = PerformanceDockState(),
    val pendingApprovalTool: String? = null,
    val isRecordingVoice: Boolean = false,
    val isVoiceCallRecording: Boolean = false,
    val recordingSeconds: Int = 0,
    val recordingAmplitude: Float = 0f,
    val activeDownloadTitle: String? = null,
    val downloadFraction: Float = 0f,
    val downloadDownloadedBytes: Long = 0L,
    val downloadTotalBytes: Long = 0L,
    val downloadBytesPerSec: Long = 0L,
    val downloadQueueCount: Int = 0,
    val playingMediaTitle: String? = null,
    val playingIsMusic: Boolean = false,
    val localApiRunning: Boolean = false,
    val localApiPort: Int = 0,
    val pendingPairCount: Int = 0,
    val remotePeerName: String? = null,
    val remotePeerOnline: Boolean = false,
    val remotePeerLatencyMs: Long? = null
)

data class DynamicIslandCompactState(
    val primaryKind: DynamicIslandActivityKind,
    val leftText: String,
    val rightText: String,
    val severity: MetricSeverity,
    val isPulsing: Boolean,
    val activeActivityCount: Int,
    val extraText: String? = null
)

/**
 * Pure Kotlin cutout detection + priority arbitration for Bako Dynamic Island.
 * Keeps compact wings tightly bounded so they never collide with status-bar clock or icons.
 */
object DynamicIslandSelector {

    /**
     * Detects a centered top punch-hole camera cutout using raw pixel bounds.
     * Rejects negative/out-of-bounds rects, corner cutouts, off-center cutouts (>4%), or no cutout.
     */
    fun detectCenterCutout(
        screenWidthPx: Int,
        statusBarHeightPx: Int,
        cutoutLeftPx: Int,
        cutoutRightPx: Int,
        cutoutBottomPx: Int,
        density: Float
    ): DynamicIslandCutoutSpec {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val statusBarDp = statusBarHeightPx.coerceAtLeast(0) / safeDensity
        if (
            screenWidthPx <= 0 ||
            cutoutLeftPx < 0 ||
            cutoutRightPx <= cutoutLeftPx ||
            cutoutRightPx > screenWidthPx ||
            cutoutBottomPx <= 0
        ) {
            return DynamicIslandCutoutSpec(
                hasCenterCutout = false,
                cutoutWidthDp = 0f,
                statusBarHeightDp = statusBarDp,
                cutoutBottomDp = statusBarDp
            )
        }
        val cutoutWidthPx = cutoutRightPx.toLong() - cutoutLeftPx.toLong()
        val cutoutWidthDp = cutoutWidthPx.toFloat() / safeDensity
        val cutoutBottomDp = cutoutBottomPx.toFloat() / safeDensity
        val screenCenterPx = screenWidthPx * 0.5f
        val cutoutCenterPx = (cutoutLeftPx.toLong() + cutoutRightPx.toLong()) * 0.5f
        val offsetRatio = abs(cutoutCenterPx - screenCenterPx) / screenWidthPx.toFloat()
        val isCentered = offsetRatio <= 0.04f && cutoutWidthDp in 12f..96f
        val sidePx = minOf(cutoutLeftPx, screenWidthPx - cutoutRightPx).coerceAtLeast(0)
        val safeSideDp = (sidePx / safeDensity).coerceAtLeast(68f)
        return DynamicIslandCutoutSpec(
            hasCenterCutout = isCentered,
            cutoutWidthDp = if (isCentered) cutoutWidthDp else 0f,
            statusBarHeightDp = statusBarDp,
            cutoutBottomDp = if (isCentered) maxOf(statusBarDp, cutoutBottomDp) else statusBarDp,
            safeSideMarginDp = safeSideDp
        )
    }

    private fun safePct(fraction: Float): Int {
        if (!fraction.isFinite()) return 0
        return (fraction.coerceIn(0f, 1f) * 100f).roundToInt()
    }

    fun select(
        input: DynamicIslandInput,
        nowMs: Long,
        approvalLabel: String = "Approve",
        pairingLabel: String = "Pair"
    ): DynamicIslandCompactState {
        val w = input.telemetry.workload
        val s = input.telemetry.system
        val hasApproval = !input.pendingApprovalTool.isNullOrBlank()
        val hasRecording = input.isRecordingVoice
        val hasInference = w.isActive
        val hasDownload = !input.activeDownloadTitle.isNullOrBlank()
        val hasPlayback = !input.playingMediaTitle.isNullOrBlank()
        val hasConnectivity = input.localApiRunning || input.pendingPairCount > 0 || !input.remotePeerName.isNullOrBlank()

        val activeCount = listOf(
            hasApproval,
            hasRecording,
            hasInference,
            hasDownload,
            hasPlayback,
            input.pendingPairCount > 0
        ).count { it }

        // 1. Agent tool approval (highest urgency)
        if (hasApproval) {
            val toolShort = compactSnippet(input.pendingApprovalTool.orEmpty(), 5)
            return DynamicIslandCompactState(
                primaryKind = DynamicIslandActivityKind.Approval,
                leftText = approvalLabel,
                rightText = toolShort.ifEmpty { "!" },
                severity = MetricSeverity.Warning,
                isPulsing = true,
                activeActivityCount = activeCount
            )
        }

        // 2. Voice recording
        if (hasRecording) {
            val secs = input.recordingSeconds.coerceAtLeast(0)
            val timer = String.format(Locale.US, "%d:%02d", secs / 60, secs % 60)
            return DynamicIslandCompactState(
                primaryKind = DynamicIslandActivityKind.Recording,
                leftText = "REC",
                rightText = timer,
                severity = MetricSeverity.Danger,
                isPulsing = true,
                activeActivityCount = activeCount
            )
        }

        // 3. Active AI inference
        if (hasInference) {
            val left = when (w.phase) {
                InferencePhase.Loading -> "LOAD"
                InferencePhase.Prefill -> "PF"
                InferencePhase.Decode -> "DEC"
                InferencePhase.Diffusion -> if (w.stepTotal > 0) "${w.stepCurrent}/${w.stepTotal}" else compactModality(w.modality)
                InferencePhase.Audio -> if (w.stepTotal > 0) "${w.stepCurrent}/${w.stepTotal}" else "TTS"
                InferencePhase.Vision -> if (w.stepTotal > 0) "${w.stepCurrent}/${w.stepTotal}" else "OCR"
                InferencePhase.Decision -> "JEV"
                InferencePhase.Idle -> compactModality(w.modality)
            }
            val right = when {
                w.phase == InferencePhase.Decode && (w.decodeTokPerSec ?: 0.0).let { it.isFinite() && it > 0.0 } ->
                    PerformanceMetricSelector.formatTokPerSec(w.decodeTokPerSec!!, approximate = true)
                w.phase == InferencePhase.Prefill && (w.prefillTokPerSec ?: 0.0).let { it.isFinite() && it > 0.0 } ->
                    PerformanceMetricSelector.formatTokPerSec(w.prefillTokPerSec!!, w.isEstimate)
                w.phase == InferencePhase.Diffusion && (w.stepSecondsPerIt ?: 0f).let { it.isFinite() && it > 0f } ->
                    String.format(Locale.US, "%.1fs", w.stepSecondsPerIt!!)
                ComputeUnit.NPU in w.activeUnits ->
                    PerformanceMetricSelector.formatCompactNpuLabel(w.backendLabel)
                ComputeUnit.GPU in w.activeUnits ->
                    s.gpuBusyPercent?.takeIf { it.isFinite() }?.let { "G${it.roundToInt()}%" }
                        ?: PerformanceMetricSelector.formatCompactGpuLabel(w.backendLabel)
                else ->
                    s.displayTempC?.takeIf { it.isFinite() }?.let { "${it.roundToInt()}°" } ?: "RUN"
            }
            val unitOrTemp = when {
                ComputeUnit.NPU in w.activeUnits -> PerformanceMetricSelector.formatCompactNpuLabel(w.backendLabel)
                ComputeUnit.GPU in w.activeUnits ->
                    s.gpuBusyPercent?.takeIf { it.isFinite() }?.let { "G${it.roundToInt()}%" }
                        ?: PerformanceMetricSelector.formatCompactGpuLabel(w.backendLabel)
                else -> s.displayTempC?.takeIf { it.isFinite() }?.let { "${it.roundToInt()}°" }
            }
            val extra = unitOrTemp?.takeIf { it != right }
                ?: s.displayTempC?.takeIf { it.isFinite() }?.let { "${it.roundToInt()}°" }?.takeIf { it != right }
            return DynamicIslandCompactState(
                primaryKind = DynamicIslandActivityKind.Inference,
                leftText = left,
                rightText = right,
                severity = MetricSeverity.Accent,
                isPulsing = true,
                activeActivityCount = activeCount,
                extraText = extra
            )
        }

        // 4. Model download queue
        if (hasDownload) {
            val pct = safePct(input.downloadFraction)
            val right = when {
                input.downloadBytesPerSec > 0L -> formatCompactSpeed(input.downloadBytesPerSec)
                input.downloadQueueCount > 0 -> "+${input.downloadQueueCount}"
                else -> "$pct%"
            }
            val extra = if (input.downloadBytesPerSec > 0L && input.downloadQueueCount > 0) "+${input.downloadQueueCount}" else null
            return DynamicIslandCompactState(
                primaryKind = DynamicIslandActivityKind.Download,
                leftText = "↓$pct%",
                rightText = right,
                severity = MetricSeverity.Accent,
                isPulsing = false,
                activeActivityCount = activeCount,
                extraText = extra
            )
        }

        // 5. Music / TTS playback
        if (hasPlayback) {
            val label = compactSnippet(input.playingMediaTitle.orEmpty(), 5)
            return DynamicIslandCompactState(
                primaryKind = DynamicIslandActivityKind.Playback,
                leftText = if (input.playingIsMusic) "♪" else "TTS",
                rightText = label.ifEmpty { "ON" },
                severity = MetricSeverity.Accent,
                isPulsing = false,
                activeActivityCount = activeCount
            )
        }

        // 6. Pending LAN pairing or active Local API / Remote Peer
        if (hasConnectivity) {
            if (input.pendingPairCount > 0) {
                return DynamicIslandCompactState(
                    primaryKind = DynamicIslandActivityKind.Connectivity,
                    leftText = pairingLabel,
                    rightText = "+${input.pendingPairCount}",
                    severity = MetricSeverity.Warning,
                    isPulsing = true,
                    activeActivityCount = activeCount
                )
            }
            if (!input.remotePeerName.isNullOrBlank()) {
                return DynamicIslandCompactState(
                    primaryKind = DynamicIslandActivityKind.Connectivity,
                    leftText = "PEER",
                    rightText = input.remotePeerLatencyMs?.takeIf { it >= 0L }?.let { "${it}ms" }
                        ?: if (input.remotePeerOnline) "ON" else "OFF",
                    severity = if (input.remotePeerOnline) MetricSeverity.Normal else MetricSeverity.Warning,
                    isPulsing = false,
                    activeActivityCount = activeCount
                )
            }
            if (input.localApiRunning) {
                return DynamicIslandCompactState(
                    primaryKind = DynamicIslandActivityKind.Connectivity,
                    leftText = "API",
                    rightText = if (input.localApiPort > 0) ":${input.localApiPort}" else "ON",
                    severity = MetricSeverity.Normal,
                    isPulsing = false,
                    activeActivityCount = activeCount
                )
            }
        }

        // 7. Hardware telemetry (idle fallback)
        val selection = PerformanceMetricSelector.selectCompactPills(input.telemetry, maxSlots = 2, nowMs = nowMs)
        val ramText = if (s.totalRamBytes > 0L) "${PerformanceMetricSelector.formatGb(s.usedRamBytes)}G" else "—"
        val tempC = s.displayTempC?.takeIf { it.isFinite() }
        val isSoc = s.socTempC != null
        val tempWarn = if (isSoc) 65f else 40f
        val tempDanger = if (isSoc) 78f else 44f
        val tempSeverity = when {
            s.thermalLevel >= ThermalLevel.Severe || (tempC != null && tempC >= tempDanger) -> MetricSeverity.Danger
            s.thermalLevel == ThermalLevel.Moderate || (tempC != null && tempC >= tempWarn) -> MetricSeverity.Warning
            else -> MetricSeverity.Normal
        }
        val gpuPct = s.gpuBusyPercent?.takeIf { it.isFinite() && it >= 20f }
        val rightIsGpu = tempSeverity < MetricSeverity.Warning && gpuPct != null
        val rightIsTemp = (tempSeverity >= MetricSeverity.Warning && tempC != null) || (!rightIsGpu && tempC != null)
        val rightHw = when {
            rightIsTemp && tempC != null -> "${tempC.roundToInt()}°"
            rightIsGpu && gpuPct != null -> "G${gpuPct.roundToInt()}%"
            selection.visible.size >= 2 -> selection.visible[1].valueText
            else -> "OK"
        }
        val overallSeverity = when {
            s.lowMemory || tempSeverity == MetricSeverity.Danger -> MetricSeverity.Danger
            tempSeverity == MetricSeverity.Warning -> MetricSeverity.Warning
            else -> MetricSeverity.Normal
        }
        val extraHw = when {
            rightIsGpu && tempC != null -> "${tempC.roundToInt()}°"
            rightIsTemp && s.cpuPercent?.takeIf { it.isFinite() && it >= 1f } != null -> "C${s.cpuPercent.roundToInt()}%"
            else -> null
        }
        return DynamicIslandCompactState(
            primaryKind = DynamicIslandActivityKind.Hardware,
            leftText = ramText,
            rightText = rightHw,
            severity = overallSeverity,
            isPulsing = false,
            activeActivityCount = 0,
            extraText = extraHw
        )
    }

    fun formatCompactSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "—"
        val mb = bytesPerSec / (1024.0 * 1024.0)
        return when {
            mb >= 100.0 -> String.format(Locale.US, "%.0fM/s", mb)
            mb >= 1.0 -> String.format(Locale.US, "%.1fM/s", mb)
            else -> String.format(Locale.US, "%.0fK/s", bytesPerSec / 1024.0)
        }
    }

    private fun compactModality(modality: String): String = when (modality.lowercase(Locale.ROOT)) {
        "image", "enhance" -> "IMG"
        "video" -> "VID"
        "music" -> "MUS"
        "tts" -> "TTS"
        "asr", "s2s" -> "ASR"
        "ocr" -> "OCR"
        "decision" -> "DEC"
        else -> "AI"
    }

    private fun compactSnippet(raw: String, maxChars: Int): String {
        val clean = raw.trim().replace("\n", " ")
        if (clean.length <= maxChars) return clean
        return clean.take(maxChars) + "…"
    }
}
