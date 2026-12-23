package com.tiggy.bako.telemetry

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.tiggy.bako.engine.GgufBackendCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Process-wide telemetry bus combining real Android hardware readings with live inference engine
 * timings. Polling runs only while the dock is enabled and the app is in the foreground.
 */
object PerformanceTelemetryHub {
    private const val PREFS_NAME = "bako-perf-dock"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_POS_X = "pos_x_fraction_v2"
    private const val KEY_POS_Y = "pos_y_fraction_v2"
    private const val POLL_ACTIVE_MS = 1_000L
    private const val POLL_IDLE_MS = 2_500L
    private const val TOKEN_EMIT_THROTTLE_MS = 150L

    private val _state = MutableStateFlow(PerformanceDockState())
    val state: StateFlow<PerformanceDockState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val tokenMeter = SlidingTokenRateMeter()

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var sensorReader: AndroidHardwareSensorReader? = null
    @Volatile private var inForeground = false
    @Volatile private var hasHexagonNpu = false
    @Volatile private var gpuName = ""
    @Volatile private var pollingJob: Job? = null

    private var turnStartNs = 0L
    private var firstTokenNs = 0L
    private var generatedTokenCount = 0
    private var lastTokenEmitMs = 0L
    private var activeTurnToken = 0L

    fun ensureInitialized(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            if (sensorReader == null) {
                sensorReader = AndroidHardwareSensorReader(appContext)
            }
            if (prefs == null) {
                val p = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs = p
                val enabled = p.getBoolean(KEY_ENABLED, true)
                val posX = p.getFloat(KEY_POS_X, 1.0f).coerceIn(0f, 1f)
                val posY = p.getFloat(KEY_POS_Y, 1.0f).coerceIn(0f, 1f)
                _state.update { it.copy(enabled = enabled, posXFraction = posX, posYFraction = posY) }
            }
        }
        reconcilePolling()
    }

    fun setAppForeground(foreground: Boolean) {
        inForeground = foreground
        if (!foreground) {
            _state.update { it.copy(expanded = false) }
        }
        reconcilePolling()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        ensureInitialized(context)
        prefs?.edit()?.putBoolean(KEY_ENABLED, enabled)?.apply()
        _state.update { it.copy(enabled = enabled, expanded = if (enabled) it.expanded else false) }
        reconcilePolling()
    }

    fun setExpanded(expanded: Boolean) {
        _state.update { it.copy(expanded = if (it.enabled) expanded else false) }
        reconcilePolling()
    }

    fun setPosition(posXFraction: Float, posYFraction: Float) {
        if (!posXFraction.isFinite() || !posYFraction.isFinite()) return
        val x = posXFraction.coerceIn(0f, 1f)
        val y = posYFraction.coerceIn(0f, 1f)
        prefs?.edit()?.putFloat(KEY_POS_X, x)?.putFloat(KEY_POS_Y, y)?.apply()
        _state.update { it.copy(posXFraction = x, posYFraction = y) }
    }

    fun updateHardwareCapabilities(caps: GgufBackendCapabilities) {
        hasHexagonNpu = caps.hasHexagonRuntime
        gpuName = caps.openClName.ifBlank { caps.vulkanName }
    }

    fun beginLlmTurn(
        modality: String = "chat",
        backendLabel: String,
        estimatedPromptTokens: Int = 0,
        isRemote: Boolean = false
    ): Long {
        val nowMs = SystemClock.elapsedRealtime()
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val token: Long
        synchronized(lock) {
            activeTurnToken++
            token = activeTurnToken
            turnStartNs = nowNs
            firstTokenNs = 0L
            generatedTokenCount = 0
            lastTokenEmitMs = 0L
            tokenMeter.reset()
        }
        val units = if (isRemote) emptySet() else PerformanceMetricSelector.parseActiveComputeUnits(backendLabel)
        _state.update { cur ->
            val newerExists = synchronized(lock) { token < activeTurnToken }
            if (newerExists) return@update cur
            cur.copy(
                workload = ActiveWorkloadTelemetry(
                    turnToken = token,
                    modality = modality,
                    phase = InferencePhase.Prefill,
                    backendLabel = backendLabel,
                    activeUnits = units,
                    isRemote = isRemote,
                    isEstimate = isRemote,
                    promptTokens = estimatedPromptTokens.coerceAtLeast(0),
                    updatedAtMs = nowMs,
                    lastCompletedAtMs = cur.workload.lastCompletedAtMs
                )
            )
        }
        reconcilePolling()
        return token
    }

    fun onLlmToken(chunk: String, turnToken: Long = -1L) {
        if (chunk.isEmpty()) return
        val nowMs = SystemClock.elapsedRealtime()
        val nowNs = SystemClock.elapsedRealtimeNanos()
        var isFirstToken = false
        var ttftMs: Long? = null
        var prefillElapsedSec: Double? = null
        var liveRate: Double? = null
        var currentGenCount = 0
        var shouldEmit = false
        val effectiveToken: Long
        synchronized(lock) {
            if (turnToken > 0L && turnToken != activeTurnToken) return
            if (turnStartNs <= 0L) return
            effectiveToken = activeTurnToken
            generatedTokenCount++
            currentGenCount = generatedTokenCount
            liveRate = tokenMeter.record(nowNs, deltaTokens = 1)
            if (firstTokenNs == 0L) {
                firstTokenNs = nowNs
                isFirstToken = true
                val prefillNs = (nowNs - turnStartNs).coerceAtLeast(0L)
                ttftMs = prefillNs / 1_000_000L
                prefillElapsedSec = prefillNs / 1_000_000_000.0
                lastTokenEmitMs = nowMs
                shouldEmit = true
            } else if (nowMs - lastTokenEmitMs >= TOKEN_EMIT_THROTTLE_MS) {
                lastTokenEmitMs = nowMs
                shouldEmit = true
            }
        }
        if (!shouldEmit) return
        _state.update { cur ->
            val w = cur.workload
            if (!w.isActive || w.turnToken != effectiveToken) return@update cur
            cur.copy(
                workload = w.copy(
                    phase = InferencePhase.Decode,
                    decodeTokPerSec = liveRate ?: w.decodeTokPerSec,
                    ttftMs = if (isFirstToken) ttftMs else w.ttftMs,
                    prefillElapsedSec = if (isFirstToken) prefillElapsedSec else w.prefillElapsedSec,
                    generatedTokens = currentGenCount,
                    updatedAtMs = nowMs
                )
            )
        }
    }

    fun endLlmTurn(
        promptTokens: Int = 0,
        generatedTokens: Int = 0,
        prefillUs: Long = 0L,
        decodeUs: Long = 0L,
        turnToken: Long = -1L,
        completed: Boolean = true
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val meterRate: Double?
        val fallbackGenCount: Int
        val fallbackPrefillSec: Double?
        val effectiveToken: Long
        synchronized(lock) {
            if (turnToken > 0L && turnToken != activeTurnToken) return
            effectiveToken = activeTurnToken
            meterRate = tokenMeter.currentRate()
            fallbackGenCount = generatedTokenCount
            fallbackPrefillSec = if (firstTokenNs > turnStartNs && turnStartNs > 0L) {
                (firstTokenNs - turnStartNs) / 1_000_000_000.0
            } else null
            turnStartNs = 0L
            firstTokenNs = 0L
            generatedTokenCount = 0
            tokenMeter.reset()
        }
        val finalPrompt = promptTokens.coerceAtLeast(0)
        val finalGen = if (generatedTokens > 0) generatedTokens else fallbackGenCount
        val exactPrefillRate = if (finalPrompt > 0 && prefillUs >= 50_000L) {
            finalPrompt * 1_000_000.0 / prefillUs.toDouble()
        } else null
        val exactPrefillSec = if (prefillUs > 0L) prefillUs / 1_000_000.0 else fallbackPrefillSec

        _state.update { cur ->
            val prev = cur.workload
            if (prev.turnToken != effectiveToken) return@update cur
            val safeDecodeUs = if (prev.isEstimate) 50_000L else 1L
            val exactDecodeRate = if (finalGen > 0 && decodeUs >= safeDecodeUs) {
                finalGen * 1_000_000.0 / decodeUs.toDouble()
            } else meterRate
            if (!completed) {
                cur.copy(
                    workload = ActiveWorkloadTelemetry(
                        turnToken = prev.turnToken,
                        modality = prev.modality,
                        phase = InferencePhase.Idle,
                        updatedAtMs = nowMs,
                        lastCompletedAtMs = 0L
                    )
                )
            } else {
                cur.copy(
                    workload = prev.copy(
                        phase = InferencePhase.Idle,
                        prefillTokPerSec = exactPrefillRate ?: prev.prefillTokPerSec,
                        prefillElapsedSec = exactPrefillSec ?: prev.prefillElapsedSec,
                        decodeTokPerSec = exactDecodeRate ?: prev.decodeTokPerSec,
                        promptTokens = if (finalPrompt > 0) finalPrompt else prev.promptTokens,
                        generatedTokens = if (finalGen > 0) finalGen else prev.generatedTokens,
                        updatedAtMs = nowMs,
                        lastCompletedAtMs = nowMs
                    )
                )
            }
        }
        reconcilePolling()
    }

    fun beginStageWorkload(
        modality: String,
        backendLabel: String,
        phase: InferencePhase,
        stageLabel: String = "",
        isRemote: Boolean = false
    ): Long {
        val nowMs = SystemClock.elapsedRealtime()
        val token: Long
        synchronized(lock) {
            activeTurnToken++
            token = activeTurnToken
            turnStartNs = 0L
            firstTokenNs = 0L
            tokenMeter.reset()
        }
        val units = if (isRemote) emptySet() else PerformanceMetricSelector.parseActiveComputeUnits(backendLabel)
        _state.update { cur ->
            val newerExists = synchronized(lock) { token < activeTurnToken }
            if (newerExists) return@update cur
            cur.copy(
                workload = ActiveWorkloadTelemetry(
                    turnToken = token,
                    modality = modality,
                    phase = phase,
                    backendLabel = backendLabel,
                    activeUnits = units,
                    isRemote = isRemote,
                    stageLabel = stageLabel,
                    updatedAtMs = nowMs,
                    lastCompletedAtMs = cur.workload.lastCompletedAtMs
                )
            )
        }
        reconcilePolling()
        return token
    }

    fun updateStageProgress(
        stageLabel: String = "",
        stepCurrent: Int = 0,
        stepTotal: Int = 0,
        secondsPerStep: Float? = null,
        backendLabel: String? = null,
        turnToken: Long = -1L
    ) {
        val effectiveToken = synchronized(lock) {
            if (turnToken > 0L && turnToken != activeTurnToken) return
            activeTurnToken
        }
        val nowMs = SystemClock.elapsedRealtime()
        _state.update { cur ->
            val prev = cur.workload
            if (!prev.isActive || prev.turnToken != effectiveToken) return@update cur
            val nextBackend = backendLabel?.takeIf { it.isNotBlank() } ?: prev.backendLabel
            val nextUnits = if (backendLabel != null && !prev.isRemote) {
                PerformanceMetricSelector.parseActiveComputeUnits(nextBackend)
            } else prev.activeUnits
            cur.copy(
                workload = prev.copy(
                    backendLabel = nextBackend,
                    activeUnits = nextUnits,
                    stageLabel = stageLabel.ifBlank { prev.stageLabel },
                    stepCurrent = if (stepTotal > 0) stepCurrent else prev.stepCurrent,
                    stepTotal = if (stepTotal > 0) stepTotal else prev.stepTotal,
                    stepSecondsPerIt = secondsPerStep ?: prev.stepSecondsPerIt,
                    updatedAtMs = nowMs
                )
            )
        }
    }

    fun endStageWorkload(turnToken: Long = -1L, completed: Boolean = true) {
        val effectiveToken = synchronized(lock) {
            if (turnToken > 0L && turnToken != activeTurnToken) return
            activeTurnToken
        }
        val nowMs = SystemClock.elapsedRealtime()
        _state.update { cur ->
            val prev = cur.workload
            if (prev.turnToken != effectiveToken) return@update cur
            cur.copy(
                workload = if (completed) {
                    prev.copy(
                        phase = InferencePhase.Idle,
                        updatedAtMs = nowMs,
                        lastCompletedAtMs = nowMs
                    )
                } else {
                    ActiveWorkloadTelemetry(
                        turnToken = prev.turnToken,
                        modality = prev.modality,
                        phase = InferencePhase.Idle,
                        updatedAtMs = nowMs,
                        lastCompletedAtMs = 0L
                    )
                }
            )
        }
        reconcilePolling()
    }

    private fun reconcilePolling() {
        synchronized(lock) {
            val shouldRun = inForeground && _state.value.enabled && sensorReader != null
            if (!shouldRun) {
                pollingJob?.cancel()
                pollingJob = null
                return
            }
            if (pollingJob?.isActive == true) return
            pollingJob = scope.launch {
                while (isActive) {
                    val reader = synchronized(lock) {
                        if (!inForeground || !_state.value.enabled) return@synchronized null
                        sensorReader
                    } ?: break
                    val snapshot = runCatching { reader.sample(hasHexagonNpu = hasHexagonNpu, gpuName = gpuName) }.getOrNull()
                    if (!isActive) break
                    if (snapshot != null) {
                        val (liveToken, livePrefillSec) = synchronized(lock) {
                            if (!inForeground || !_state.value.enabled) return@synchronized (-1L to null)
                            if (turnStartNs > 0L && firstTokenNs == 0L) {
                                activeTurnToken to ((SystemClock.elapsedRealtimeNanos() - turnStartNs).coerceAtLeast(0L) / 1_000_000_000.0)
                            } else (activeTurnToken to null)
                        }
                        if (liveToken >= 0L) {
                            _state.update { cur ->
                                if (!cur.enabled || !inForeground) return@update cur
                                val nextWorkload = if (cur.workload.phase == InferencePhase.Prefill &&
                                    cur.workload.turnToken == liveToken && livePrefillSec != null
                                ) {
                                    cur.workload.copy(prefillElapsedSec = livePrefillSec)
                                } else {
                                    cur.workload
                                }
                                cur.copy(system = snapshot, workload = nextWorkload)
                            }
                        }
                    }
                    val cur = _state.value
                    val delayMs = if (cur.expanded || cur.workload.isActive) POLL_ACTIVE_MS else POLL_IDLE_MS
                    delay(delayMs)
                }
            }
        }
    }
}
