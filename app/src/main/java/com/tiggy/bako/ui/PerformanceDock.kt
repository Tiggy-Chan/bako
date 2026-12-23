package com.tiggy.bako.ui

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.R
import com.tiggy.bako.telemetry.ActiveWorkloadTelemetry
import com.tiggy.bako.telemetry.ComputeUnit
import com.tiggy.bako.telemetry.InferencePhase
import com.tiggy.bako.telemetry.MetricSeverity
import com.tiggy.bako.telemetry.PerformanceDockState
import com.tiggy.bako.telemetry.PerformanceMetricSelector
import com.tiggy.bako.telemetry.PerformanceTelemetryHub
import com.tiggy.bako.telemetry.SystemTelemetrySnapshot
import com.tiggy.bako.telemetry.ThermalLevel
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Restrained floating hardware telemetry dock. In its collapsed pill form it shows only active
 * or alert metrics (hiding idle units); tapping expands the full real-time instrument panel.
 */
@Composable
fun PerformanceDockOverlay(
    hazeState: HazeState? = null,
    modifier: Modifier = Modifier,
    hidden: Boolean = false
) {
    val state by PerformanceTelemetryHub.state.collectAsStateWithLifecycle()
    if (!state.enabled || hidden) return

    BackHandler(enabled = state.expanded) {
        PerformanceTelemetryHub.setExpanded(false)
    }

    val context = LocalContext.current
    val density = LocalDensity.current
    val layoutDir = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()
    val hiddenHint = tr(R.string.perf_dock_hidden_hint)
    val dockTitle = tr(R.string.perf_dock_title)

    var expiryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.workload.lastCompletedAtMs, state.workload.isActive) {
        if (!state.workload.isActive && state.workload.lastCompletedAtMs > 0L) {
            val remaining = PerformanceMetricSelector.RECENT_THROUGHPUT_HOLD_MS -
                (SystemClock.elapsedRealtime() - state.workload.lastCompletedAtMs)
            if (remaining > 0L) {
                delay(remaining + 150L)
                expiryTick++
            }
        }
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navPadding = WindowInsets.navigationBars.asPaddingValues()
    val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
    val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()

    val startSafeDp = maxOf(navPadding.calculateLeftPadding(layoutDir), cutoutPadding.calculateLeftPadding(layoutDir)) + 12.dp
    val endSafeDp = maxOf(navPadding.calculateRightPadding(layoutDir), cutoutPadding.calculateRightPadding(layoutDir)) + 12.dp
    val topSafeDp = maxOf(statusTop, cutoutPadding.calculateTopPadding()) + 56.dp + 6.dp
    val bottomSafeDp = maxOf(navPadding.calculateBottomPadding(), imeBottom, cutoutPadding.calculateBottomPadding()) + 88.dp

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val containerW = with(density) { maxWidth.toPx() }
        val containerH = with(density) { maxHeight.toPx() }
        val startPadPx = with(density) { startSafeDp.toPx() }
        val endPadPx = with(density) { endSafeDp.toPx() }
        val topPadPx = with(density) { topSafeDp.toPx() }
        val bottomPadPx = with(density) { bottomSafeDp.toPx() }
        val maxSlots = if (maxWidth >= 600.dp) 6 else 4
        val panelWidth = (maxWidth - startSafeDp - endSafeDp).coerceAtMost(336.dp)
        val panelMaxHeight = (maxHeight - topSafeDp - maxOf(navPadding.calculateBottomPadding(), imeBottom) - 16.dp).coerceAtLeast(180.dp)

        var pillSize by remember { mutableStateOf(IntSize.Zero) }
        val maxX = (containerW - startPadPx - endPadPx - pillSize.width).coerceAtLeast(0f)
        val maxY = (containerH - topPadPx - bottomPadPx - pillSize.height).coerceAtLeast(0f)
        val latestMaxX by rememberUpdatedState(maxX)
        val latestMaxY by rememberUpdatedState(maxY)

        val xAnim = remember { Animatable(0f) }
        val yAnim = remember { Animatable(0f) }
        var dragging by remember { mutableStateOf(false) }
        var snapping by remember { mutableStateOf(false) }
        var dragX by remember { mutableFloatStateOf(0f) }
        var dragY by remember { mutableFloatStateOf(0f) }

        LaunchedEffect(state.posXFraction, state.posYFraction, maxX, maxY, dragging, snapping) {
            if (!dragging && !snapping) {
                val targetX = (state.posXFraction * maxX).coerceIn(0f, maxX)
                val targetY = (state.posYFraction * maxY).coerceIn(0f, maxY)
                xAnim.snapTo(targetX)
                yAnim.snapTo(targetY)
                dragX = targetX
                dragY = targetY
            }
        }

        val nowMs = remember(state.system.sampledAtMs, state.workload.updatedAtMs, expiryTick) {
            SystemClock.elapsedRealtime()
        }
        val selection = remember(state, maxSlots, nowMs) {
            PerformanceMetricSelector.selectCompactPills(state, maxSlots = maxSlots, nowMs = nowMs)
        }

        // Expanded scrim + panel (single AnimatedVisibility with animateEnterExit on card)
        AnimatedVisibility(
            visible = state.expanded,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(120))
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(LocalOmniPalette.current.scrim.copy(alpha = 0.25f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { PerformanceTelemetryHub.setExpanded(false) }
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = topSafeDp + 4.dp,
                            start = startSafeDp,
                            end = endSafeDp,
                            bottom = maxOf(navPadding.calculateBottomPadding(), imeBottom) + 12.dp
                        )
                        .animateEnterExit(
                            enter = scaleIn(initialScale = 0.94f, animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMedium)),
                            exit = scaleOut(targetScale = 0.96f, animationSpec = tween(120))
                        )
                ) {
                    ExpandedTelemetryPanel(
                        hazeState = hazeState,
                        state = state,
                        nowMs = nowMs,
                        modifier = Modifier
                            .widthIn(max = panelWidth)
                            .heightIn(max = panelMaxHeight)
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { /* consume taps inside card */ },
                        onCollapse = { PerformanceTelemetryHub.setExpanded(false) },
                        onHide = {
                            PerformanceTelemetryHub.setEnabled(context, false)
                            Toast.makeText(context, hiddenHint, Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }

        // Collapsed draggable pill dock
        AnimatedVisibility(
            visible = !state.expanded && selection.visible.isNotEmpty(),
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(100))
        ) {
            val highestSeverity = remember(selection.visible) {
                when {
                    selection.visible.any { it.severity == MetricSeverity.Danger } -> MetricSeverity.Danger
                    selection.visible.any { it.severity == MetricSeverity.Warning } -> MetricSeverity.Warning
                    selection.visible.any { it.severity == MetricSeverity.Accent } -> MetricSeverity.Accent
                    else -> MetricSeverity.Normal
                }
            }
            val alertRim = when (highestSeverity) {
                MetricSeverity.Danger -> OmniColors.Danger.copy(alpha = 0.65f)
                MetricSeverity.Warning -> OmniColors.Warning.copy(alpha = 0.58f)
                else -> Color.Unspecified
            }
            val dotColor = when (highestSeverity) {
                MetricSeverity.Danger -> OmniColors.Danger
                MetricSeverity.Warning -> OmniColors.Warning
                MetricSeverity.Accent -> OmniColors.Accent
                MetricSeverity.Normal -> OmniColors.Dim
            }

            val pulseTransition = if (state.workload.isActive) rememberInfiniteTransition(label = "perf-dot") else null
            val pulseAlphaState = pulseTransition?.animateFloat(
                initialValue = 0.45f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
                label = "perf-dot-alpha"
            )
            val summaryCd = remember(dockTitle, selection.visible) {
                buildString {
                    append(dockTitle)
                    selection.visible.forEach { pill ->
                        append(' ')
                        if (pill.shortLabel.isNotEmpty()) append(pill.shortLabel).append(' ')
                        append(pill.valueText)
                    }
                }
            }

            Box(
                modifier = Modifier
                    .offset {
                        val ox = if (dragging) dragX else xAnim.value
                        val oy = if (dragging) dragY else yAnim.value
                        IntOffset(
                            x = (startPadPx + ox.coerceIn(0f, maxX)).roundToInt(),
                            y = (topPadPx + oy.coerceIn(0f, maxY)).roundToInt()
                        )
                    }
                    .graphicsLayer { alpha = if (pillSize.width > 0) 1f else 0f }
                    .onSizeChanged { pillSize = it }
                    .semantics { contentDescription = summaryCd }
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = {
                                dragX = xAnim.value
                                dragY = yAnim.value
                                dragging = true
                                snapping = false
                            },
                            onDragEnd = {
                                val curMaxX = latestMaxX
                                val curMaxY = latestMaxY
                                val clampedX = dragX.coerceIn(0f, curMaxX)
                                val clampedY = dragY.coerceIn(0f, curMaxY)
                                val curFracX = if (curMaxX > 0f) (clampedX / curMaxX).coerceIn(0f, 1f) else 0.5f
                                val snappedFracX = when {
                                    curFracX < 0.33f -> 0f
                                    curFracX > 0.67f -> 1f
                                    else -> 0.5f
                                }
                                val finalFracY = if (curMaxY > 0f) (clampedY / curMaxY).coerceIn(0f, 1f) else 0f
                                dragging = false
                                snapping = true
                                scope.launch {
                                    xAnim.snapTo(clampedX)
                                    yAnim.snapTo(clampedY)
                                    xAnim.animateTo(
                                        snappedFracX * curMaxX,
                                        spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)
                                    )
                                    PerformanceTelemetryHub.setPosition(snappedFracX, finalFracY)
                                    snapping = false
                                }
                            },
                            onDragCancel = {
                                val curMaxX = latestMaxX
                                val curMaxY = latestMaxY
                                val clampedX = dragX.coerceIn(0f, curMaxX)
                                val clampedY = dragY.coerceIn(0f, curMaxY)
                                dragging = false
                                scope.launch {
                                    xAnim.snapTo(clampedX)
                                    yAnim.snapTo(clampedY)
                                }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragX = (dragX + dragAmount.x).coerceIn(0f, latestMaxX)
                                dragY = (dragY + dragAmount.y).coerceIn(0f, latestMaxY)
                            }
                        )
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { PerformanceTelemetryHub.setExpanded(true) }
                    .padding(vertical = 6.dp)
            ) {
                LiquidGlassSurface(
                    hazeState = hazeState,
                    shape = RoundedCornerShape(999.dp),
                    blurRadius = 24.dp,
                    alertRimColor = alertRim,
                    shadowElevation = if (LocalOmniPalette.current.dark) 6.dp else 10.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .graphicsLayer { alpha = pulseAlphaState?.value ?: 1f }
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        selection.visible.forEach { pill ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (pill.shortLabel.isNotEmpty()) {
                                    Text(
                                        text = pill.shortLabel,
                                        color = OmniColors.Muted,
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    text = pill.valueText,
                                    color = when (pill.severity) {
                                        MetricSeverity.Danger -> OmniColors.Danger
                                        MetricSeverity.Warning -> OmniColors.Warning
                                        MetricSeverity.Accent -> OmniColors.Accent
                                        MetricSeverity.Normal -> OmniColors.Ink
                                    },
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 1
                                )
                            }
                        }
                        if (selection.hiddenActiveCount > 0) {
                            Text(
                                text = "+${selection.hiddenActiveCount}",
                                color = OmniColors.Muted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandedTelemetryPanel(
    hazeState: HazeState?,
    state: PerformanceDockState,
    nowMs: Long,
    modifier: Modifier = Modifier,
    onCollapse: () -> Unit,
    onHide: () -> Unit
) {
    val w = state.workload
    val s = state.system
    val isRecent = !w.isActive && w.lastCompletedAtMs > 0L &&
        (nowMs - w.lastCompletedAtMs) in 0L..PerformanceMetricSelector.RECENT_THROUGHPUT_HOLD_MS
    val showWorkloadSection = w.isActive || (isRecent && (w.prefillTokPerSec != null || w.decodeTokPerSec != null))

    val headerSubtitle = when {
        w.isActive && w.backendLabel.isNotBlank() -> "${modalityLabel(w.modality)} · ${w.backendLabel}"
        w.isActive -> modalityLabel(w.modality)
        isRecent && w.backendLabel.isNotBlank() -> "${modalityLabel(w.modality)} · ${w.backendLabel}"
        else -> tr(R.string.perf_dock_idle)
    }

    LiquidGlassSurface(
        hazeState = hazeState,
        shape = RoundedCornerShape(20.dp),
        blurRadius = 28.dp,
        shadowElevation = if (LocalOmniPalette.current.dark) 12.dp else 18.dp,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (w.isActive) OmniColors.Accent else OmniColors.Dim)
                )
                Spacer(Modifier.size(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = tr(R.string.perf_dock_title),
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    Text(
                        text = headerSubtitle,
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onHide, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.VisibilityOff,
                        contentDescription = tr(R.string.perf_dock_hide),
                        tint = OmniColors.Dim,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onCollapse, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = tr(R.string.perf_dock_collapse),
                        tint = OmniColors.Muted,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }

            if (showWorkloadSection) {
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                ThroughputSection(w)
            }

            // Compute units row (CPU / GPU / NPU)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val cpuActive = w.isActive && ComputeUnit.CPU in w.activeUnits
                ComputeUnitTile(
                    title = "CPU",
                    value = s.cpuPercent?.let { "${it.roundToInt()}%" }
                        ?: if (cpuActive) tr(R.string.perf_dock_active) else "—",
                    subtext = if (s.cpuCores > 0) "${s.cpuCores}C" else "",
                    active = cpuActive,
                    modifier = Modifier.weight(1f)
                )

                val gpuActive = w.isActive && ComputeUnit.GPU in w.activeUnits
                val gpuValue = when {
                    s.gpuBusyPercent != null -> "${s.gpuBusyPercent.roundToInt()}%"
                    gpuActive -> PerformanceMetricSelector.formatCompactGpuLabel(w.backendLabel)
                    else -> "—"
                }
                val gpuSub = when {
                    s.gpuFreqMhz != null -> "${s.gpuFreqMhz}MHz"
                    gpuActive -> tr(R.string.perf_dock_active)
                    else -> tr(R.string.perf_dock_idle)
                }
                ComputeUnitTile(
                    title = "GPU",
                    value = gpuValue,
                    subtext = gpuSub,
                    active = gpuActive,
                    modifier = Modifier.weight(1f)
                )

                val npuActive = w.isActive && ComputeUnit.NPU in w.activeUnits
                val npuValue = when {
                    npuActive -> PerformanceMetricSelector.formatCompactNpuLabel(w.backendLabel)
                    s.hasHexagonNpu -> tr(R.string.perf_dock_ready)
                    else -> "—"
                }
                val npuSub = when {
                    npuActive -> tr(R.string.perf_dock_active)
                    s.hasHexagonNpu -> "Hexagon"
                    else -> tr(R.string.perf_dock_unavailable)
                }
                ComputeUnitTile(
                    title = "NPU",
                    value = npuValue,
                    subtext = npuSub,
                    active = npuActive,
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

            // Memory + Thermal section
            MemoryAndThermalSection(s)
        }
    }
}

@Composable
private fun ThroughputSection(w: ActiveWorkloadTelemetry) {
    val isStageBased = w.phase == InferencePhase.Diffusion ||
        w.phase == InferencePhase.Audio ||
        w.phase == InferencePhase.Vision ||
        w.phase == InferencePhase.Decision

    if (isStageBased) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricReadout(
                label = localizedStageLabel(w.stageLabel).ifBlank { modalityLabel(w.modality) },
                value = if (w.stepTotal > 0) "${w.stepCurrent}/${w.stepTotal}" else tr(R.string.perf_dock_active),
                subtext = w.stepSecondsPerIt?.takeIf { it > 0f }?.let { String.format(Locale.US, "%.2fs/it", it) }.orEmpty(),
                highlight = w.isActive,
                modifier = Modifier.weight(1f)
            )
            if (w.backendLabel.isNotBlank()) {
                MetricReadout(
                    label = tr(R.string.perf_dock_backend),
                    value = w.backendLabel,
                    subtext = "",
                    highlight = false,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val pfValue = when {
                w.prefillTokPerSec != null && w.prefillTokPerSec > 0.0 ->
                    PerformanceMetricSelector.formatTokPerSec(w.prefillTokPerSec, w.isEstimate)
                w.prefillElapsedSec != null && w.prefillElapsedSec >= 0.0 ->
                    String.format(Locale.US, "%.2fs", w.prefillElapsedSec)
                else -> "—"
            }
            val approxPrefix = if (w.isEstimate) "~" else ""
            val pfSub = buildList {
                w.ttftMs?.takeIf { it > 0L }?.let { add("TTFT ${it}ms") }
                if (w.promptTokens > 0) add("$approxPrefix${w.promptTokens}t")
            }.joinToString(" · ")
            MetricReadout(
                label = "Prefill",
                value = pfValue,
                subtext = pfSub,
                highlight = w.phase == InferencePhase.Prefill,
                modifier = Modifier.weight(1f)
            )

            val decValue = when {
                w.decodeTokPerSec != null && w.decodeTokPerSec > 0.0 ->
                    PerformanceMetricSelector.formatTokPerSec(w.decodeTokPerSec, w.isEstimate)
                w.generatedTokens > 0 -> "$approxPrefix${w.generatedTokens}t"
                else -> "—"
            }
            val decSub = if (w.generatedTokens > 0) "$approxPrefix${w.generatedTokens} tok" else ""
            MetricReadout(
                label = "Decode",
                value = decValue,
                subtext = decSub,
                highlight = w.phase == InferencePhase.Decode,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun MetricReadout(
    label: String,
    value: String,
    subtext: String,
    highlight: Boolean,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            color = OmniColors.Dim,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            color = if (highlight) OmniColors.Accent else OmniColors.Ink,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (subtext.isNotEmpty()) {
            Text(
                text = subtext,
                color = OmniColors.Muted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ComputeUnitTile(
    title: String,
    value: String,
    subtext: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val tileBg = when {
        active -> OmniColors.AccentSoft.copy(alpha = if (LocalOmniPalette.current.dark) 0.72f else 0.78f)
        LocalOmniPalette.current.dark -> Color.White.copy(alpha = 0.06f)
        else -> Color.White.copy(alpha = 0.48f)
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = tileBg,
        border = BorderStroke(0.5.dp, if (active) OmniColors.Accent.copy(alpha = 0.5f) else LocalOmniPalette.current.glassEdge),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                color = if (active) OmniColors.Accent else OmniColors.Dim,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
            Text(
                text = value,
                color = if (active) OmniColors.Ink else OmniColors.Muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtext.isNotEmpty()) {
                Text(
                    text = subtext,
                    color = OmniColors.Dim,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun MemoryAndThermalSection(s: SystemTelemetrySnapshot) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (s.totalRamBytes > 0L) {
            val usedFraction = (s.usedRamBytes.toFloat() / s.totalRamBytes.toFloat()).coerceIn(0f, 1f)
            val availGb = s.availRamBytes / 1_000_000_000.0
            val ramBarColor = when {
                s.lowMemory || availGb < 1.2 -> OmniColors.Danger
                availGb < 2.0 -> OmniColors.Warning
                else -> OmniColors.Accent
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "RAM",
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "${PerformanceMetricSelector.formatGb(s.usedRamBytes)} / ${PerformanceMetricSelector.formatGb(s.totalRamBytes)} GB",
                        color = OmniColors.Ink,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                    )
                }
                LinearProgressIndicator(
                    progress = { usedFraction },
                    color = ramBarColor,
                    trackColor = OmniColors.Field,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
                if (s.appPssBytes > 0L) {
                    Text(
                        text = tr(R.string.perf_dock_ram_app_fmt, "${PerformanceMetricSelector.formatGb(s.appPssBytes)} GB"),
                        color = OmniColors.Muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                    )
                }
            }
        }

        // Thermal row
        val thermalText = when (s.thermalLevel) {
            ThermalLevel.Nominal -> tr(R.string.perf_dock_thermal_nominal)
            ThermalLevel.Light -> tr(R.string.perf_dock_thermal_light)
            ThermalLevel.Moderate -> tr(R.string.perf_dock_thermal_moderate)
            ThermalLevel.Severe -> tr(R.string.perf_dock_thermal_severe)
            ThermalLevel.Critical -> tr(R.string.perf_dock_thermal_critical)
        }
        val thermalColor = when (s.thermalLevel) {
            ThermalLevel.Severe, ThermalLevel.Critical -> OmniColors.Danger
            ThermalLevel.Moderate -> OmniColors.Warning
            else -> OmniColors.Muted
        }
        val tempParts = buildList {
            s.socTempC?.let { add(String.format(Locale.US, "%s %.1f°C", s.socTempLabel.ifBlank { "SoC" }, it)) }
            s.batteryTempC?.let { add(String.format(Locale.US, "BAT %.1f°C", it)) }
            s.thermalHeadroom?.let { add(String.format(Locale.US, "HR %.2f", it)) }
        }.joinToString(" · ")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = tempParts.ifEmpty { "—" },
                color = OmniColors.Ink,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = thermalText,
                color = thermalColor,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun localizedStageLabel(raw: String): String = when (raw) {
    "启动", "加载", "准备", "热命中" -> tr(R.string.perf_dock_stage_loading)
    "编码", "规划", "语义" -> tr(R.string.perf_dock_stage_encoding)
    "去噪", "合成", "声学", "转写", "通话", "超分", "抠图", "识别", "决策", "播报" -> tr(R.string.perf_dock_active)
    "解码", "保存", "完成" -> tr(R.string.perf_dock_stage_finishing)
    "回退 CPU" -> tr(R.string.perf_dock_stage_cpu_fallback)
    else -> raw
}

@Composable
private fun modalityLabel(modality: String): String = when (modality) {
    "chat", "agent", "doc" -> tr(R.string.nav_chat)
    "image", "enhance" -> tr(R.string.nav_image)
    "video" -> tr(R.string.nav_video)
    "music" -> tr(R.string.nav_music)
    "tts" -> tr(R.string.nav_voice)
    "asr", "s2s" -> tr(R.string.nav_transcribe)
    "ocr" -> tr(R.string.nav_ocr)
    "decision" -> tr(R.string.nav_decision)
    else -> modality.ifBlank { tr(R.string.perf_dock_title) }
}
