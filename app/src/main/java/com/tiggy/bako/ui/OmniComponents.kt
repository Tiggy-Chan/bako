package com.tiggy.bako.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.R
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.data.TaskUiState
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Maximum width of reading content (transcripts, forms) on wide screens. */
val ContentMaxWidth: Dp = 760.dp

/**
 * Standard workspace layout: a floating top bar, scrolling content and an optional floating composer.
 * [content] receives padding that clears both bars; the composer floats over content with glass.
 */
@Composable fun WorkspaceScaffold(title: String, subtitle: String? = null, onMenu: (() -> Unit)? = null, onTitleClick: (() -> Unit)? = null, titleDropdownCue: Boolean = false, onSubtitleClick: (() -> Unit)? = null,
    subtitleDropdownCue: Boolean = false, titleFontSize: TextUnit? = null, menuAnchor: SpotlightAnchor? = null, headerAnchor: SpotlightAnchor? = null, actionsAnchor: SpotlightAnchor? = null, actions: @Composable RowScope.() -> Unit = {},
    composer: (@Composable (HazeState) -> Unit)? = null, blurContent: Boolean = true, content: @Composable (PaddingValues) -> Unit) {
    val haze = remember { HazeState() }
    // A solid, empty chat has no scrolling pixels behind either bar. Keep the animated vector
    // off the full-screen capture layer and use the lightweight material in that case.
    val source = haze.takeIf { blurContent && android.os.Build.VERSION.SDK_INT >= 31 }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    CompositionLocalProvider(LocalWorkspaceHazeState provides source) {
        SubcomposeLayout(Modifier.fillMaxSize().background(OmniColors.Background)) { constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val topPlaceables = subcompose("topBar") {
                Box(Modifier.fillMaxWidth()) {
                    WorkspaceTopBar(
                        title = title,
                        subtitle = subtitle,
                        onMenu = onMenu,
                        onTitleClick = onTitleClick,
                        titleDropdownCue = titleDropdownCue,
                        onSubtitleClick = onSubtitleClick,
                        subtitleDropdownCue = subtitleDropdownCue,
                        titleFontSize = titleFontSize,
                        menuAnchor = menuAnchor,
                        headerAnchor = headerAnchor,
                        actionsAnchor = actionsAnchor,
                        actions = actions,
                        hazeState = source
                    )
                }
            }.map { it.measure(loose) }
            val topHeight = topPlaceables.maxOfOrNull { it.height } ?: 0

            val bottomPlaceables = subcompose("bottomBar") {
                Box(Modifier.fillMaxWidth().imePadding().navigationBarsPadding(), contentAlignment = Alignment.BottomCenter) {
                    if (composer != null) {
                        Box(Modifier.widthIn(max = ContentMaxWidth + 32.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                            composer(haze)
                        }
                    }
                }
            }.map { it.measure(loose) }
            val bottomHeight = bottomPlaceables.maxOfOrNull { it.height } ?: 0

            val safeTop = topHeight.coerceIn(0, constraints.maxHeight)
            val safeBottom = bottomHeight.coerceIn(0, (constraints.maxHeight - safeTop).coerceAtLeast(0))
            val innerPadding = PaddingValues(
                top = safeTop.toDp(),
                bottom = safeBottom.toDp() + if (composer == null) 24.dp else 8.dp
            )
            val contentPlaceables = subcompose("content") {
                Box(Modifier.fillMaxSize().then(if (source != null) Modifier.haze(source) else Modifier).background(OmniColors.Background)) {
                    content(innerPadding)
                }
            }.map { it.measure(constraints) }

            val mistPlaceables = if (blurContent) {
                subcompose("mist") {
                    val mist = OmniColors.Background
                    Spacer(
                        Modifier.fillMaxWidth().height(statusBarTop + 26.dp).background(
                            Brush.verticalGradient(0f to mist, 0.54f to mist.copy(alpha = 0.80f), 1f to mist.copy(alpha = 0f))
                        )
                    )
                }.map { it.measure(loose) }
            } else emptyList()

            layout(constraints.maxWidth, constraints.maxHeight) {
                contentPlaceables.forEach { it.placeRelative(0, 0) }
                mistPlaceables.forEach { it.placeRelative(0, 0) }
                topPlaceables.forEach { it.placeRelative(0, 0) }
                bottomPlaceables.forEach { it.placeRelative(0, constraints.maxHeight - bottomHeight) }
            }
        }
    }
}

@Composable fun WorkspaceTopBar(title: String, subtitle: String? = null, onMenu: (() -> Unit)? = null, onTitleClick: (() -> Unit)? = null, titleDropdownCue: Boolean = false, onSubtitleClick: (() -> Unit)? = null,
    subtitleDropdownCue: Boolean = false, titleFontSize: TextUnit? = null, menuAnchor: SpotlightAnchor? = null, headerAnchor: SpotlightAnchor? = null, actionsAnchor: SpotlightAnchor? = null, hazeState: HazeState? = LocalWorkspaceHazeState.current,
    showStatusCapsule: Boolean = true, actions: @Composable RowScope.() -> Unit = {}) {
    val palette = LocalOmniPalette.current
    val pillTint = if (palette.dark) palette.raised.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.63f)
    val computeState by ComputeTargetManager.state.collectAsStateWithLifecycle()
    val openComputeSheet = LocalOpenComputeTargetSheet.current
    val activePeer = computeState.activeRemotePeer
    val dynamicIslandPill = if (showStatusCapsule) LocalDynamicIslandPill.current else null
    Row(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left independent glass pill: hug content width while capping at remaining space before the right capsule.
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            LiquidGlassSurface(
                hazeState = hazeState,
                kind = GlassSurfaceKind.Hybrid,
                shape = CircleShape,
                radiusDp = 28.dp,
                blurRadius = 16.dp,
                tintColor = pillTint,
                shadowElevation = 8.dp
            ) {
                val hasHeaderText = title.isNotBlank() || !subtitle.isNullOrBlank() || titleDropdownCue
                Row(
                    Modifier.heightIn(min = 52.dp).padding(start = if (onMenu != null) 4.dp else 14.dp, end = if (hasHeaderText) 8.dp else if (onMenu != null) 4.dp else 14.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onMenu != null) {
                        IconButton(
                            onClick = onMenu,
                            modifier = Modifier.size(48.dp)
                                .then(if (menuAnchor != null) Modifier.spotlightAnchor(menuAnchor) else Modifier)
                                .liquidGlassInteractive(swellAmount = 0.08f)
                        ) {
                            Icon(Icons.Outlined.Menu, tr(R.string.cd_open_sidebar), tint = OmniColors.Ink, modifier = Modifier.size(22.dp))
                        }
                    }
                    if (hasHeaderText) {
                        val wholeHeaderClickable = onTitleClick != null && onSubtitleClick == null
                        val headerMod = Modifier.weight(1f, fill = false).heightIn(min = 44.dp).clip(CircleShape)
                            .then(if (wholeHeaderClickable) Modifier.clickable(onClick = onTitleClick!!) else Modifier)
                            .then(if (headerAnchor != null) Modifier.spotlightAnchor(headerAnchor) else Modifier)
                            .padding(start = if (onMenu != null) 4.dp else 0.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
                        Column(headerMod, verticalArrangement = Arrangement.Center) {
                            Row(
                                modifier = if (!wholeHeaderClickable && onTitleClick != null) {
                                    Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onTitleClick)
                                } else Modifier,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    title,
                                    color = OmniColors.Ink,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontSize = titleFontSize ?: if (subtitle.isNullOrBlank()) 15.5.sp else 16.5.sp,
                                    letterSpacing = (-0.2).sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (titleDropdownCue) {
                                    Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = OmniColors.Dim,
                                        modifier = Modifier.size(if (titleFontSize != null && titleFontSize.isSp && titleFontSize <= 14.sp) 14.dp else 16.dp))
                                }
                            }
                            if (!subtitle.isNullOrBlank()) {
                                Row(
                                    modifier = if (onSubtitleClick != null) {
                                        Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onSubtitleClick)
                                    } else Modifier,
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        subtitle,
                                        color = OmniColors.Muted,
                                        style = MaterialTheme.typography.labelSmall,
                                        letterSpacing = 0.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (subtitleDropdownCue) {
                                        Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = OmniColors.Dim, modifier = Modifier.size(13.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Right independent glass pill: Live status / performance capsule (or remote peer indicator).
        if (dynamicIslandPill != null) {
            Spacer(Modifier.width(8.dp))
            dynamicIslandPill()
        } else if (showStatusCapsule && activePeer != null && openComputeSheet != null) {
            Spacer(Modifier.width(8.dp))
            LiquidGlassSurface(
                hazeState = hazeState,
                kind = GlassSurfaceKind.Hybrid,
                shape = CircleShape,
                radiusDp = 28.dp,
                blurRadius = 16.dp,
                tintColor = pillTint,
                shadowElevation = 8.dp,
                onClick = openComputeSheet,
                modifier = Modifier.heightIn(min = 52.dp).liquidGlassInteractive(swellAmount = 0.04f)
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(if (computeState.activeRemoteOnline) OmniColors.Success else OmniColors.Warning))
                    Spacer(Modifier.width(6.dp))
                    Text(activePeer.deviceName.take(12), color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // Optional trailing actions glass pill: single-composed via Layout so remember/effects never run twice.
        val actionModifier = if (actionsAnchor != null) Modifier.spotlightAnchor(actionsAnchor) else Modifier
        Layout(
            content = {
                LiquidGlassSurface(
                    hazeState = hazeState,
                    kind = GlassSurfaceKind.Hybrid,
                    shape = CircleShape,
                    radiusDp = 28.dp,
                    blurRadius = 16.dp,
                    tintColor = pillTint,
                    shadowElevation = 8.dp,
                    modifier = Modifier.heightIn(min = 52.dp)
                ) {}
                Row(
                    modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = 2.dp).then(actionModifier),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions
                )
            }
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val actionsPlaceable = measurables[1].measure(loose)
            if (actionsPlaceable.width <= 4.dp.roundToPx()) {
                layout(0, 0) {}
            } else {
                val gapPx = 8.dp.roundToPx()
                val h = maxOf(actionsPlaceable.height, 52.dp.roundToPx())
                val pillPlaceable = measurables[0].measure(
                    Constraints.fixed(actionsPlaceable.width, h)
                )
                layout(gapPx + actionsPlaceable.width, h) {
                    pillPlaceable.placeRelative(gapPx, 0)
                    actionsPlaceable.placeRelative(gapPx, (h - actionsPlaceable.height) / 2)
                }
            }
        }
    }
}

/** Centers a column of reading width inside a wide pane. */
@Composable fun ReadingColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) { Column(Modifier.widthIn(max = ContentMaxWidth).fillMaxWidth(), content = content) }
}

/**
 * Glass composer: a multi-line field above a tool row. [tools] sits on the left of the tool row;
 * the round button on the right sends, or stops while [running].
 */
@Composable fun OmniComposer(hazeState: HazeState?, value: String, onValueChange: (String) -> Unit, placeholder: String, onSend: () -> Unit, modifier: Modifier = Modifier, sendEnabled: Boolean = value.isNotBlank(),
    running: Boolean = false, onStop: (() -> Unit)? = null, enabled: Boolean = true, maxLines: Int = 6, status: (@Composable () -> Unit)? = null, tools: @Composable RowScope.() -> Unit = {}) {
    var lightDir by remember { mutableStateOf(LiquidGlassPhysics.DefaultLightDir) }
    val palette = LocalOmniPalette.current
    var focused by remember { mutableStateOf(false) }
    val lift by animateDpAsState(if (focused) 16.dp else 10.dp, LiquidGlassPhysics.TabSettleDpSpec, label = "composer-lift")
    LiquidGlassSurface(
        hazeState = hazeState,
        kind = GlassSurfaceKind.Hybrid,
        shape = RoundedCornerShape(32.dp),
        radiusDp = 32.dp,
        blurRadius = 18.dp,
        tintColor = if (palette.dark) palette.raised.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.66f),
        lightDir = lightDir,
        alertRimColor = if (focused) palette.accent.copy(alpha = 0.56f) else Color.Unspecified,
        shadowElevation = lift,
        modifier = modifier.fillMaxWidth().liquidGlassInteractive(enabled = enabled, swellAmount = 0.008f) { lightDir = it }
    ) {
        Column(Modifier.padding(start = 10.dp, end = 10.dp, top = 3.dp, bottom = 9.dp)) {
            status?.let { Box(Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp)) { it() } }
            val canSubmit = !running && sendEnabled && enabled
            TextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed && canSubmit) {
                            onSend()
                            true
                        } else { false }
                    },
                placeholder = { Text(placeholder, color = OmniColors.Dim) },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = OmniColors.Ink),
                maxLines = maxLines,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSubmit) onSend() }),
                colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent, cursorColor = OmniColors.Accent)
            )
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), content = tools)
                SendButton(running = running, enabled = if (running) onStop != null else sendEnabled && enabled, onClick = { if (running) onStop?.invoke() else onSend() })
            }
        }
    }
}

