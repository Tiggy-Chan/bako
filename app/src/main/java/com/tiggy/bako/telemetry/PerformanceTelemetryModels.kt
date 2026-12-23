package com.tiggy.bako.telemetry

import java.util.Locale
import kotlin.math.roundToInt

enum class ComputeUnit { CPU, GPU, NPU }

enum class InferencePhase { Idle, Loading, Prefill, Decode, Diffusion, Audio, Vision, Decision }

enum class ThermalLevel { Nominal, Light, Moderate, Severe, Critical }

enum class MetricKind { PREFILL, DECODE, STEP_SPEED, NPU, GPU, CPU, RAM, TEMP }

enum class MetricSeverity { Normal, Accent, Warning, Danger }

data class TelemetryMetricPill(
    val kind: MetricKind,
    val shortLabel: String,
    val valueText: String,
    val active: Boolean,
    val priority: Int,
    val severity: MetricSeverity = MetricSeverity.Normal
)

data class CompactDockSelection(
    val visible: List<TelemetryMetricPill>,
    val hiddenActiveCount: Int
)

data class ActiveWorkloadTelemetry(
    val turnToken: Long = 0L,
    val modality: String = "",
    val phase: InferencePhase = InferencePhase.Idle,
    val backendLabel: String = "",
    val activeUnits: Set<ComputeUnit> = emptySet(),
    val isRemote: Boolean = false,
    val isEstimate: Boolean = false,
    val prefillTokPerSec: Double? = null,
    val prefillElapsedSec: Double? = null,
    val decodeTokPerSec: Double? = null,
    val ttftMs: Long? = null,
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0,
    val stepSecondsPerIt: Float? = null,
    val stepCurrent: Int = 0,
    val stepTotal: Int = 0,
    val stageLabel: String = "",
    val updatedAtMs: Long = 0L,
    val lastCompletedAtMs: Long = 0L
) {
    val isActive: Boolean get() = phase != InferencePhase.Idle
}

data class SystemTelemetrySnapshot(
    val totalRamBytes: Long = 0L,
    val availRamBytes: Long = 0L,
    val appPssBytes: Long = 0L,
    val lowMemory: Boolean = false,
    val cpuPercent: Float? = null,
    val cpuCores: Int = 0,
    val gpuBusyPercent: Float? = null,
    val gpuFreqMhz: Int? = null,
    val batteryTempC: Float? = null,
    val socTempC: Float? = null,
    val socTempLabel: String = "SoC",
    val thermalLevel: ThermalLevel = ThermalLevel.Nominal,
    val thermalHeadroom: Float? = null,
    val hasHexagonNpu: Boolean = false,
    val gpuName: String = "",
    val sampledAtMs: Long = 0L
) {
    val usedRamBytes: Long get() = (totalRamBytes - availRamBytes).coerceAtLeast(0L)
    val displayTempC: Float? get() = socTempC ?: batteryTempC
}

data class PerformanceDockState(
    val enabled: Boolean = true,
    val expanded: Boolean = false,
    val posXFraction: Float = 1.0f,
    val posYFraction: Float = 1.0f,
    val system: SystemTelemetrySnapshot = SystemTelemetrySnapshot(),
    val workload: ActiveWorkloadTelemetry = ActiveWorkloadTelemetry()
)

object PerformanceMetricSelector {
    const val RECENT_THROUGHPUT_HOLD_MS = 12_000L
    private const val GB = 1_000_000_000.0
    private val HEX_SESSION_REGEX = Regex("""(?:HTP×(\d+)|(\d+)×会话)""", RegexOption.IGNORE_CASE)

    /**
     * Parses a real runtime backend label (e.g. from `LlamaChatSession::ActiveBackendLabel`,
     * `VideoEngine`, `SpeechEngine`, etc.) into active hardware units. Remote peer executions
     * intentionally map to an empty set so local NPU/GPU/CPU pills are never falsely lit up.
     */
    fun parseActiveComputeUnits(backendLabel: String): Set<ComputeUnit> {
        val raw = backendLabel.trim()
        if (raw.isEmpty()) return emptySet()
        val lower = raw.lowercase(Locale.ROOT)
        if (lower.contains("远端") || lower.contains("remote")) return emptySet()

        val units = linkedSetOf<ComputeUnit>()
        val hasNpu = lower.contains("htp") || lower.contains("hexagon") || lower.contains("npu")
        val hasGpu = lower.contains("opencl") || lower.contains("vulkan") || lower.contains("metal") ||
            lower.contains("gpu") || lower.contains("adreno") || lower.contains("mali")
        val hasCpuHint = lower.contains("cpu") || lower.contains("三端协同") ||
            lower.contains("output→cpu") || lower.contains("混合") || lower.contains("层")

        if (hasNpu) units += ComputeUnit.NPU
        if (hasGpu) units += ComputeUnit.GPU
        if (hasCpuHint || (!hasNpu && !hasGpu)) units += ComputeUnit.CPU
        return units
    }

