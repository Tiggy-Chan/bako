package com.tiggy.bako.ui

import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.core.view.ViewCompat
import kotlin.math.abs
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.R
import com.tiggy.bako.telemetry.ActiveWorkloadTelemetry
import com.tiggy.bako.telemetry.ComputeUnit
import com.tiggy.bako.telemetry.DynamicIslandActivityKind
import com.tiggy.bako.telemetry.DynamicIslandCompactState
import com.tiggy.bako.telemetry.DynamicIslandCutoutSpec
import com.tiggy.bako.telemetry.DynamicIslandInput
import com.tiggy.bako.telemetry.DynamicIslandSelector
import com.tiggy.bako.telemetry.InferencePhase
import com.tiggy.bako.telemetry.MetricSeverity
import com.tiggy.bako.telemetry.PerformanceDockState
import com.tiggy.bako.telemetry.PerformanceMetricSelector
import com.tiggy.bako.telemetry.PerformanceTelemetryHub
import com.tiggy.bako.telemetry.SystemTelemetrySnapshot
import com.tiggy.bako.telemetry.ThermalLevel
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Provides the compact Apple Liquid Glass Dynamic Island capsule inside [WorkspaceTopBar],
 * keeping the Android status bar 100% unobstructed and the workspace canvas free of floating widgets.
 */
val LocalDynamicIslandPill = compositionLocalOf<(@Composable () -> Unit)?> { null }

/**
 * Compact theme-matching Apple Liquid Glass Dynamic Island capsule embedded inside [WorkspaceTopBar].
 * Zero collision with SystemUI status-bar icons, 100% tappable 48dp hit height.
 */