@Composable fun SendButton(running: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val active = enabled || running
    val palette = LocalOmniPalette.current
    var lightDir by remember { mutableStateOf(LiquidGlassPhysics.DefaultLightDir) }
    LiquidGlassControl(
        kind = if (active) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
        shape = CircleShape,
        radiusDp = 999.dp,
        tintColor = if (active) palette.accent else palette.selected.copy(alpha = if (palette.dark) 0.55f else 0.72f),
        lightDir = lightDir,
        shadowElevation = if (active) 5.dp else 0.dp,
        modifier = Modifier
            .padding(end = 2.dp)
            .size(40.dp)
            .liquidGlassInteractive(enabled = enabled, swellAmount = 0.06f) { lightDir = it }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AnimatedContent(running, label = "send-stop") { stop ->
                Icon(if (stop) Icons.Outlined.Stop else Icons.Outlined.ArrowUpward,
                    if (stop) tr(R.string.common_stop) else tr(R.string.common_send),
                    tint = if (active) palette.onAccent else palette.muted, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** Small liquid glass button for composer tool rows, e.g. a mode or model picker. */
@Composable fun ComposerChip(label: String, onClick: () -> Unit, icon: ImageVector? = null, enabled: Boolean = true, selected: Boolean = false, contentDescription: String? = null) {
    val palette = LocalOmniPalette.current
    val baseContentColor = if (selected) liquidGlassAccentInk(palette) else palette.muted
    val contentColor = if (enabled) baseContentColor else baseContentColor.copy(alpha = 0.38f)
    var lightDir by remember { mutableStateOf(LiquidGlassPhysics.DefaultLightDir) }
    LiquidGlassControl(
        kind = if (selected) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
        shape = CircleShape,
        radiusDp = 999.dp,
        tintColor = if (selected) palette.accentSoft.copy(alpha = if (palette.dark) 0.88f else 0.96f) else Color.Unspecified,
        lightDir = lightDir,
        shadowElevation = if (selected) 4.dp else 1.dp,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .heightIn(min = 40.dp)
            .liquidGlassInteractive(enabled = enabled, swellAmount = 0.04f) { lightDir = it }
    ) {
        Row(Modifier.padding(horizontal = 10.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription ?: label, tint = contentColor, modifier = Modifier.size(18.dp))
                if (label.isNotEmpty()) Spacer(Modifier.width(5.dp))
            }
            if (label.isNotEmpty()) { Text(label, color = contentColor, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** Bottom sheet styled as Apple Liquid Glass with rounded-28dp top corners and a glass grabber. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun OmniSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val palette = LocalOmniPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = if (android.os.Build.VERSION.SDK_INT >= 31) palette.glassFallback.copy(alpha = 0.94f) else palette.glassFallback,
        contentColor = palette.ink,
        scrimColor = palette.scrim,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 6.dp).size(width = 38.dp, height = 4.5.dp).clip(CircleShape).background(if (palette.dark) Color.White.copy(alpha = 0.24f) else Color(0x301F2328)))
        }
    ) {
        GlassWindowBlur()
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); content()
        }
    }
}

/** Uppercase-free section label for grouped settings and lists. */
@Composable fun SectionLabel(text: String, modifier: Modifier = Modifier) { Text(text, color = OmniColors.Dim, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, modifier = modifier.padding(start = 4.dp, top = 10.dp, bottom = 7.dp)) }

/** One row in a settings-style list: title, optional detail, trailing control. */
@Composable fun SettingRow(title: String, modifier: Modifier = Modifier, detail: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
            if (!detail.isNullOrBlank()) { Text(detail, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/** A request the user sent, styled as a uniform-radius Apple Liquid Glass pill bubble (matches AGSL SDF). */
@Composable fun RequestBubble(text: String, modifier: Modifier = Modifier) {
    val palette = LocalOmniPalette.current
    val bubbleShape = RoundedCornerShape(20.dp)
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        LiquidGlassControl(
            kind = GlassSurfaceKind.Hybrid,
            shape = bubbleShape,
            radiusDp = 20.dp,
            tintColor = if (palette.dark) palette.selected.copy(alpha = 0.90f) else palette.accentSoft.copy(alpha = 0.78f),
            shadowElevation = if (palette.dark) 3.dp else 4.dp
        ) {
            Text(text, color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 21.sp), modifier = Modifier.widthIn(max = 560.dp).padding(horizontal = 14.dp, vertical = 9.dp))
        }
    }
}

/** Slim progress line used under a running result: dot, stage text, optional step count, stop. */
@Composable fun TaskLine(task: TaskUiState, onCancel: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
            if (task.running) { Box(Modifier.size(6.dp).clip(CircleShape).background(OmniColors.Accent)); Spacer(Modifier.width(8.dp)) }
            Text(task.status, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (task.running && task.progress != null) { Text("${task.progress}%", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall) }
            if (task.running && onCancel != null) {
                IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) { Icon(Icons.Outlined.Stop, tr(R.string.common_stop), tint = OmniColors.Muted, modifier = Modifier.size(18.dp)) }
            }
        }
        if (task.running) {
            val barMod = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape)
            if (task.progress == null) {
                LinearProgressIndicator(barMod, color = OmniColors.Accent, trackColor = OmniColors.Line.copy(alpha = 0.7f))
            } else { LinearProgressIndicator(progress = { task.progress / 100f }, modifier = barMod, color = OmniColors.Accent, trackColor = OmniColors.Line.copy(alpha = 0.7f), drawStopIndicator = {}, gapSize = 0.dp) }
        }
        task.error?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
    }
}