    fun formatCompactNpuLabel(backendLabel: String): String {
        val match = HEX_SESSION_REGEX.find(backendLabel)
        val sessions = match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: match?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
        return if (sessions != null) "HTP×$sessions" else "HTP"
    }

    fun formatCompactGpuLabel(backendLabel: String): String {
        val lower = backendLabel.lowercase(Locale.ROOT)
        return when {
            lower.contains("opencl") -> "CL"
            lower.contains("vulkan") -> "VK"
            lower.contains("metal") -> "MTL"
            else -> "ON"
        }
    }

    fun formatTokPerSec(rate: Double, approximate: Boolean = false): String {
        val prefix = if (approximate) "~" else ""
        return when {
            rate >= 100.0 -> String.format(Locale.US, "%s%.0ft/s", prefix, rate)
            rate >= 10.0 -> String.format(Locale.US, "%s%.1ft/s", prefix, rate)
            else -> String.format(Locale.US, "%s%.1ft/s", prefix, rate)
        }
    }

    fun formatGb(bytes: Long): String = String.format(Locale.US, "%.1f", (bytes.coerceAtLeast(0L) / GB))

    fun selectCompactPills(
        state: PerformanceDockState,
        maxSlots: Int,
        nowMs: Long
    ): CompactDockSelection {
        val limit = maxSlots.coerceAtLeast(1)
        val w = state.workload
        val s = state.system
        val isRecent = !w.isActive && w.lastCompletedAtMs > 0L && (nowMs - w.lastCompletedAtMs) in 0L..RECENT_THROUGHPUT_HOLD_MS
        val showWorkload = w.isActive || isRecent

        val candidates = mutableListOf<TelemetryMetricPill>()

        if (showWorkload) {
            when (w.phase) {
                InferencePhase.Loading -> {
                    candidates += TelemetryMetricPill(
                        kind = MetricKind.STEP_SPEED,
                        shortLabel = "LOAD",
                        valueText = if (w.isRemote) "NET" else "…",
                        active = true,
                        priority = 95,
                        severity = MetricSeverity.Accent
                    )
                }
                InferencePhase.Prefill -> {
                    val text = when {
                        w.prefillTokPerSec != null && w.prefillTokPerSec > 0.0 -> formatTokPerSec(w.prefillTokPerSec, w.isEstimate)
                        w.prefillElapsedSec != null && w.prefillElapsedSec >= 0.0 -> String.format(Locale.US, "%.1fs", w.prefillElapsedSec)
                        else -> "…"
                    }
                    candidates += TelemetryMetricPill(
                        kind = MetricKind.PREFILL,
                        shortLabel = "PF",
                        valueText = text,
                        active = true,
                        priority = 100,
                        severity = MetricSeverity.Accent
                    )
                }
                InferencePhase.Decode -> {
                    val decText = w.decodeTokPerSec?.takeIf { it > 0.0 }?.let { formatTokPerSec(it, w.isEstimate) }
                        ?: if (w.generatedTokens > 0) "${if (w.isEstimate) "~" else ""}${w.generatedTokens}t" else "…"
                    candidates += TelemetryMetricPill(
                        kind = MetricKind.DECODE,
                        shortLabel = "DEC",
                        valueText = decText,
                        active = true,
                        priority = 110,
                        severity = MetricSeverity.Accent
                    )
                    w.prefillTokPerSec?.takeIf { it > 0.0 }?.let { pf ->
                        candidates += TelemetryMetricPill(
                            kind = MetricKind.PREFILL,
                            shortLabel = "PF",
                            valueText = formatTokPerSec(pf, w.isEstimate),
                            active = true,
                            priority = 88,
                            severity = MetricSeverity.Accent
                        )
                    }
                }
                InferencePhase.Diffusion, InferencePhase.Audio, InferencePhase.Vision, InferencePhase.Decision -> {
                    val text = when {
                        w.stepTotal > 0 && w.stepSecondsPerIt != null && w.stepSecondsPerIt > 0f ->
                            String.format(Locale.US, "%d/%d %.1fs", w.stepCurrent, w.stepTotal, w.stepSecondsPerIt)
                        w.stepTotal > 0 -> "${w.stepCurrent}/${w.stepTotal}"
                        w.stepSecondsPerIt != null && w.stepSecondsPerIt > 0f ->
                            String.format(Locale.US, "%.1fs", w.stepSecondsPerIt)
                        w.stageLabel.isNotBlank() -> w.stageLabel.take(8)
                        else -> "RUN"
                    }
                    candidates += TelemetryMetricPill(
                        kind = MetricKind.STEP_SPEED,
                        shortLabel = when (w.phase) {
                            InferencePhase.Diffusion -> "STEP"
                            InferencePhase.Audio -> "AUD"
                            InferencePhase.Vision -> "VIS"
                            InferencePhase.Decision -> "DEC"
                            else -> "RUN"
                        },
                        valueText = text,
                        active = true,
                        priority = 105,
                        severity = MetricSeverity.Accent
                    )
                }
                InferencePhase.Idle -> {
                    w.decodeTokPerSec?.takeIf { it > 0.0 }?.let { dec ->
                        candidates += TelemetryMetricPill(
                            kind = MetricKind.DECODE,
                            shortLabel = "DEC",
                            valueText = formatTokPerSec(dec, w.isEstimate),
                            active = true,
                            priority = 110,
                            severity = MetricSeverity.Normal
                        )
                    }
                    w.prefillTokPerSec?.takeIf { it > 0.0 }?.let { pf ->
                        candidates += TelemetryMetricPill(
                            kind = MetricKind.PREFILL,
                            shortLabel = "PF",
                            valueText = formatTokPerSec(pf, w.isEstimate),
                            active = true,
                            priority = 88,
                            severity = MetricSeverity.Normal
                        )
                    }
                }
            }

            val hasRecentLlmSummary = w.isActive || w.decodeTokPerSec != null || w.prefillTokPerSec != null
            if (hasRecentLlmSummary && ComputeUnit.NPU in w.activeUnits) {
                candidates += TelemetryMetricPill(
                    kind = MetricKind.NPU,
                    shortLabel = "NPU",
                    valueText = formatCompactNpuLabel(w.backendLabel),
                    active = w.isActive,
                    priority = 92,
                    severity = if (w.isActive) MetricSeverity.Accent else MetricSeverity.Normal
                )
            }
        }

        val gpuWorkloadActive = (w.isActive || (isRecent && (w.decodeTokPerSec != null || w.prefillTokPerSec != null))) &&
            ComputeUnit.GPU in w.activeUnits
        val gpuBusy = s.gpuBusyPercent?.takeIf { it >= 0f }
        if (gpuWorkloadActive || (gpuBusy != null && gpuBusy >= 15f)) {
            val gpuText = if (gpuBusy != null) {
                "${gpuBusy.roundToInt()}%"
            } else {
                formatCompactGpuLabel(w.backendLabel)
            }
            candidates += TelemetryMetricPill(
                kind = MetricKind.GPU,
                shortLabel = "GPU",
                valueText = gpuText,
                active = w.isActive || (gpuBusy != null && gpuBusy >= 15f),
                priority = if (gpuWorkloadActive) 90 else 65,
                severity = if (w.isActive && ComputeUnit.GPU in w.activeUnits) MetricSeverity.Accent else MetricSeverity.Normal
            )
        }

        val cpuWorkloadActive = w.isActive && ComputeUnit.CPU in w.activeUnits
        val cpuPct = s.cpuPercent?.takeIf { it >= 0f }
        if (cpuWorkloadActive || (cpuPct != null && cpuPct >= 18f)) {
            val cpuText = if (cpuPct != null) "${cpuPct.roundToInt()}%" else "ON"
            candidates += TelemetryMetricPill(
                kind = MetricKind.CPU,
                shortLabel = "CPU",
                valueText = cpuText,
                active = true,
                priority = if (cpuWorkloadActive) 78 else 60,
                severity = if (cpuPct != null && cpuPct >= 85f) MetricSeverity.Warning else MetricSeverity.Normal
            )
        }

        val tempC = s.displayTempC
        if (tempC != null || s.thermalLevel >= ThermalLevel.Moderate) {
            val isSocTemp = s.socTempC != null
            val warnThresh = if (isSocTemp) 65f else 40f
            val dangerThresh = if (isSocTemp) 78f else 44f
            val tempSeverity = when {
                s.thermalLevel >= ThermalLevel.Severe || (tempC != null && tempC >= dangerThresh) -> MetricSeverity.Danger
                s.thermalLevel == ThermalLevel.Moderate || (tempC != null && tempC >= warnThresh) -> MetricSeverity.Warning
                else -> MetricSeverity.Normal
            }
            val tempPriority = when (tempSeverity) {
                MetricSeverity.Danger -> 98
                MetricSeverity.Warning -> 85
                else -> 40
            }
            val tempText = when {
                tempC != null -> "${tempC.roundToInt()}°C"
                s.thermalLevel >= ThermalLevel.Severe -> "HOT"
                else -> "WARM"
            }
            candidates += TelemetryMetricPill(
                kind = MetricKind.TEMP,
                shortLabel = "",
                valueText = tempText,
                active = tempSeverity != MetricSeverity.Normal,
                priority = tempPriority,
                severity = tempSeverity
            )
        }

        if (s.totalRamBytes > 0L) {
            val availGb = s.availRamBytes / GB
            val ramSeverity = when {
                s.lowMemory || availGb < 1.2 -> MetricSeverity.Danger
                availGb < 2.0 -> MetricSeverity.Warning
                else -> MetricSeverity.Normal
            }
            val ramPriority = when {
                ramSeverity == MetricSeverity.Danger -> 99
                ramSeverity == MetricSeverity.Warning -> 82
                w.isActive -> 72
                else -> 50
            }
            val ramText = if (ramSeverity != MetricSeverity.Normal) {
                "-${formatGb(s.availRamBytes)}G"
            } else {
                "${formatGb(s.usedRamBytes)}/${formatGb(s.totalRamBytes)}G"
            }
            candidates += TelemetryMetricPill(
                kind = MetricKind.RAM,
                shortLabel = "RAM",
                valueText = ramText,
                active = ramSeverity != MetricSeverity.Normal,
                priority = ramPriority,
                severity = ramSeverity
            )
        }

        val sorted = candidates.sortedByDescending { it.priority }
        val visible = sorted.take(limit)
        val hiddenActiveCount = sorted.drop(limit).count { it.active }
        return CompactDockSelection(visible = visible, hiddenActiveCount = hiddenActiveCount)
    }
}

