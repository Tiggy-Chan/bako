package com.tiggy.bako.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.DecisionViewModel
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.ModelHubViewModel
import com.tiggy.bako.QwenUiState
import com.tiggy.bako.QwenViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.data.*
import com.tiggy.bako.diagnostics.DiagnosticsExporter
import com.tiggy.bako.engine.*
import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.pets.PetRepository
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.roundToInt

private fun LazyListScope.settingsGroup(
    key: String,
    title: @Composable () -> String,
    content: @Composable ColumnScope.() -> Unit
) {
    item(key = key) {
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            SectionLabel(title())
            LiquidGlassControl(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                radiusDp = 24.dp,
                shadowElevation = 3.dp
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), content = content)
            }
        }
    }
}

private enum class SettingsTab { General, LocalApi, Agent, Chat, Decision, Image, Video, Music, Voice }

private val ContextWindowPresets = listOf(4096, 8192, 16384, 32768, 65536, 131072, 262144, 524288, 1048576)
private val MaxNewTokenPresets = listOf(512, 1024, 2048, 4096, 8192, 16384)
private val VideoFramePresets = listOf(9, 17, 25, 33)
private val MiniMaxH3FramePresets = listOf(5, 22, 39, 56)
private val MusicDurationPresets = listOf(15, 30, 60, 90)

private data class VideoResolutionPreset(val width: Int, val height: Int, val labelRes: Int)

private val VideoResolutionPresets = listOf(VideoResolutionPreset(480, 832, R.string.res_portrait), VideoResolutionPreset(832, 480, R.string.res_landscape),
    VideoResolutionPreset(480, 480, R.string.res_square), VideoResolutionPreset(384, 640, R.string.res_preview))

private val MiniMaxH3ResolutionPresets = listOf(VideoResolutionPreset(480, 288, R.string.res_h3_landscape), VideoResolutionPreset(288, 480, R.string.res_h3_portrait),
    VideoResolutionPreset(512, 320, R.string.res_h3_wide), VideoResolutionPreset(640, 384, R.string.res_h3_hd))