@Composable fun ContentCard(modifier: Modifier = Modifier, title: String? = null, trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val palette = LocalOmniPalette.current
    LiquidGlassControl(
        modifier = modifier.fillMaxWidth(),
        kind = GlassSurfaceKind.Frosted,
        shape = RoundedCornerShape(20.dp),
        radiusDp = 20.dp,
        shadowElevation = if (palette.dark) 4.dp else 6.dp
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null || trailing != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (title != null) Text(title, color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    trailing?.invoke()
                }
            }
            content()
        }
    }
}

@Composable fun OmniTextField(value: String, onValueChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, placeholder: String? = null, minLines: Int = 1, maxLines: Int = if (minLines == 1) 1 else 8,
    enabled: Boolean = true, keyboardOptions: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None, trailingIcon: (@Composable () -> Unit)? = null) {
    val palette = LocalOmniPalette.current
    val fieldShape = RoundedCornerShape(14.dp)
    OutlinedTextField(value = value, onValueChange = onValueChange, modifier = modifier, enabled = enabled, singleLine = minLines == 1 && maxLines == 1, minLines = minLines,
        maxLines = maxLines, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, visualTransformation = visualTransformation, label = { Text(label) },
        placeholder = placeholder?.let { { Text(it, color = OmniColors.Dim) } }, trailingIcon = trailingIcon, shape = fieldShape,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = OmniColors.Ink), colors = OutlinedTextFieldDefaults.colors(focusedTextColor = OmniColors.Ink,
        unfocusedTextColor = OmniColors.Ink, focusedContainerColor = if (palette.dark) palette.field.copy(alpha = 0.82f) else Color.White,
        unfocusedContainerColor = if (palette.dark) palette.field.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.90f),
        disabledContainerColor = palette.field.copy(alpha = 0.55f),
        focusedBorderColor = palette.accent, unfocusedBorderColor = palette.glassEdge, disabledBorderColor = Color.Transparent, focusedLabelColor = palette.accent,
        unfocusedLabelColor = palette.muted, cursorColor = palette.accent))
}