@Composable
fun DynamicIslandTopBarPill(
    input: DynamicIslandInput,
    modifier: Modifier = Modifier,
    hazeState: HazeState? = LocalWorkspaceHazeState.current
) {
    val palette = LocalOmniPalette.current
    val density = LocalDensity.current
    val islandTitle = tr(R.string.perf_dock_title)
    val approvalCompactLabel = tr(R.string.island_approval_needed).take(4)
    val pairingCompactLabel = tr(R.string.island_remote_peer).take(4)
    val nowMs = remember(input.telemetry.system.sampledAtMs, input.telemetry.workload.updatedAtMs) {
        SystemClock.elapsedRealtime()
    }
    val compact = remember(input, nowMs, approvalCompactLabel, pairingCompactLabel) {
        DynamicIslandSelector.select(
            input = input,
            nowMs = nowMs,
            approvalLabel = approvalCompactLabel,
            pairingLabel = pairingCompactLabel
        )
    }
    val dotColor = when (compact.severity) {
        MetricSeverity.Danger -> if (palette.dark) Color(0xFFFF6B7A) else Color(0xFFC4384C)
        MetricSeverity.Warning -> if (palette.dark) Color(0xFFF5BC52) else Color(0xFFB36B00)
        MetricSeverity.Accent -> palette.accent
        MetricSeverity.Normal -> when (compact.primaryKind) {
            DynamicIslandActivityKind.Connectivity -> palette.success
            else -> if (palette.dark) Color(0xFF9EA6B2) else Color(0xFF6B7380)
        }
    }
    val pulseTransition = if (compact.isPulsing) rememberInfiniteTransition(label = "island-dot") else null
    val pulseAlpha = pulseTransition?.animateFloat(
        initialValue = 0.42f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing), RepeatMode.Reverse),
        label = "island-dot-alpha"
    )

    val pillTint = when (compact.severity) {
        MetricSeverity.Danger -> palette.danger.copy(alpha = if (palette.dark) 0.28f else 0.16f)
        MetricSeverity.Warning -> palette.warning.copy(alpha = if (palette.dark) 0.28f else 0.16f)
        else -> if (palette.dark) palette.raised.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.63f)
    }
    val alertRim = when (compact.severity) {
        MetricSeverity.Danger -> palette.danger.copy(alpha = 0.55f)
        MetricSeverity.Warning -> palette.warning.copy(alpha = 0.50f)
        else -> Color.Unspecified
    }
    val summaryCd = remember(islandTitle, compact) {
        listOfNotNull(islandTitle, compact.leftText, compact.rightText, compact.extraText).joinToString(" ")
    }
    val screenW = LocalConfiguration.current.screenWidthDp
    val narrow = screenW < 360
    val showExtra = screenW >= 400
    val lockedFontDensity = remember(density.density) { Density(density.density, fontScale = 1.0f) }
    val rightColor = when (compact.severity) {
        MetricSeverity.Danger -> liquidGlassDangerInk(palette)
        MetricSeverity.Warning -> if (palette.dark) Color(0xFFFFCF75) else Color(0xFF8F590B)
        MetricSeverity.Accent -> liquidGlassAccentInk(palette)
        MetricSeverity.Normal -> if (palette.dark) Color.White.copy(alpha = 0.88f) else Color(0xFF3E4652)
    }

    LiquidGlassSurface(
        hazeState = hazeState,
        kind = GlassSurfaceKind.Hybrid,
        shape = CircleShape,
        radiusDp = 28.dp,
        blurRadius = 16.dp,
        tintColor = pillTint,
        alertRimColor = alertRim,
        shadowElevation = 8.dp,
        onClick = { PerformanceTelemetryHub.setExpanded(true) },
        modifier = modifier
            .widthIn(max = if (narrow) 116.dp else if (showExtra) 188.dp else 148.dp)
            .heightIn(min = 52.dp)
            .clearAndSetSemantics {
                contentDescription = summaryCd
                role = Role.Button
            }
            .liquidGlassInteractive(enabled = true, swellAmount = 0.04f)
    ) {
        CompositionLocalProvider(LocalDensity provides lockedFontDensity) {
            Row(
                modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = if (narrow) 10.dp else 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .graphicsLayer { alpha = pulseAlpha?.value ?: 1f }
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = compact.leftText,
                    color = palette.ink,
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Box(Modifier.size(width = 1.dp, height = 11.dp).background(palette.line))
                Text(
                    text = compact.rightText,
                    color = rightColor,
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                val extra = compact.extraText
                if (showExtra && !extra.isNullOrBlank()) {
                    Box(Modifier.size(width = 1.dp, height = 11.dp).background(palette.line))
                    Text(
                        text = extra,
                        color = if (palette.dark) Color.White.copy(alpha = 0.78f) else Color(0xFF525A66),
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }
        }
    }
}

/**
 * Expanded Apple Liquid Glass Dynamic Island hub overlay (only mounted when expanded; the compact
 * pill lives cleanly inside [WorkspaceTopBar] via [LocalDynamicIslandPill]).
 */
@Composable
fun BakoDynamicIslandOverlay(
    input: DynamicIslandInput,
    hazeState: HazeState? = null,
    modifier: Modifier = Modifier,
    hidden: Boolean = false,
    onStopInference: (() -> Unit)? = null,
    onStopRecording: (() -> Unit)? = null,
    onStopPlayback: (() -> Unit)? = null,
    onCancelDownload: (() -> Unit)? = null,
    onOpenModels: (() -> Unit)? = null,
    onOpenChat: (() -> Unit)? = null,
    onOpenComputeSheet: (() -> Unit)? = null
) {
    val state = input.telemetry
    if (!state.enabled || hidden) return

    BackHandler(enabled = state.expanded) {
        PerformanceTelemetryHub.setExpanded(false)
    }

    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val hiddenHint = tr(R.string.perf_dock_hidden_hint)
    var expiryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.expanded, state.workload.lastCompletedAtMs, state.workload.isActive) {
        if (state.expanded && !state.workload.isActive && state.workload.lastCompletedAtMs > 0L) {
            val remaining = PerformanceMetricSelector.RECENT_THROUGHPUT_HOLD_MS -
                (SystemClock.elapsedRealtime() - state.workload.lastCompletedAtMs)
            if (remaining > 0L) {
                delay(remaining + 150L)
                expiryTick++
            }
        }
    }

    val statusBarTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val cutoutTopDp = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
    val navBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val imeBottomDp = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    val nowMs = remember(state.system.sampledAtMs, state.workload.updatedAtMs, expiryTick) {
        SystemClock.elapsedRealtime()
    }
    val expandedTopOffset = maxOf(statusBarTopDp, cutoutTopDp) + 6.dp
    val expandedCutoutClearance = 18.dp

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val panelWidth = (maxWidth - 24.dp).coerceAtMost(368.dp)
        val panelMaxHeight = (maxHeight - expandedTopOffset - maxOf(navBottomDp, imeBottomDp) - 20.dp).coerceAtLeast(220.dp)

        // Expanded scrim + blooming frosted Liquid Glass hub
        AnimatedVisibility(
            visible = state.expanded,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(120))
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        if (LocalOmniPalette.current.dark) Color.Black.copy(alpha = 0.44f)
                        else Color(0xFF1F2328).copy(alpha = 0.28f)
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { PerformanceTelemetryHub.setExpanded(false) }
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = expandedTopOffset,
                            start = 12.dp,
                            end = 12.dp,
                            bottom = maxOf(navBottomDp, imeBottomDp) + 12.dp
                        )
                        .animateEnterExit(
                            enter = scaleIn(
                                initialScale = 0.78f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = LiquidGlassPhysics.PressSpec
                            ) + fadeIn(tween(140)),
                            exit = scaleOut(
                                targetScale = 0.86f,
                                transformOrigin = TransformOrigin(0.5f, 0f),
                                animationSpec = tween(110)
                            ) + fadeOut(tween(110))
                        )
                ) {
                    ExpandedDynamicIslandPanel(
                        hazeState = hazeState,
                        input = input,
                        nowMs = nowMs,
                        cutoutClearanceDp = expandedCutoutClearance,
                        modifier = Modifier
                            .widthIn(max = panelWidth)
                            .heightIn(max = panelMaxHeight)
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { /* consume taps inside island card */ },
                        onCollapse = { PerformanceTelemetryHub.setExpanded(false) },
                        onHide = {
                            PerformanceTelemetryHub.setEnabled(context, false)
                            Toast.makeText(context, hiddenHint, Toast.LENGTH_SHORT).show()
                        },
                        onStopInference = onStopInference,
                        onStopRecording = onStopRecording,
                        onStopPlayback = onStopPlayback,
                        onCancelDownload = onCancelDownload,
                        onOpenModels = onOpenModels,
                        onOpenChat = onOpenChat,
                        onOpenComputeSheet = onOpenComputeSheet
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactDynamicIslandPill(
    compact: DynamicIslandCompactState,
    cutoutSpec: DynamicIslandCutoutSpec,
    pillHeightDp: androidx.compose.ui.unit.Dp,
    maxTotalWidth: androidx.compose.ui.unit.Dp
) {
    val dotColor = when (compact.severity) {
        MetricSeverity.Danger -> Color(0xFFFF6B7A)
        MetricSeverity.Warning -> Color(0xFFF5BC52)
        MetricSeverity.Accent -> Color(0xFF7AA2FF)
        MetricSeverity.Normal -> when (compact.primaryKind) {
            DynamicIslandActivityKind.Connectivity -> Color(0xFF6CCB97)
            else -> Color(0xFF9EA6B2)
        }
    }
    val pulseTransition = if (compact.isPulsing) rememberInfiniteTransition(label = "island-dot") else null
    val pulseAlpha = pulseTransition?.animateFloat(
        initialValue = 0.42f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing), RepeatMode.Reverse),
        label = "island-dot-alpha"
    )

    val shape = CircleShape
    val rimColor = when (compact.severity) {
        MetricSeverity.Danger -> Color(0x99FF6B7A)
        MetricSeverity.Warning -> Color(0x88F5BC52)
        else -> Color.White.copy(alpha = 0.22f)
    }
    val islandBg = Color(0xF5090B10)

    Box(
        modifier = Modifier
            .widthIn(max = maxTotalWidth)
            .height(pillHeightDp)
            .shadow(elevation = 6.dp, shape = shape, ambientColor = Color(0x55000000), spotColor = Color(0x66000000))
            .clip(shape)
            .background(islandBg)
            .drawWithCache {
                val h = size.height.coerceAtLeast(1f)
                val outline = shape.createOutline(size, layoutDirection, this)
                val sheen = Brush.verticalGradient(
                    colors = listOf(Color.White.copy(alpha = 0.14f), Color.Transparent),
                    startY = 0f,
                    endY = h * 0.48f
                )
                val rimBrush = Brush.linearGradient(
                    colors = listOf(
                        rimColor,
                        Color.White.copy(alpha = 0.08f),
                        rimColor.copy(alpha = rimColor.alpha * 0.72f)
                    ),
                    start = Offset.Zero,
                    end = Offset(size.width, h)
                )
                val stroke = Stroke(width = 0.85.dp.toPx())
                onDrawWithContent {
                    drawContent()
                    drawRect(sheen)
                    drawOutline(outline = outline, brush = rimBrush, style = stroke)
                }
            }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            // Left wing
            Row(
                modifier = Modifier.widthIn(max = 72.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(5.5.dp)
                        .graphicsLayer { alpha = pulseAlpha?.value ?: 1f }
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = compact.leftText,
                    color = Color.White,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (cutoutSpec.hasCenterCutout) {
                Spacer(Modifier.width((cutoutSpec.cutoutWidthDp.dp + 8.dp).coerceAtLeast(24.dp)))
            } else {
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(width = 1.dp, height = 10.dp).background(Color.White.copy(alpha = 0.18f)))
                Spacer(Modifier.width(8.dp))
            }

            // Right wing
            Text(
                text = compact.rightText,
                color = when (compact.severity) {
                    MetricSeverity.Danger -> Color(0xFFFF8F9B)
                    MetricSeverity.Warning -> Color(0xFFFFCF75)
                    MetricSeverity.Accent -> Color(0xFF9CBCFF)
                    else -> Color.White.copy(alpha = 0.90f)
                },
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 58.dp)
            )
        }
    }
}