@Composable fun SettingsPage(state: QwenUiState, viewModel: QwenViewModel, llmViewModel: LlmViewModel, decisionViewModel: DecisionViewModel, hubViewModel: ModelHubViewModel, speechViewModel: SpeechViewModel,
    onMenu: (() -> Unit)?, onOpenGuide: () -> Unit = {}) {
    val context = LocalContext.current; val localized = LocalLocalizedContext.current; val focusManager = LocalFocusManager.current
    val llmState by llmViewModel.state.collectAsStateWithLifecycle(); val decisionState by decisionViewModel.state.collectAsStateWithLifecycle()
    val hubState by hubViewModel.state.collectAsStateWithLifecycle(); val speechState by speechViewModel.state.collectAsStateWithLifecycle(); val appLanguage = LocalAppLanguage.current
    var activeTab by rememberSaveable { mutableStateOf(SettingsTab.General) }; var showPetPicker by remember { mutableStateOf(false) }
    var showPetSettings by remember { mutableStateOf(false) }; val petState by PetRepository.state.collectAsStateWithLifecycle(); val settingsListState = rememberLazyListState()
    val spotlightAnchorNow = LocalSpotlightController.current?.currentStep?.anchor
    LaunchedEffect(spotlightAnchorNow) {
        when (spotlightAnchorNow) {
            SpotlightAnchor.SettingsTabs -> { activeTab = SettingsTab.General; settingsListState.scrollToItem(0) }
            SpotlightAnchor.SettingsGuideReplay -> { activeTab = SettingsTab.General; settingsListState.animateScrollToItem(5) }
            else -> Unit
        }
    }
    var showMirrorSheet by remember { mutableStateOf(false) }; var showStorageSheet by remember { mutableStateOf(false) }; var showLanguageSheet by remember { mutableStateOf(false) }; var showSpeechModelSheet by remember { mutableStateOf(false) }
    var contextInput by remember { mutableStateOf(llmState.contextTokens.toString()) }; var contextInputError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(llmState.contextTokens) { if (contextInput.toIntOrNull() != llmState.contextTokens) { contextInput = llmState.contextTokens.toString(); contextInputError = null } }
    var maxOutInput by remember { mutableStateOf(llmState.maxNewTokens.toString()) }; var maxOutInputError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(llmState.maxNewTokens) { if (maxOutInput.toIntOrNull() != llmState.maxNewTokens) { maxOutInput = llmState.maxNewTokens.toString(); maxOutInputError = null } }
    var systemPromptExpanded by remember { mutableStateOf(false) }; val ctxRangeErr = tr(R.string.settings_int_range_error, LlmViewModel.MIN_CONTEXT_TOKENS, LlmViewModel.MAX_CONTEXT_TOKENS)
    val outRangeErr = tr(R.string.settings_int_range_error, LlmViewModel.MIN_MAX_NEW_TOKENS, LlmViewModel.MAX_MAX_NEW_TOKENS)
    val applyCustomContext = {
        val parsed = contextInput.trim().toIntOrNull()
        if (parsed == null || parsed !in LlmViewModel.MIN_CONTEXT_TOKENS..LlmViewModel.MAX_CONTEXT_TOKENS) {
            contextInputError = ctxRangeErr
        } else { contextInputError = null; llmViewModel.setContextTokens(parsed); focusManager.clearFocus() }
    }
    val applyCustomMaxOut = {
        val parsed = maxOutInput.trim().toIntOrNull()
        if (parsed == null || parsed !in LlmViewModel.MIN_MAX_NEW_TOKENS..LlmViewModel.MAX_MAX_NEW_TOKENS) {
            maxOutInputError = outRangeErr
        } else { maxOutInputError = null; llmViewModel.setMaxNewTokens(parsed); focusManager.clearFocus() }
    }
    val scope = rememberCoroutineScope(); var exportingDiagnostics by remember { mutableStateOf(false) }; var showFeedbackDialog by remember { mutableStateOf(false) }; var showTrackingSheet by remember { mutableStateOf(false) }; var showOemSteps by remember { mutableStateOf(false) }
    val diagnosticsConsent by com.tiggy.bako.diagnostics.DiagnosticsConsentStore.state.collectAsStateWithLifecycle()
    val trackedSubmissions by com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.items.collectAsStateWithLifecycle()
    val unreadFeedbackUpdates = remember(trackedSubmissions) { com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.unreadCount(trackedSubmissions) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            com.tiggy.bako.diagnostics.DiagnosticsConsentStore.ensureLoaded(context)
            com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.ensureLoaded(context)
        }
    }
    var ignoringBatteryOpt by remember { mutableStateOf(OemBackgroundGuide.isIgnoringBatteryOptimizations(context)) }; val oemFamily = remember { OemBackgroundGuide.detectCurrentOem() }
    val oemGuidance = remember(oemFamily) { OemBackgroundGuide.guidanceFor(oemFamily) }
    @Composable fun tabLabel(tab: SettingsTab): String = when (tab) {
        SettingsTab.General -> tr(R.string.settings_tab_general); SettingsTab.LocalApi -> tr(R.string.settings_tab_local_api); SettingsTab.Agent -> tr(R.string.settings_tab_agent)
        SettingsTab.Chat -> tr(R.string.nav_chat); SettingsTab.Decision -> tr(R.string.nav_decision); SettingsTab.Image -> tr(R.string.nav_image)
        SettingsTab.Video -> tr(R.string.nav_video); SettingsTab.Music -> tr(R.string.nav_music); SettingsTab.Voice -> tr(R.string.nav_voice)
    }
    WorkspaceScaffold(title = tr(R.string.nav_settings), onMenu = onMenu) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            val dualPane = maxWidth >= 840.dp
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center) {
                if (dualPane) {
                    LazyColumn(modifier = Modifier.width(220.dp).fillMaxHeight().spotlightAnchor(SpotlightAnchor.SettingsTabs),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = padding.calculateBottomPadding() + 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(SettingsTab.entries) { tab ->
                            val selected = activeTab == tab
                            LiquidGlassControl(
                                kind = if (selected) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
                                shape = RoundedCornerShape(12.dp),
                                radiusDp = 12.dp,
                                tintColor = if (selected) OmniColors.AccentSoft.copy(alpha = if (LocalOmniPalette.current.dark) 0.85f else 0.92f) else androidx.compose.ui.graphics.Color.Transparent,
                                modifier = Modifier.fillMaxWidth().liquidGlassInteractive(swellAmount = 0.025f).clickable { activeTab = tab }
                            ) {
                                Text(text = tabLabel(tab), color = if (selected) liquidGlassAccentInk(LocalOmniPalette.current) else OmniColors.Ink, style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                            }
                        }
                    }
                    VerticalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    Column(modifier = Modifier.widthIn(max = ContentMaxWidth).fillMaxSize()) {
                        if (!dualPane) {
                            LazyRow(modifier = Modifier.fillMaxWidth().spotlightAnchor(SpotlightAnchor.SettingsTabs).padding(vertical = 8.dp), contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(SettingsTab.entries) { tab -> ComposerChip(label = tabLabel(tab), onClick = { activeTab = tab }, selected = activeTab == tab) }
                            }
                        }
                LazyColumn(state = settingsListState, modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = padding.calculateBottomPadding() + 28.dp)) {
                    when (activeTab) {
                        SettingsTab.General -> {
                            settingsGroup("appearance", { tr(R.string.settings_appearance) }) {
                                Text(tr(R.string.settings_theme), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 8.dp))
                                val themeLabels = mapOf(ThemeMode.System to ThemeMode.System.localizedLabel(), ThemeMode.Light to ThemeMode.Light.localizedLabel(), ThemeMode.Dark to ThemeMode.Dark.localizedLabel())
                                OmniTabs(items = ThemeMode.entries, selected = state.themeMode, label = { themeLabels[it] ?: it.name }, onSelect = viewModel::setThemeMode); Spacer(Modifier.height(10.dp))
                                SettingRow(title = tr(R.string.settings_language), detail = appLanguage.displayLabel(), onClick = { showLanguageSheet = true },
                                    trailing = { TextButton(onClick = { showLanguageSheet = true }) { Text(tr(R.string.common_change)) } })
                                val perfDockState by com.tiggy.bako.telemetry.PerformanceTelemetryHub.state.collectAsStateWithLifecycle()
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                                SettingRow(
                                    title = tr(R.string.settings_perf_dock_title),
                                    detail = tr(R.string.settings_perf_dock_detail),
                                    onClick = { com.tiggy.bako.telemetry.PerformanceTelemetryHub.setEnabled(context, !perfDockState.enabled) },
                                    trailing = {
                                        Switch(
                                            checked = perfDockState.enabled,
                                            colors = omniSwitchColors(),
                                            onCheckedChange = { com.tiggy.bako.telemetry.PerformanceTelemetryHub.setEnabled(context, it) }
                                        )
                                    }
                                )
                            }
                            settingsGroup("hardware-source", { tr(R.string.settings_device_source) }) {
                                hubState.deviceHardware?.let { rawHw ->
                                    val caps = llmState.ggufCapabilities
                                    val hw = if (caps.hasVulkan || caps.hasOpenCl || caps.hasKleidiAi || caps.hasHexagonCompiled) {
                                        rawHw.copy(hasVulkan = rawHw.hasVulkan || caps.hasVulkan, hasOpenCl = caps.hasOpenCl)
                                    } else rawHw
                                    val socSuffix = if (hw.socLabel.isNotBlank()) " · ${hw.socLabel}" else ""; SettingRow(title = tr(R.string.settings_hardware), detail = "${hw.localizedSummary()}$socSuffix")
                                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                                }
                                SettingRow(title = tr(R.string.settings_hub_mirror),
                                    detail = "${hubState.hubSettings.localizedDisplayName()} · ${hubState.hubSettings.effectiveBaseUrl}", onClick = { showMirrorSheet = true },
                                    trailing = { TextButton(onClick = { showMirrorSheet = true }) { Text(tr(R.string.common_change)) } })
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                                SettingRow(
                                    title = tr(R.string.settings_model_storage),
                                    detail = hubState.activeStoragePath.ifBlank { tr(R.string.storage_mode_private) },
                                    onClick = { hubViewModel.refreshStoragePermission(); showStorageSheet = true },
                                    trailing = {
                                        TextButton(onClick = {
                                            hubViewModel.refreshStoragePermission(); showStorageSheet = true
                                        }) {
                                            Text(tr(R.string.common_change))
                                        }
                                    }
                                )
                            }
                            settingsGroup("pet-companion-entry", { tr(R.string.pet_settings_section) }) {
                                val isZhPet = LocalLocalizedContext.current.resources.configuration.locales[0]?.language?.startsWith("zh") == true
                                SettingRow(
                                    title = tr(R.string.pet_settings_title),
                                    detail = buildString {
                                        append(petState.activePet?.localizedName(isZhPet) ?: com.tiggy.bako.pets.PetPack.defaultBakoName(isZhPet)); append(" · "); append(if (petState.settings.enabledInApp) tr(R.string.pet_status_shown) else tr(R.string.pet_status_hidden))
                                    },
                                    onClick = { showPetSettings = true },
                                    trailing = {
                                        Row { TextButton(onClick = { showPetPicker = true }) { Text(tr(R.string.pet_menu_switch)) }; TextButton(onClick = { showPetSettings = true }) { Text(tr(R.string.nav_settings)) } }
                                    }
                                )
                            }
                            settingsGroup("oem-background", { "后台保活与省电放行" }) {
                                SettingRow(
                                    title = "${oemGuidance.title(isZh = true)}（${if (ignoringBatteryOpt) "已放行" else "待放行"}）",
                                    detail = "避免长任务或本机 API 在后台被清理",
                                    onClick = { OemBackgroundGuide.openBatteryWhitelist(context); ignoringBatteryOpt = OemBackgroundGuide.isIgnoringBatteryOptimizations(context) },
                                    trailing = {
                                        TextButton(onClick = {
                                            OemBackgroundGuide.openBatteryWhitelist(context); ignoringBatteryOpt = OemBackgroundGuide.isIgnoringBatteryOptimizations(context)
                                        }) {
                                            Text("前往设置")
                                        }
                                    }
                                )
                                Text(if (showOemSteps) "收起机型放行步骤" else "查看 ${oemFamily.name} 放行步骤", color = OmniColors.Accent, style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier .clickable { showOemSteps = !showOemSteps } .padding(bottom = 8.dp))
                                if (showOemSteps) {
                                    Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            oemGuidance.steps(isZh = true).forEachIndexed { idx, step -> Text("${idx + 1}. $step", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall) }
                                        }
                                    }
                                }
                            }
                            settingsGroup("diagnostics-export", { "排障与反馈" }) {
                                SettingRow(
                                    title = "自动上传脱敏错误日志",
                                    detail = "崩溃/报错时上报至 logs.bako.run",
                                    onClick = { com.tiggy.bako.diagnostics.DiagnosticsConsentStore.setAutoUploadEnabled(context, !diagnosticsConsent.autoUploadEnabled) },
                                    trailing = {
                                        Switch(
                                            checked = diagnosticsConsent.autoUploadEnabled,
                                            colors = omniSwitchColors(),
                                            onCheckedChange = { com.tiggy.bako.diagnostics.DiagnosticsConsentStore.setAutoUploadEnabled(context, it) }
                                        )
                                    }
                                )
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                                SettingRow(
                                    title = "诊断日志",
                                    detail = "预览、上传或导出 .zip",
                                    onClick = { showFeedbackDialog = true },
                                    trailing = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (exportingDiagnostics) {
                                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                                                Spacer(Modifier.width(6.dp))
                                            } else {
                                                TextButton(onClick = {
                                                    exportingDiagnostics = true
                                                    scope.launch {
                                                        runCatching {
                                                            val zip = withContext(Dispatchers.IO) { DiagnosticsExporter.export(context) }
                                                            context.startActivity(Intent.createChooser(DiagnosticsExporter.buildShareIntent(context, zip), zip.name))
                                                        }.onFailure { err ->
                                                            Toast.makeText(context, err.message ?: "导出失败", Toast.LENGTH_SHORT).show()
                                                        }
                                                        exportingDiagnostics = false
                                                    }
                                                }) { Text("导出") }
                                            }
                                            TextButton(onClick = { showFeedbackDialog = true }) { Text("上传") }
                                        }
                                    }
                                )
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                                SettingRow(
                                    title = if (unreadFeedbackUpdates > 0) "反馈与许愿（$unreadFeedbackUpdates 条更新）" else "反馈与许愿",
                                    detail = "查看处理进度或提交建议",
                                    onClick = { showTrackingSheet = true },
                                    trailing = {
                                        TextButton(onClick = { showTrackingSheet = true }) {
                                            Text(if (trackedSubmissions.isNotEmpty()) "打开 (${trackedSubmissions.size})" else "打开")
                                        }
                                    }
                                )
                            }
                            settingsGroup("help-guide", { tr(R.string.settings_help_section) }) {
                                SettingRow(title = tr(R.string.settings_onboarding_guide), detail = tr(R.string.settings_onboarding_guide_detail),
                                    modifier = Modifier.spotlightAnchor(SpotlightAnchor.SettingsGuideReplay), onClick = onOpenGuide, trailing = { TextButton(onClick = onOpenGuide) { Text(tr(R.string.common_open)) } })
                            }
                        }
                        SettingsTab.LocalApi -> { item(key = "local-api-panel") { LocalApiSettingsContent() } }
                        SettingsTab.Agent -> { item(key = "agent-panel") { AgentSettingsContent(llmViewModel = llmViewModel) } }
                        SettingsTab.Chat -> {
                            settingsGroup("chat-inference", { tr(R.string.settings_chat_inference) }) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val activeChatModel = llmState.selectedModelChoice ?: llmState.chatModels.firstOrNull { it.ready }; val nativeModelCtx = llmState.loadedTrainContext.takeIf { it > 0 }
                                        ?: activeChatModel?.capabilities?.nativeContextLength
                                    val contextPresets = remember(nativeModelCtx) {
                                        if (nativeModelCtx != null && nativeModelCtx >= LlmViewModel.MIN_CONTEXT_TOKENS) {
                                            (ContextWindowPresets.filter { it <= nativeModelCtx } + nativeModelCtx).distinct().sorted()
                                        } else { ContextWindowPresets }
                                    }
                                    Text(tr(R.string.settings_max_context), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(contextPresets) { tokens ->
                                            ComposerChip(label = formatTokenCount(tokens), onClick = { contextInputError = null; llmViewModel.setContextTokens(tokens) }, selected = llmState.contextTokens == tokens)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OmniTextField(value = contextInput, onValueChange = { contextInput = it.filter(Char::isDigit).take(7); contextInputError = null },
                                            label = tr(R.string.settings_custom_context_label), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                            keyboardActions = KeyboardActions(onDone = { applyCustomContext() }), modifier = Modifier.weight(1f))
                                        TextButton(onClick = applyCustomContext, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr(R.string.common_apply)) }
                                    }
                                    contextInputError?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall) }
                                    val trainHint = buildList {
                                        add(tr(R.string.settings_context_current, llmState.contextTokens))
                                        if (llmState.loadedTrainContext > 0) {
                                            add(tr(R.string.settings_context_loaded, llmState.loadedTrainContext, llmState.loadedEffectiveContext))
                                        } else if (nativeModelCtx != null) {
                                            add(tr(R.string.settings_context_model_native, formatTokenCount(nativeModelCtx), nativeModelCtx))
                                        }
                                        add(tr(R.string.settings_context_mnn_note))
                                    }.joinToString(" · ")
                                    Text(trainHint, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                    val deviceTotalRamGb = remember(context) { runCatching { com.tiggy.bako.data.DeviceHardwareProbe.read(context).totalRamGb }.getOrDefault(12.0) }
                                    if (llmState.contextTokens >= 65_536 && deviceTotalRamGb < 18.0) {
                                        Text(
                                            "上下文 ${formatTokenCount(llmState.contextTokens)}，本机约 ${deviceTotalRamGb.roundToInt()} GB 内存可能吃紧，建议开启 KV 量化或调至 8K–32K。",
                                            color = OmniColors.Warning,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(tr(R.string.settings_max_output), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(MaxNewTokenPresets) { tokens ->
                                            ComposerChip(label = "$tokens", onClick = { maxOutInputError = null; llmViewModel.setMaxNewTokens(tokens) }, selected = llmState.maxNewTokens == tokens)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OmniTextField(value = maxOutInput, onValueChange = { maxOutInput = it.filter(Char::isDigit).take(5); maxOutInputError = null }, label = tr(R.string.settings_custom_output_label),
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                            keyboardActions = KeyboardActions(onDone = { applyCustomMaxOut() }), modifier = Modifier.weight(1f))
                                        TextButton(onClick = applyCustomMaxOut, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr(R.string.common_apply)) }
                                    }
                                    maxOutInputError?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall) }
                                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line, modifier = Modifier.padding(top = 4.dp))
                                    SettingRow(title = tr(R.string.settings_temperature), detail = if (llmState.temperature <= 0.01f) tr(R.string.settings_temperature_greedy)
                                        else String.format(Locale.US, "%.2f", llmState.temperature))
                                    Slider(value = llmState.temperature, onValueChange = { llmViewModel.setTemperature((it * 20).roundToInt() / 20f) }, valueRange = 0f..1.5f)
                                    SettingRow(title = tr(R.string.settings_top_p), detail = String.format(Locale.US, "%.2f", llmState.topP))
                                    Slider(value = llmState.topP, onValueChange = { llmViewModel.setTopP((it * 20).roundToInt() / 20f) }, valueRange = 0.1f..1.0f)
                                    SettingRow(title = tr(R.string.settings_repeat_penalty), detail = String.format(Locale.US, "%.2f", llmState.repeatPenalty))
                                    Slider(value = llmState.repeatPenalty, onValueChange = { llmViewModel.setRepeatPenalty((it * 20).roundToInt() / 20f) }, valueRange = 1.0f..1.4f)
                                    SettingRow(title = tr(R.string.settings_system_prompt), detail = if (llmState.systemPrompt == LlmConversation.SYSTEM_PROMPT) tr(R.string.common_default)
                                        else tr(R.string.common_customized), onClick = { systemPromptExpanded = !systemPromptExpanded },
                                        trailing = { TextButton(onClick = { systemPromptExpanded = !systemPromptExpanded }) { Text(if (systemPromptExpanded) tr(R.string.common_collapse) else tr(R.string.common_edit)) } }
                                        )
                                    if (systemPromptExpanded) {
                                        OmniTextField(value = llmState.systemPrompt, onValueChange = llmViewModel::setSystemPrompt, label = tr(R.string.settings_system_prompt),
                                            minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth())
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { TextButton(onClick = llmViewModel::resetSystemPrompt) { Text(tr(R.string.common_reset_default)) } }
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line); Text(tr(R.string.settings_thermal_profile), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    val profileLabels = mapOf(ThermalPowerProfile.Eco to tr(R.string.settings_thermal_eco), ThermalPowerProfile.Balanced to tr(R.string.settings_thermal_balanced),
                                        ThermalPowerProfile.Performance to tr(R.string.settings_thermal_performance))
                                    OmniTabs(items = ThermalPowerProfile.entries, selected = llmState.thermalProfile, label = { profileLabels[it] ?: it.name }, onSelect = llmViewModel::setThermalProfile)
                                    val thermalDetailRes = when (llmState.thermalProfile) {
                                        ThermalPowerProfile.Eco -> R.string.settings_thermal_eco_desc; ThermalPowerProfile.Balanced -> R.string.settings_thermal_balanced_desc
                                        ThermalPowerProfile.Performance -> R.string.settings_thermal_performance_desc
                                    }
                                    Text(tr(thermalDetailRes), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                    val maxChatThreads = (hubState.deviceHardware?.cpuCores ?: 8).coerceIn(8, 10)
                                    SettingRow(title = tr(R.string.settings_chat_threads), detail = tr(R.string.settings_chat_threads_detail, llmState.threads))
                                    Slider(value = llmState.threads.coerceIn(2, maxChatThreads).toFloat(), onValueChange = { llmViewModel.setThreads(it.roundToInt()) }, valueRange = 2f..maxChatThreads.toFloat(), steps = (maxChatThreads - 3).coerceAtLeast(1))
                                    Text(tr(R.string.settings_kv_precision), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    OmniTabs(items = KvCachePrecision.entries, selected = llmState.ggufKvPrecision, label = { it.label }, onSelect = llmViewModel::setGgufKvPrecision)
                                    Text(llmState.ggufKvPrecision.localizedDetail(), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                    SettingRow(title = tr(R.string.settings_mnn_opencl), detail = tr(R.string.settings_mnn_opencl_detail), onClick = { llmViewModel.setMnnUseOpenCl(!llmState.mnnUseOpenCl) },
                                        trailing = { Switch(checked = llmState.mnnUseOpenCl, onCheckedChange = null, colors = omniSwitchColors()) })
                                    Text(tr(R.string.settings_gguf_backend), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge); val caps = llmState.ggufCapabilities
                                    val visibleBackends = if (com.tiggy.bako.BuildConfig.ENABLE_HEXAGON_NPU) {
                                        GgufComputeBackend.entries
                                    } else { GgufComputeBackend.entries.filterNot { it == GgufComputeBackend.HexagonNpu || it == GgufComputeBackend.HeteroNpuGpuCpu } }
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(visibleBackends) { backend ->
                                            val label = when (backend) {
                                                GgufComputeBackend.Auto -> tr(R.string.settings_gguf_backend_auto); GgufComputeBackend.Cpu -> tr(R.string.settings_gguf_backend_cpu)
                                                GgufComputeBackend.Vulkan -> tr(R.string.settings_gguf_backend_vulkan); GgufComputeBackend.OpenCl -> tr(R.string.settings_gguf_backend_opencl)
                                                GgufComputeBackend.HexagonNpu -> tr(R.string.settings_gguf_backend_hexagon); GgufComputeBackend.HeteroNpuGpuCpu -> tr(R.string.settings_gguf_backend_hetero)
                                            }
                                            val available = caps.isSelectable(backend)
                                            ComposerChip(label = label, onClick = { if (available) llmViewModel.setGgufBackend(backend) }, selected = llmState.ggufBackend == backend, enabled = available)
                                        }
                                    }
                                    val backendDetail = buildList {
                                        if (caps.hasKleidiAi) add(tr(R.string.settings_gguf_backend_kleidiai_on))
                                        when (llmState.ggufBackend) {
                                            GgufComputeBackend.Auto, GgufComputeBackend.Cpu -> add(tr(R.string.settings_gguf_backend_detail_auto))
                                            GgufComputeBackend.Vulkan -> add(tr(R.string.settings_gguf_backend_detail_gpu, caps.vulkanName.ifBlank { "Vulkan GPU" }))
                                            GgufComputeBackend.OpenCl -> add(tr(R.string.settings_gguf_backend_detail_gpu, caps.openClName.ifBlank { "OpenCL GPU" }))
                                            GgufComputeBackend.HexagonNpu -> add(tr(R.string.settings_gguf_backend_hexagon_ready))
                                            GgufComputeBackend.HeteroNpuGpuCpu -> add(tr(R.string.settings_gguf_backend_hetero_ready))
                                        }
                                        if (com.tiggy.bako.BuildConfig.ENABLE_HEXAGON_NPU && !caps.hasHexagonRuntime && caps.hasHexagonFastRpc) { add(tr(R.string.settings_gguf_backend_hexagon_fastrpc)) }
                                        if (llmState.loadedBackendLabel.isNotBlank()) { add(tr(R.string.settings_gguf_backend_active, llmState.loadedBackendLabel)) }
                                    }.joinToString(" · ")
                                    Text(backendDetail, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        SettingsTab.Decision -> {
                            settingsGroup("decision-settings", { tr(R.string.settings_decision_inference) }) {
                                SettingRow(title = tr(R.string.settings_decision_threads), detail = tr(R.string.settings_decision_threads_detail, decisionState.threads))
                                Slider(value = decisionState.threads.toFloat(), onValueChange = { decisionViewModel.setThreads(it.roundToInt()) }, valueRange = 2f..8f, steps = 5)
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line, modifier = Modifier.padding(vertical = 8.dp))
                                Text(tr(R.string.settings_decision_note), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        SettingsTab.Image -> {
                            settingsGroup("image-settings", { tr(R.string.settings_image_gen) }) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SettingRow(title = tr(R.string.settings_image_threads), detail = tr(R.string.settings_image_threads_detail, state.cpuThreads))
                                    Slider(value = state.cpuThreads.toFloat(), onValueChange = { viewModel.setCpuThreads(it.roundToInt()) }, valueRange = 2f..8f, steps = 5)
                                    SettingRow(title = tr(R.string.settings_keep_qwen_loaded), onClick = { viewModel.setKeepModelsLoaded(!state.keepModelsLoaded) },
                                        trailing = { Switch(checked = state.keepModelsLoaded, onCheckedChange = null, colors = omniSwitchColors()) })
                                    Text(tr(R.string.settings_sd_sampler), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(SUPPORTED_SD_SAMPLERS) { sampler ->
                                            ComposerChip(label = samplerDisplayLabel(sampler), onClick = { viewModel.updateCustomSdSettings { it.copy(sampler = sampler) } },
                                                selected = state.customSdSettings.sampler == sampler)
                                        }
                                    }
                                    SettingRow(title = tr(R.string.settings_sd_opencl), detail = tr(R.string.settings_sd_opencl_detail),
                                        onClick = { viewModel.setAllDiffusionOpenCl(!state.customSdSettings.useOpenCl) }, trailing = { Switch(checked = state.customSdSettings.useOpenCl, onCheckedChange = null, colors = omniSwitchColors()) })
                                    SettingRow(title = tr(R.string.settings_sd_vae_tiling), detail = tr(R.string.settings_sd_vae_tiling_detail),
                                        onClick = { viewModel.updateCustomSdSettings { it.copy(vaeTiling = !it.vaeTiling) } }, trailing = { Switch(checked = state.customSdSettings.vaeTiling, onCheckedChange = null, colors = omniSwitchColors()) })
                                }
                            }
                        }
                        SettingsTab.Video -> {
                            settingsGroup("video-settings", { tr(R.string.settings_video_gen) }) {
                                val v = state.videoSettings; val isMiniMaxH3 = state.customVideoModels.firstOrNull { it.id == v.modelId }?.metadata?.get("arch") == "minimax_h3"
                                val resPresets = if (isMiniMaxH3) MiniMaxH3ResolutionPresets else VideoResolutionPresets
                                val framePresets = if (isMiniMaxH3) MiniMaxH3FramePresets else VideoFramePresets
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(tr(R.string.settings_video_res), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(resPresets) { preset ->
                                            ComposerChip(label = tr(preset.labelRes), onClick = { viewModel.setVideoResolution(preset.width, preset.height) },
                                                selected = v.width == preset.width && v.height == preset.height)
                                        }
                                    }
                                    Text(tr(R.string.settings_video_frames), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    OmniTabs(items = framePresets, selected = v.numFrames, label = { localized.getString(R.string.common_frames_value, it) }, onSelect = viewModel::setVideoNumFrames)
                                    SettingRow(title = tr(R.string.settings_video_steps), detail = tr(R.string.settings_video_steps_detail, v.steps))
                                    Slider(value = v.steps.toFloat(), onValueChange = { viewModel.setVideoSteps(it.roundToInt()) }, valueRange = 1f..12f, steps = 10)
                                    SettingRow(title = tr(R.string.settings_video_shift), detail = String.format(Locale.US, "%.1f", v.shift))
                                    Slider(value = v.shift.coerceIn(1.0f, 14.0f), onValueChange = { viewModel.setVideoShift((it * 2f).roundToInt() / 2f) }, valueRange = 1.0f..14.0f)
                                    SettingRow(title = tr(R.string.settings_video_threads), detail = tr(R.string.settings_video_threads_detail, v.threads))
                                    Slider(value = v.threads.toFloat(), onValueChange = { viewModel.setVideoThreads(it.roundToInt()) }, valueRange = 2f..8f, steps = 5)
                                    SettingRow(title = tr(R.string.settings_video_opencl), detail = tr(R.string.settings_video_opencl_detail),
                                        onClick = { viewModel.setAllDiffusionOpenCl(!v.useOpenCl) }, trailing = { Switch(checked = v.useOpenCl, onCheckedChange = null, colors = omniSwitchColors()) })
                                    SettingRow(title = tr(R.string.settings_video_vae_tiling), detail = tr(R.string.settings_video_vae_tiling_detail),
                                        onClick = { viewModel.setVideoVaeTiling(!v.vaeTiling) }, trailing = { Switch(checked = v.vaeTiling, onCheckedChange = null, colors = omniSwitchColors()) })
                                    SettingRow(title = tr(R.string.settings_video_disk_stream), detail = tr(R.string.settings_video_disk_stream_detail),
                                        onClick = { viewModel.setVideoDiskStreaming(!v.diskStreaming) }, trailing = { Switch(checked = v.diskStreaming, onCheckedChange = null, colors = omniSwitchColors()) })
                                }
                            }
                        }
                        SettingsTab.Music -> {
                            settingsGroup("music-settings", { tr(R.string.settings_music_gen) }) {
                                val m = state.musicSettings
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SettingRow(title = tr(R.string.settings_music_vulkan), detail = tr(R.string.settings_music_vulkan_detail),
                                        onClick = { viewModel.setMusicUseVulkan(!m.useVulkan) }, trailing = { Switch(checked = m.useVulkan, onCheckedChange = null, colors = omniSwitchColors()) })
                                    SettingRow(title = tr(R.string.settings_music_threads), detail = tr(R.string.settings_music_threads_detail, m.threads))
                                    Slider(value = m.threads.toFloat(), onValueChange = { viewModel.setMusicThreads(it.roundToInt()) }, valueRange = 2f..8f, steps = 5)
                                    Text(tr(R.string.settings_music_duration), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    OmniTabs(items = MusicDurationPresets, selected = m.targetDurationSec, label = { localized.getString(R.string.common_seconds_value, it) }, onSelect = viewModel::setMusicTargetDuration)
                                    SettingRow(title = tr(R.string.settings_music_ode_steps), detail = tr(R.string.common_steps_value, m.odeSteps))
                                    Slider(value = m.odeSteps.toFloat(), onValueChange = { viewModel.setMusicOdeSteps(it.roundToInt()) }, valueRange = 4f..32f)
                                    Text(tr(R.string.settings_music_cot), color = OmniColors.Ink, style = MaterialTheme.typography.bodyLarge)
                                    val cotLabels = mapOf(CoTMode.Melody to CoTMode.Melody.localizedLabel(), CoTMode.Full to CoTMode.Full.localizedLabel(), CoTMode.Off to CoTMode.Off.localizedLabel())
                                    OmniTabs(items = CoTMode.entries, selected = m.cotMode, label = { cotLabels[it] ?: it.name }, onSelect = viewModel::setMusicCotMode)
                                }
                            }
                        }
                        SettingsTab.Voice -> {
                            settingsGroup("voice-settings", { tr(R.string.nav_voice) }) {
                                val sp = speechState.settings
                                val selectedTtsName = when {
                                    sp.modelId.isBlank() -> "Ming-3.0-tts 0.5B (Q8_0)"
                                    sp.modelId == AsrSettings.BUILTIN_LFM3_AUDIO_ID -> "LFM3-Audio 2B (Q4_K_M)"
                                    else -> speechState.customModels.firstOrNull { it.id == sp.modelId }?.name ?: speechState.activeFamily.displayName
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    SettingRow(
                                        title = tr(R.string.settings_default_voice_model),
                                        detail = selectedTtsName,
                                        onClick = { speechViewModel.refreshBuiltInStatus(); showSpeechModelSheet = true },
                                        trailing = { Icon(Icons.Outlined.ChevronRight, null, tint = OmniColors.Dim) }
                                    )
                                    SettingRow(title = tr(R.string.settings_music_threads), detail = tr(R.string.settings_music_threads_detail, sp.threads))
                                    Slider(value = sp.threads.toFloat(), onValueChange = { speechViewModel.setThreads(it.roundToInt()) }, valueRange = 2f..8f, steps = 5)
                                    SettingRow(title = tr(R.string.voice_guidance_scale), detail = String.format(Locale.US, "%.1f", sp.guidanceScale))
                                    Slider(value = sp.guidanceScale, onValueChange = { speechViewModel.setGuidanceScale((it * 10f).roundToInt() / 10f) }, valueRange = 0.5f..4.0f)
                                    SettingRow(title = tr(R.string.voice_vulkan_title), detail = tr(R.string.voice_vulkan_desc),
                                        trailing = { Switch(checked = sp.useVulkan, onCheckedChange = speechViewModel::setUseVulkan, colors = omniSwitchColors()) })
                                }
                            }
                        }
                    }
                }
            }
                }
            }
        }
    }
    if (showMirrorSheet) { MirrorSourceSheet(hubState, hubViewModel) { showMirrorSheet = false } }
    if (showStorageSheet) {
        ModelStorageSheet(state = hubState, hubViewModel = hubViewModel,
            onModelsChanged = { viewModel.refreshAllModelStatuses(); llmViewModel.refreshModels(); decisionViewModel.refreshModel(); speechViewModel.refreshBuiltInStatus() }, onDismiss = { showStorageSheet = false })
    }
    if (showLanguageSheet) { LanguagePickerSheet(selected = appLanguage, onSelect = { lang -> AppLanguageManager.setLanguage(context, lang); showLanguageSheet = false }, onDismiss = { showLanguageSheet = false }) }
    if (showPetPicker) { PetPickerSheet(onDismiss = { showPetPicker = false }, onOpenSettings = { showPetSettings = true }) }
    if (showPetSettings) { PetSettingsSheet(speechViewModel = speechViewModel, onDismiss = { showPetSettings = false }, onOpenPicker = { showPetPicker = true }) }
    if (showFeedbackDialog) { DiagnosticsFeedbackDialog(errorSummary = "", category = "settings", onDismiss = { showFeedbackDialog = false }) }
    if (showTrackingSheet) { DiagnosticsTrackingSheet(initialTabWish = false, onDismiss = { showTrackingSheet = false }) }
    if (showSpeechModelSheet) {
        SpeechModelSheet(
            state = speechState,
            onSelect = { id -> speechViewModel.selectModel(id); showSpeechModelSheet = false },
            onModels = null,
            onDismiss = { showSpeechModelSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun LanguagePickerSheet(selected: AppLanguage, onSelect: (AppLanguage) -> Unit, onDismiss: () -> Unit) {
    OmniSheet(title = tr(R.string.settings_language_picker_title), onDismiss = onDismiss) {
        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item(key = AppLanguage.System.tag) {
                LanguageOptionRow(label = AppLanguage.System.displayLabel(), selected = selected == AppLanguage.System, onClick = { onSelect(AppLanguage.System) })
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line, modifier = Modifier.padding(vertical = 6.dp))
            }
            items(AppLanguage.EXPLICIT_LANGUAGES, key = { it.tag }) { lang -> LanguageOptionRow(label = lang.nativeName, selected = selected == lang, onClick = { onSelect(lang) }) }
        }
    }
}

@Composable private fun LanguageOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    LiquidGlassControl(
        kind = if (selected) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
        shape = RoundedCornerShape(12.dp),
        radiusDp = 12.dp,
        tintColor = if (selected) OmniColors.AccentSoft.copy(alpha = if (LocalOmniPalette.current.dark) 0.85f else 0.92f) else androidx.compose.ui.graphics.Color.Transparent,
        alertRimColor = if (selected) OmniColors.Accent.copy(alpha = 0.35f) else androidx.compose.ui.graphics.Color.Unspecified,
        modifier = Modifier.fillMaxWidth().liquidGlassInteractive(swellAmount = 0.018f).clickable(onClick = onClick)
    ) {
        Row(modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, color = if (selected) liquidGlassAccentInk(LocalOmniPalette.current) else OmniColors.Ink, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, modifier = Modifier.weight(1f))
            if (selected) { Icon(Icons.Outlined.Check, contentDescription = tr(R.string.common_current), tint = liquidGlassAccentInk(LocalOmniPalette.current), modifier = Modifier.size(18.dp)) }
        }
    }
}

internal fun samplerDisplayLabel(sampler: String): String = when (sampler) {
    "euler" -> "Euler"; "euler_a" -> "Euler a"
    "dpm++2m" -> "DPM++ 2M"
    "lcm" -> "LCM"; "heun" -> "Heun"; else -> sampler
}

private fun formatTokenCount(tokens: Int): String = when {
    tokens >= 1_048_576 && tokens % 1_048_576 == 0 -> "${tokens / 1_048_576}M"
    tokens >= 1_000_000 -> String.format(Locale.US, "%.1fM", tokens / 1_048_576.0)
    tokens >= 1024 && tokens % 1024 == 0 -> "${tokens / 1024}K"
    tokens >= 1000 && tokens % 1000 == 0 -> "${tokens / 1000}K"
    else -> tokens.toString()
}