/**
 * Segmented control with a physically travelling Apple Liquid Glass lens (modeled on
 * bilalgursen/liquid-glass `GlassTabs` and `TAB_BAR` spring curves).
 */
@Composable fun <T> OmniTabs(items: List<T>, selected: T, @Suppress("UNUSED_PARAMETER") accent: Color = Color.Unspecified, label: (T) -> String, enabled: Boolean = true, onSelect: (T) -> Unit) {
    if (items.isEmpty()) return
    val palette = LocalOmniPalette.current
    val selectedIndex = items.indexOf(selected).coerceAtLeast(0)
    val trackTint = if (palette.dark) Color(0x5A0D1B30) else Color(0x8488A8D4)
    val gapDp = 3.dp
    LiquidGlassControl(
        kind = GlassSurfaceKind.Frosted,
        shape = CircleShape,
        radiusDp = 999.dp,
        tintColor = trackTint,
        modifier = Modifier.fillMaxWidth()
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().padding(3.dp).selectableGroup()
        ) {
            val count = items.size
            val totalGap = gapDp * (count - 1)
            val slotWidth = ((maxWidth - totalGap) / count).coerceAtLeast(1.dp)
            val targetOffsetX = (slotWidth + gapDp) * selectedIndex
            val lensOffsetX by animateDpAsState(
                targetValue = targetOffsetX,
                animationSpec = LiquidGlassPhysics.TabSettleDpSpec,
                label = "omni-tab-lens-x"
            )
            val lensWidth by animateDpAsState(
                targetValue = slotWidth,
                animationSpec = LiquidGlassPhysics.TabSizeDpSpec,
                label = "omni-tab-lens-w"
            )
            val distanceFrac = (kotlin.math.abs((lensOffsetX - targetOffsetX).value) / slotWidth.value.coerceAtLeast(1f)).coerceIn(0f, 1f)
            val lensStretchX by animateFloatAsState(
                targetValue = 1f + distanceFrac * 0.06f,
                animationSpec = LiquidGlassPhysics.SwellXSpec,
                label = "omni-tab-lens-sx"
            )
            val lensStretchY by animateFloatAsState(
                targetValue = 1f - distanceFrac * 0.04f,
                animationSpec = LiquidGlassPhysics.SwellYSpec,
                label = "omni-tab-lens-sy"
            )
            val density = LocalDensity.current
            var tabRowHeightPx by remember { mutableIntStateOf(0) }
            val lensHeight = if (tabRowHeightPx > 0) with(density) { tabRowHeightPx.toDp() } else 40.dp
            LiquidGlassLens(
                radiusDp = 999.dp,
                modifier = Modifier
                    .offset { IntOffset(lensOffsetX.roundToPx(), 0) }
                    .width(lensWidth)
                    .height(lensHeight)
                    .graphicsLayer {
                        scaleX = lensStretchX
                        scaleY = lensStretchY
                    }
            )
            Row(
                modifier = Modifier.fillMaxWidth().onSizeChanged { tabRowHeightPx = it.height },
                horizontalArrangement = Arrangement.spacedBy(gapDp)
            ) {
                items.forEach { item ->
                    val isSelected = item == selected
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                            .clip(CircleShape)
                            .selectable(selected = isSelected, enabled = enabled, role = Role.Tab, onClick = { onSelect(item) })
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label(item),
                            color = if (isSelected) OmniColors.Ink else OmniColors.Muted,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable fun OmniPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, @Suppress("UNUSED_PARAMETER") accent: Color = Color.Unspecified) {
    val palette = LocalOmniPalette.current
    LiquidGlassButton(
        onClick = onClick,
        enabled = enabled,
        kind = GlassSurfaceKind.Tinted,
        shape = RoundedCornerShape(16.dp),
        radiusDp = 16.dp,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) {
        if (busy) { CircularProgressIndicator(modifier = Modifier.size(16.dp), color = if (enabled) palette.onAccent else palette.dim, strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
        Text(text, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable fun OmniLogDisclosure(logs: List<String>) {
    if (logs.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) tr(R.string.common_hide_logs) else tr(R.string.common_show_logs), color = OmniColors.Dim, style = MaterialTheme.typography.labelMedium)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = OmniColors.Dim, modifier = Modifier.size(16.dp))
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(OmniColors.Field).padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                logs.takeLast(30).forEach { line -> Text(line, color = OmniColors.Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp) }
            }
        }
    }
}

@Composable fun OmniAsyncImage(path: String, contentDescription: String?, modifier: Modifier = Modifier, maxDimension: Int = 1024, contentScale: ContentScale = ContentScale.Fit) {
    val bitmap = rememberImageBitmap(path, maxDimension)
    if (bitmap == null) {
        Box(modifier.background(OmniColors.Field), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Image, contentDescription, tint = OmniColors.Dim, modifier = Modifier.size(28.dp)) }
    } else { Image(bitmap.asImageBitmap(), contentDescription, modifier = modifier, contentScale = contentScale) }
}

@Composable fun rememberImageBitmap(path: String?, maxDimension: Int = 1024): Bitmap? {
    val result = produceState<Bitmap?>(initialValue = null, path, maxDimension) { value = path?.let { withContext(Dispatchers.IO) { decodeSampledBitmap(it, maxDimension) } } }; return result.value
}

@Composable fun rememberUriBitmap(uri: Uri?, maxDimension: Int = 1024): Bitmap? {
    val context = androidx.compose.ui.platform.LocalContext.current
    val result = produceState<Bitmap?>(initialValue = null, uri, maxDimension) { value = uri?.let { withContext(Dispatchers.IO) { decodeSampledBitmap(context, it, maxDimension) } } }; return result.value
}

/** Keep missing filenames available for troubleshooting, out of the default reading path. */
@Composable
internal fun ModelReadiness(modelLabel: String, details: String) {
    var expanded by remember(modelLabel, details) { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.clip(CircleShape).clickable(role = Role.Button) { expanded = !expanded }
                .heightIn(min = 44.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(tr(R.string.common_model_not_ready_tag, modelLabel), color = OmniColors.Muted,
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(4.dp))
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                null, modifier = Modifier.size(17.dp), tint = OmniColors.Muted)
        }
        AnimatedVisibility(visible = expanded) {
            Text(details, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(bottom = 12.dp))
        }
    }
}

@Composable
internal fun StudioModelNote(modelLabel: String, details: String, onModels: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ModelReadiness(modelLabel, details)
        LiquidGlassPill(onClick = onModels, minHeight = 48.dp) {
            Text(tr(R.string.common_go_download), color = liquidGlassAccentInk(LocalOmniPalette.current),
                style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Studio instructions stay accessible in landscape and with the keyboard open. */
@Composable
internal fun StudioWelcome(
    padding: PaddingValues,
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    actions: @Composable ColumnScope.() -> Unit
) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            OmniEmptyState(icon, title, subtitle)
            actions()
        }
    }
}

@Composable fun OmniEmptyState(icon: ImageVector, title: String, subtitle: String = "") {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LiquidGlassControl(kind = GlassSurfaceKind.Clear, shape = CircleShape, radiusDp = 999.dp, shadowElevation = 6.dp) {
            Icon(icon, null, tint = liquidGlassAccentInk(LocalOmniPalette.current), modifier = Modifier.padding(18.dp).size(30.dp))
        }
        Text(title, color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
        if (subtitle.isNotEmpty()) Text(subtitle, color = OmniColors.Muted, style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

fun shareMediaFile(context: Context, file: File, mimeType: String, title: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply { type = mimeType; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }; context.startActivity(Intent.createChooser(intent, title))
}

fun formatMediaDuration(seconds: Float): String {
    if (!seconds.isFinite() || seconds <= 0f) return "--:--"
    val total = kotlin.math.round(seconds).toInt().coerceAtLeast(1); return String.format(Locale.getDefault(), "%02d:%02d", total / 60, total % 60)
}

private fun decodeSampledBitmap(path: String, maxDimension: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, bounds)
    val request = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxDimension) }; return BitmapFactory.decodeFile(path, request)
}

private fun decodeSampledBitmap(context: Context, uri: Uri, maxDimension: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val request = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxDimension) }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, request) }
}.getOrNull()

private fun sampleSize(width: Int, height: Int, maxDimension: Int): Int {
    if (width <= 0 || height <= 0) return 1
    var size = 1
    while (width / (size * 2) >= maxDimension && height / (size * 2) >= maxDimension) size *= 2
    return size
}