@Composable
private fun ExpandedDynamicIslandPanel(
    hazeState: HazeState?,
    input: DynamicIslandInput,
    nowMs: Long,
    cutoutClearanceDp: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    onCollapse: () -> Unit,
    onHide: () -> Unit,
    onStopInference: (() -> Unit)?,
    onStopRecording: (() -> Unit)?,
    onStopPlayback: (() -> Unit)?,
    onCancelDownload: (() -> Unit)?,
    onOpenModels: (() -> Unit)?,
    onOpenChat: (() -> Unit)?,
    onOpenComputeSheet: (() -> Unit)?
) {
    val palette = LocalOmniPalette.current
    val w = input.telemetry.workload
    val s = input.telemetry.system
    val isRecent = !w.isActive && w.lastCompletedAtMs > 0L &&
        (nowMs - w.lastCompletedAtMs) in 0L..PerformanceMetricSelector.RECENT_THROUGHPUT_HOLD_MS
    val showWorkloadSection = w.isActive || (isRecent && (w.prefillTokPerSec != null || w.decodeTokPerSec != null))
    val hasDownload = !input.activeDownloadTitle.isNullOrBlank()
    val hasPlayback = !input.playingMediaTitle.isNullOrBlank()
    val hasConnectivity = input.localApiRunning || input.pendingPairCount > 0 || !input.remotePeerName.isNullOrBlank()

    val headerSubtitle = when {
        !input.pendingApprovalTool.isNullOrBlank() -> tr(R.string.island_approval_needed)
        input.isRecordingVoice -> tr(R.string.island_recording)
        w.isActive && w.backendLabel.isNotBlank() -> "${modalityLabel(w.modality)} · ${w.backendLabel}"
        w.isActive -> modalityLabel(w.modality)
        hasDownload -> tr(R.string.island_downloading)
        hasPlayback -> tr(R.string.island_playing)
        isRecent && w.backendLabel.isNotBlank() -> "${modalityLabel(w.modality)} · ${w.backendLabel}"
        else -> tr(R.string.perf_dock_idle)
    }

    LiquidGlassSurface(
        hazeState = hazeState,
        kind = GlassSurfaceKind.Frosted,
        shape = RoundedCornerShape(34.dp),
        radiusDp = 34.dp,
        blurRadius = 30.dp,
        tintColor = if (palette.dark) palette.raised.copy(alpha = 0.80f) else Color.White.copy(alpha = 0.78f),
        shadowElevation = if (palette.dark) 18.dp else 24.dp,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = cutoutClearanceDp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (w.isActive || input.isRecordingVoice || hasDownload || hasPlayback) OmniColors.Accent else OmniColors.Dim)
                )
                Text(
                    text = headerSubtitle,
                    modifier = Modifier.weight(1f),
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Box(
                    modifier = Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onHide),
                    contentAlignment = Alignment.Center
                ) {
                    LiquidGlassControl(
                        kind = GlassSurfaceKind.Frosted,
                        shape = CircleShape,
                        radiusDp = 999.dp,
                        modifier = Modifier.size(36.dp).liquidGlassInteractive(swellAmount = 0.06f)
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.VisibilityOff, tr(R.string.perf_dock_hide), tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                Box(
                    modifier = Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onCollapse),
                    contentAlignment = Alignment.Center
                ) {
                    LiquidGlassControl(
                        kind = GlassSurfaceKind.Frosted,
                        shape = CircleShape,
                        radiusDp = 999.dp,
                        modifier = Modifier.size(36.dp).liquidGlassInteractive(swellAmount = 0.06f)
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.Close, tr(R.string.perf_dock_collapse), tint = OmniColors.Muted, modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }

            // 1. Agent Tool Approval card
            if (!input.pendingApprovalTool.isNullOrBlank()) {
                LiquidGlassControl(
                    kind = GlassSurfaceKind.Tinted,
                    shape = RoundedCornerShape(16.dp),
                    radiusDp = 16.dp,
                    tintColor = OmniColors.Warning.copy(alpha = if (palette.dark) 0.20f else 0.14f),
                    alertRimColor = OmniColors.Warning.copy(alpha = 0.45f),
                    onClick = onOpenChat,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Security, null, tint = OmniColors.Warning, modifier = Modifier.size(18.dp))
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.island_approval_needed), color = OmniColors.Ink, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(input.pendingApprovalTool, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (onOpenChat != null) {
                            Text(tr(R.string.island_open_chat), color = liquidGlassAccentInk(palette), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 2. Voice Recording card
            if (input.isRecordingVoice) {
                val secs = input.recordingSeconds.coerceAtLeast(0)
                val timer = String.format(Locale.US, "%d:%02d", secs / 60, secs % 60)
                LiquidGlassControl(
                    kind = GlassSurfaceKind.Tinted,
                    shape = RoundedCornerShape(16.dp),
                    radiusDp = 16.dp,
                    tintColor = OmniColors.Danger.copy(alpha = if (palette.dark) 0.20f else 0.12f),
                    alertRimColor = OmniColors.Danger.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Mic, null, tint = OmniColors.Danger, modifier = Modifier.size(18.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(tr(R.string.island_recording), color = OmniColors.Ink, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(timer, color = liquidGlassDangerInk(palette), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), fontFamily = FontFamily.Monospace)
                            }
                            LinearProgressIndicator(
                                progress = { input.recordingAmplitude.coerceIn(0.05f, 1f) },
                                color = OmniColors.Danger,
                                trackColor = OmniColors.Field,
                                drawStopIndicator = {},
                                gapSize = 0.dp,
                                modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
                            )
                        }
                        if (onStopRecording != null) {
                            LiquidGlassPill(
                                tintColor = OmniColors.Danger.copy(alpha = 0.20f),
                                minHeight = 48.dp,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                onClick = onStopRecording
                            ) {
                                Icon(Icons.Outlined.Stop, tr(R.string.common_stop), tint = liquidGlassDangerInk(palette), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }

            // 3. Active Inference Throughput section
            if (showWorkloadSection) {
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { ThroughputSection(w) }
                    if (w.isActive && onStopInference != null) {
                        LiquidGlassPill(
                            tintColor = OmniColors.Danger.copy(alpha = 0.16f),
                            minHeight = 48.dp,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            onClick = onStopInference
                        ) {
                            Icon(Icons.Outlined.Stop, tr(R.string.common_stop), tint = liquidGlassDangerInk(palette), modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // 4. Active Download Queue card
            if (hasDownload) {
                val pct = (input.downloadFraction.coerceIn(0f, 1f) * 100f).roundToInt()
                LiquidGlassControl(
                    kind = GlassSurfaceKind.Frosted,
                    shape = RoundedCornerShape(16.dp),
                    radiusDp = 16.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Outlined.Download, null, tint = liquidGlassAccentInk(palette), modifier = Modifier.size(16.dp))
                            Text(input.activeDownloadTitle.orEmpty(), color = OmniColors.Ink, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text("$pct%", color = liquidGlassAccentInk(palette), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.SemiBold)
                        }
                        LinearProgressIndicator(
                            progress = { input.downloadFraction.coerceIn(0f, 1f) },
                            color = OmniColors.Accent,
                            trackColor = OmniColors.Field,
                            drawStopIndicator = {},
                            gapSize = 0.dp,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
                        )
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val meta = buildList {
                                if (input.downloadBytesPerSec > 0L) add(DynamicIslandSelector.formatCompactSpeed(input.downloadBytesPerSec))
                                if (input.downloadQueueCount > 0) add("+${input.downloadQueueCount}")
                            }.joinToString(" · ")
                            Text(meta.ifEmpty { tr(R.string.island_downloading) }, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (onOpenModels != null) {
                                    LiquidGlassPill(selected = true, minHeight = 48.dp, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp), onClick = onOpenModels) {
                                        Text(tr(R.string.island_open_models), color = liquidGlassAccentInk(palette), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                if (onCancelDownload != null) {
                                    LiquidGlassPill(tintColor = OmniColors.Danger.copy(alpha = 0.14f), minHeight = 48.dp, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp), onClick = onCancelDownload) {
                                        Text(tr(R.string.common_cancel), color = liquidGlassDangerInk(palette), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Active Music / Speech Playback card
            if (hasPlayback) {
                LiquidGlassControl(
                    kind = GlassSurfaceKind.Frosted,
                    shape = RoundedCornerShape(16.dp),
                    radiusDp = 16.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (input.playingIsMusic) Icons.Outlined.MusicNote else Icons.Outlined.GraphicEq, null, tint = liquidGlassAccentInk(palette), modifier = Modifier.size(18.dp))
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.island_playing), color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall)
                            Text(input.playingMediaTitle.orEmpty(), color = OmniColors.Ink, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (onStopPlayback != null) {
                            LiquidGlassPill(
                                tintColor = OmniColors.Danger.copy(alpha = 0.16f),
                                minHeight = 48.dp,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                onClick = onStopPlayback
                            ) {
                                Icon(Icons.Outlined.Stop, tr(R.string.common_stop), tint = liquidGlassDangerInk(palette), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }

            // 6. Local API / Remote Peer bar
            if (hasConnectivity) {
                val statusText = when {
                    !input.remotePeerName.isNullOrBlank() -> "${tr(R.string.island_remote_peer)} · ${input.remotePeerName}" +
                        (input.remotePeerLatencyMs?.let { " · ${it}ms" } ?: "")
                    input.localApiRunning -> tr(R.string.island_api_running_fmt, input.localApiPort)
                    else -> "${tr(R.string.island_remote_peer)} (+${input.pendingPairCount})"
                }
                LiquidGlassControl(
                    kind = GlassSurfaceKind.Frosted,
                    shape = RoundedCornerShape(14.dp),
                    radiusDp = 14.dp,
                    onClick = onOpenComputeSheet,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Devices, null, tint = if (input.remotePeerOnline || input.localApiRunning) OmniColors.Success else OmniColors.Warning, modifier = Modifier.size(16.dp))
                        Text(statusText, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (onOpenComputeSheet != null) {
                            Text(tr(R.string.common_change), color = liquidGlassAccentInk(palette), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 7. Always-visible Hardware Telemetry section (CPU / GPU / NPU + RAM + Thermal)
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
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricReadout(
                label = localizedStageLabel(w.stageLabel).ifBlank { modalityLabel(w.modality) },
                value = if (w.stepTotal > 0) "${w.stepCurrent}/${w.stepTotal}" else tr(R.string.perf_dock_active),
                subtext = w.stepSecondsPerIt?.takeIf { it > 0f }?.let { String.format(Locale.US, "%.2fs/it", it) }.orEmpty(),
                highlight = w.isActive,
                modifier = Modifier.weight(1f)
            )
            if (w.backendLabel.isNotBlank()) {
                MetricReadout(label = tr(R.string.perf_dock_backend), value = w.backendLabel, subtext = "", highlight = false, modifier = Modifier.weight(1f))
            }
        }
    } else {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            MetricReadout(label = "Prefill", value = pfValue, subtext = pfSub, highlight = w.phase == InferencePhase.Prefill, modifier = Modifier.weight(1f))

            val decValue = when {
                w.decodeTokPerSec != null && w.decodeTokPerSec > 0.0 ->
                    PerformanceMetricSelector.formatTokPerSec(w.decodeTokPerSec, w.isEstimate || w.isActive)
                w.generatedTokens > 0 -> "$approxPrefix${w.generatedTokens}t"
                else -> "—"
            }
            val decSub = if (w.generatedTokens > 0) "$approxPrefix${w.generatedTokens} tok" else ""
            MetricReadout(label = "Decode", value = decValue, subtext = decSub, highlight = w.phase == InferencePhase.Decode, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun MetricReadout(label: String, value: String, subtext: String, highlight: Boolean, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            text = value,
            color = if (highlight) liquidGlassAccentInk(LocalOmniPalette.current) else OmniColors.Ink,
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
private fun ComputeUnitTile(title: String, value: String, subtext: String, active: Boolean, modifier: Modifier = Modifier) {
    val palette = LocalOmniPalette.current
    val tileTint = when {
        active -> palette.accentSoft.copy(alpha = if (palette.dark) 0.78f else 0.88f)
        palette.dark -> Color.White.copy(alpha = 0.06f)
        else -> Color.White.copy(alpha = 0.62f)
    }
    LiquidGlassControl(
        kind = if (active) GlassSurfaceKind.Tinted else GlassSurfaceKind.Frosted,
        shape = RoundedCornerShape(14.dp),
        radiusDp = 14.dp,
        tintColor = tileTint,
        alertRimColor = if (active) palette.accent.copy(alpha = 0.45f) else Color.Unspecified,
        shadowElevation = if (active) 3.dp else 0.dp,
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 9.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, color = if (active) liquidGlassAccentInk(palette) else OmniColors.Muted, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1)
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
                Text(text = subtext, color = OmniColors.Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(text = "RAM", color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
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
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp))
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

        val thermalText = when (s.thermalLevel) {
            ThermalLevel.Nominal -> tr(R.string.perf_dock_thermal_nominal)
            ThermalLevel.Light -> tr(R.string.perf_dock_thermal_light)
            ThermalLevel.Moderate -> tr(R.string.perf_dock_thermal_moderate)
            ThermalLevel.Severe -> tr(R.string.perf_dock_thermal_severe)
            ThermalLevel.Critical -> tr(R.string.perf_dock_thermal_critical)
        }
        val thermalColor = when (s.thermalLevel) {
            ThermalLevel.Severe, ThermalLevel.Critical -> liquidGlassDangerInk(LocalOmniPalette.current)
            ThermalLevel.Moderate -> if (LocalOmniPalette.current.dark) OmniColors.Warning else Color(0xFF8F590B)
            else -> OmniColors.Muted
        }
        val tempParts = buildList {
            s.socTempC?.let { add(String.format(Locale.US, "%s %.1f°C", s.socTempLabel.ifBlank { "SoC" }, it)) }
            s.batteryTempC?.let { add(String.format(Locale.US, "BAT %.1f°C", it)) }
        }.joinToString(" · ")
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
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
            Text(text = thermalText, color = thermalColor, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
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