/**
 * Sliding-window token throughput estimator used while decoding before the native engine returns
 * final exact `prefillUs` / `decodeUs`. Guards against first-token division-by-zero spikes by
 * requiring at least two samples spanning `>= minSpanNs`.
 */
class SlidingTokenRateMeter(
    private val windowNs: Long = 1_500_000_000L,
    private val minSpanNs: Long = 120_000_000L
) {
    private data class Sample(val timeNs: Long, val deltaTokens: Int)
    private val samples = ArrayDeque<Sample>()

    fun reset() {
        samples.clear()
    }

    fun record(timeNs: Long, deltaTokens: Int = 1): Double? {
        if (deltaTokens > 0) {
            samples.addLast(Sample(timeNs, deltaTokens))
        }
        prune(timeNs)
        if (samples.size < 2) return null
        val oldest = samples.first()
        val spanNs = timeNs - oldest.timeNs
        if (spanNs < minSpanNs) return null
        var tokensAfterOldest = 0
        for (i in 1 until samples.size) {
            tokensAfterOldest += samples[i].deltaTokens
        }
        if (tokensAfterOldest <= 0) return null
        return tokensAfterOldest * 1_000_000_000.0 / spanNs.toDouble()
    }

    fun currentRate(): Double? {
        if (samples.size < 2) return null
        val oldest = samples.first()
        val newest = samples.last()
        val spanNs = newest.timeNs - oldest.timeNs
        if (spanNs < minSpanNs) return null
        var tokensAfterOldest = 0
        for (i in 1 until samples.size) {
            tokensAfterOldest += samples[i].deltaTokens
        }
        if (tokensAfterOldest <= 0) return null
        return tokensAfterOldest * 1_000_000_000.0 / spanNs.toDouble()
    }

    private fun prune(nowNs: Long) {
        val cutoff = nowNs - windowNs
        while (samples.size > 2 && samples.first().timeNs < cutoff) {
            samples.removeFirst()
        }
    }
}
