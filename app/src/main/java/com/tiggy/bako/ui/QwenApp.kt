package com.tiggy.bako.ui

import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.Color
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.DecisionViewModel
import com.tiggy.bako.ImageEnhanceViewModel
import com.tiggy.bako.KnowledgeBaseViewModel
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.ModelHubViewModel
import com.tiggy.bako.OcrViewModel
import com.tiggy.bako.QwenUiState
import com.tiggy.bako.QwenViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.TranscribeViewModel
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.data.*
import com.tiggy.bako.peer.ComputeTargetManager
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * App root. One sidebar (drawer on phones, permanent pane at 840dp and wider) switches between the
 * five workspaces and the work directory, models and settings pages. Each destination draws its
 * own [WorkspaceScaffold]; [onMenu] is null when the sidebar is permanently visible.
 */
@Composable fun QwenApp(viewModel: QwenViewModel, llmViewModel: LlmViewModel, decisionViewModel: DecisionViewModel, hubViewModel: ModelHubViewModel, kbViewModel: KnowledgeBaseViewModel, speechViewModel: SpeechViewModel,
    transcribeViewModel: TranscribeViewModel, ocrViewModel: OcrViewModel, imageEnhanceViewModel: ImageEnhanceViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle(); val llmState by llmViewModel.state.collectAsStateWithLifecycle()
    val decisionState by decisionViewModel.state.collectAsStateWithLifecycle(); val speechState by speechViewModel.state.collectAsStateWithLifecycle()
    val transcribeState by transcribeViewModel.state.collectAsStateWithLifecycle(); val ocrState by ocrViewModel.state.collectAsStateWithLifecycle()
    val enhanceState by imageEnhanceViewModel.state.collectAsStateWithLifecycle(); val updateState by AppUpdateManager.state.collectAsStateWithLifecycle()
    val computeState by ComputeTargetManager.state.collectAsStateWithLifecycle(); val pendingPairRequests by LocalApiServerController.pendingPairRequests.collectAsStateWithLifecycle()
    val context = LocalContext.current; val appVersion = remember(context) { AppUpdateManager.currentAppVersion(context) }
    var page by rememberSaveable { mutableStateOf(AppPage.Workspace) }; var previewImagePath by remember { mutableStateOf<String?>(null) }
    var showModeSheet by remember { mutableStateOf(false) }; var showComputeSheet by remember { mutableStateOf(false) }
    var showDiagnosticsConsent by remember { mutableStateOf(false) }
    val spotlight = remember { SpotlightController() }; val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (com.tiggy.bako.BuildConfig.ENABLE_SELF_UPDATER) { AppUpdateManager.autoCheckOnce(context) }
        val (consent, tracked) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.tiggy.bako.diagnostics.DiagnosticsConsentStore.ensureLoaded(context) to
                com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.ensureLoaded(context)
        }
        if (consent.autoUploadEnabled) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportPendingCrashIfConsented(context) }
            }
        }
        if (tracked.isNotEmpty()) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.syncStatuses(context) }
            }
        }
        if (!OnboardingPreferences.hasCompleted(context)) {
            delay(350L); spotlight.start(fromSettings = false)
        } else if (!consent.hasPrompted) {
            delay(400L); showDiagnosticsConsent = true
        }
    }
    val activity = WorkspaceActivity(buildSet {
        if (llmState.phase == LlmPhase.Generating || llmState.phase == LlmPhase.Loading) add(AppDomain.Conversation)
        if (decisionState.busy) add(AppDomain.Decision)
        if (speechState.running) add(AppDomain.VoiceStudio)
        if (transcribeState.activeJob != null || transcribeState.isRecording) add(AppDomain.TranscribeStudio)
        if (ocrState.activeJob != null) add(AppDomain.OcrStudio)
        if (enhanceState.processing) add(AppDomain.ImageStudio)
        when (state.activeTask?.domain) { TaskDomain.Image -> add(AppDomain.ImageStudio); TaskDomain.Music -> add(AppDomain.MusicStudio); TaskDomain.Video -> add(AppDomain.VideoStudio); else -> Unit }
    })
    CompositionLocalProvider(LocalSpotlightController provides spotlight, LocalOpenComputeTargetSheet provides { showComputeSheet = true }) {
    BoxWithConstraints(Modifier.fillMaxSize().background(OmniColors.Background)) {
        val wide = maxWidth >= 840.dp; val drawer = rememberDrawerState(DrawerValue.Closed); val openMenu: (() -> Unit)? = if (wide) null else ({ scope.launch { drawer.open() } })
        LaunchedEffect(spotlight, wide) {
            spotlight.onFinished = { fromSettings ->
                OnboardingPreferences.markCompleted(context)
                scope.launch {
                    if (!wide && drawer.isOpen) drawer.close()
                    if (!fromSettings) {
                        viewModel.setDomain(AppDomain.Conversation); page = AppPage.Workspace
                        if (!com.tiggy.bako.diagnostics.DiagnosticsConsentStore.hasPrompted(context)) { showDiagnosticsConsent = true }
                    }
                }
            }
        }
        val sidebar = @Composable {
            OmniSidebar(
                domain = state.domain,
                page = page,
                activity = activity,
                llmState = llmState,
                llmViewModel = llmViewModel,
                onDomain = viewModel::setDomain,
                onPage = { page = it },
                onNavigated = { if (!wide) scope.launch { drawer.close() } },
                appVersion = appVersion,
                hasAppUpdate = updateState.hasUpdate,
                onVersionClick = {
                    if (updateState.hasUpdate) AppUpdateManager.openUpdateDialog()
                    else page = AppPage.About
                }
            )
        }
        val destination = @Composable {
            Destination(page = page, state = state, viewModel = viewModel, llmViewModel = llmViewModel, decisionViewModel = decisionViewModel, hubViewModel = hubViewModel,
                kbViewModel = kbViewModel, speechViewModel = speechViewModel, transcribeViewModel = transcribeViewModel, ocrViewModel = ocrViewModel,
                imageEnhanceViewModel = imageEnhanceViewModel, onMenu = openMenu, onPreview = { previewImagePath = it }, onPage = { page = it }, onSwitchMode = { showModeSheet = true },
                onOpenGuide = { showModeSheet = false; spotlight.start(fromSettings = true) })
        }
        BackHandler(enabled = !wide && drawer.isOpen && !spotlight.active) { scope.launch { drawer.close() } }
        BackHandler(enabled = page != AppPage.Workspace && !drawer.isOpen && !spotlight.active) { page = AppPage.Workspace }
        val samples = com.tiggy.bako.telemetry.PerformanceTelemetryHub.state.collectAsStateWithLifecycle()
        val perfExpanded by remember(samples) { derivedStateOf { samples.value.expanded } }
        val perfEnabled by remember(samples) { derivedStateOf { samples.value.enabled } }
        val downloadState by ModelDownloadManager.state.collectAsStateWithLifecycle()
        val apiStatus by LocalApiServerController.status.collectAsStateWithLifecycle()
        val drawerShowing = !wide && (drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed)
        // Only enable full-root Haze while the expanded Dynamic Island hub is visible (+150ms exit hold).
        var rootHazeHold by remember { mutableStateOf(false) }
        LaunchedEffect(perfExpanded) {
            if (perfExpanded) {
                rootHazeHold = true
            } else {
                delay(150L)
                rootHazeHold = false
            }
        }
        val useRootHaze = (perfExpanded || rootHazeHold) && !spotlight.active && !drawerShowing && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        val rootHaze = remember { HazeState() }
        val activeDownload = downloadState.active
        val activeDownloadId = activeDownload?.id
        val isRecording = transcribeState.isRecording || speechState.isRecordingRef
        val recSeconds = if (transcribeState.isRecording) transcribeState.recordingSec else speechState.refRecordingSec
        val recAmp = if (transcribeState.isRecording) transcribeState.micAmplitude else speechState.refAmplitude
        val playingMusic = state.isMusicPlaying && state.nowPlayingTrack != null
        val playingSpeech = !playingMusic && speechState.isPlaying && speechState.nowPlayingClip != null
        val islandInput = remember(
            llmState.pendingApproval, isRecording, transcribeState.isVoiceCallRecording, recSeconds, recAmp,
            activeDownload, downloadState.queue.size, playingMusic, state.nowPlayingTrack?.title,
            playingSpeech, speechState.nowPlayingClip?.text, apiStatus.running, apiStatus.port,
            pendingPairRequests.size, computeState.activeRemotePeer, computeState.activeRemoteOnline,
            computeState.activeRemoteLatencyMs
        ) {
            com.tiggy.bako.telemetry.DynamicIslandInput(
                pendingApprovalTool = llmState.pendingApproval?.toolName,
                isRecordingVoice = isRecording,
                isVoiceCallRecording = transcribeState.isVoiceCallRecording,
                recordingSeconds = recSeconds,
                recordingAmplitude = recAmp,
                activeDownloadTitle = activeDownload?.title,
                downloadFraction = activeDownload?.fraction ?: 0f,
                downloadDownloadedBytes = activeDownload?.downloadedBytes ?: 0L,
                downloadTotalBytes = activeDownload?.totalBytes ?: 0L,
                downloadBytesPerSec = activeDownload?.bytesPerSecond ?: 0L,
                downloadQueueCount = downloadState.queue.size,
                playingMediaTitle = when {
                    playingMusic -> state.nowPlayingTrack?.title
                    playingSpeech -> speechState.nowPlayingClip?.text?.take(28)
                    else -> null
                },
                playingIsMusic = playingMusic,
                localApiRunning = apiStatus.running,
                localApiPort = apiStatus.port,
                pendingPairCount = pendingPairRequests.size,
                remotePeerName = computeState.activeRemotePeer?.deviceName,
                remotePeerOnline = computeState.activeRemoteOnline,
                remotePeerLatencyMs = computeState.activeRemoteLatencyMs
            )
        }
        // Only the metric reader observes sampling updates. Stable providers keep the drawer
        // and workspace out of invalidations when a new sensor sample arrives.
        val latestInput = rememberUpdatedState(islandInput)
        val pill = remember(samples) {
            @Composable { DynamicIslandTopBarPill(input = latestInput.value.copy(telemetry = samples.value)) }
        }
        val dynamicIslandPillSlot = pill.takeIf { perfEnabled && !spotlight.active }
        CompositionLocalProvider(
            LocalDynamicIslandPill provides dynamicIslandPillSlot,
            LocalWelcomeVisible provides (!drawerShowing && !spotlight.active && !perfExpanded)
        ) {
            Box(Modifier.fillMaxSize().then(if (useRootHaze) Modifier.haze(rootHaze) else Modifier)) {
                if (wide) {
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.background(OmniColors.Sidebar)) { sidebar() }
                        VerticalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                        Box(Modifier.weight(1f)) { destination() }
                    }
                } else {
                    val palette = LocalOmniPalette.current
                    val drawerHaze = remember { HazeState() }
                    // A moving drawer would invalidate a screen-sized blur at every offset.
                    // Sample stationary content only, and skip the capture entirely for an empty chat.
                    val blankChat = page == AppPage.Workspace && state.domain == AppDomain.Conversation &&
                        llmState.conversation?.messages.isNullOrEmpty()
                    val drawerAtRest by remember(drawer) {
                        derivedStateOf {
                            drawer.isOpen && drawer.currentOffset == 0f &&
                                drawer.targetValue == DrawerValue.Open && !drawer.isAnimationRunning
                        }
                    }
                    val blurDrawer = !blankChat && drawerAtRest && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                    val drawerStyle = remember(palette) {
                        HazeStyle(
                            backgroundColor = palette.sidebar,
                            tint = HazeTint(palette.sidebar.copy(alpha = if (palette.dark) 0.76f else 0.66f)),
                            blurRadius = 18.dp,
                            noiseFactor = 0.01f,
                            fallbackTint = HazeTint(palette.sidebar)
                        )
                    }
                    ModalNavigationDrawer(
                        drawerState = drawer,
                        gesturesEnabled = !spotlight.active,
                        scrimColor = palette.scrim,
                        drawerContent = {
                            ModalDrawerSheet(
                                modifier = Modifier.width(SidebarWidth),
                                drawerContainerColor = Color.Transparent,
                                drawerShape = RoundedCornerShape(topEnd = 32.dp, bottomEnd = 32.dp),
                                windowInsets = WindowInsets(0)
                            ) {
                                Box(if (blurDrawer) Modifier.hazeChild(drawerHaze, drawerStyle)
                                    else Modifier.background(palette.sidebar)) { sidebar() }
                            }
                        }
                    ) {
                        Box(if (blurDrawer) Modifier.haze(drawerHaze) else Modifier) { destination() }
                    }
                }
            }
        }
        // Pass rootHaze explicitly ONLY to sibling overlay outside Modifier.haze(rootHaze).
        if (perfExpanded || rootHazeHold) BakoDynamicIslandOverlay(
            input = islandInput.copy(telemetry = samples.value),
            hazeState = if (useRootHaze) rootHaze else null,
            hidden = spotlight.active || drawerShowing,
            onStopInference = if (llmState.pendingApproval != null) null else ({
                val activeMod = samples.value.workload.modality.lowercase()
                val activeTask = state.activeTask
                when {
                    activeMod == "decision" && decisionState.busy -> decisionViewModel.cancel()
                    activeMod == "asr" && transcribeState.activeJob != null -> transcribeViewModel.cancelActive()
                    activeMod == "ocr" && ocrState.activeJob != null -> ocrViewModel.cancelActive()
                    activeMod == "enhance" && enhanceState.processing -> imageEnhanceViewModel.cancelActive()
                    activeMod == "video" && activeTask?.domain == TaskDomain.Video -> viewModel.cancelVideoGeneration()
                    activeMod == "music" && activeTask?.domain == TaskDomain.Music -> viewModel.cancelMusicGeneration()
                    activeMod == "image" && activeTask?.domain == TaskDomain.Image -> viewModel.cancelJob(activeTask.id)
                    activeMod == "tts" && speechState.running -> speechViewModel.cancelSynthesis()
                    llmState.phase == LlmPhase.Loading || llmState.phase == LlmPhase.Generating -> llmViewModel.cancel()
                    activeTask?.domain == TaskDomain.Video -> viewModel.cancelVideoGeneration()
                    activeTask?.domain == TaskDomain.Music -> viewModel.cancelMusicGeneration()
                    activeTask?.domain == TaskDomain.Image -> viewModel.cancelJob(activeTask.id)
                    decisionState.busy -> decisionViewModel.cancel()
                    transcribeState.activeJob != null -> transcribeViewModel.cancelActive()
                    ocrState.activeJob != null -> ocrViewModel.cancelActive()
                    enhanceState.processing -> imageEnhanceViewModel.cancelActive()
                    speechState.running -> speechViewModel.cancelSynthesis()
                }
            }),
            onStopRecording = if (transcribeState.isVoiceCallRecording) ({
                transcribeViewModel.cancelRecording()
            }) else ({
                if (transcribeState.isRecording) transcribeViewModel.stopRecordingAndTranscribe()
                else if (speechState.isRecordingRef) speechViewModel.stopRecordingCloneSample()
            }),
            onStopPlayback = {
                if (state.isMusicPlaying) viewModel.stopMusic()
                if (speechState.isPlaying) speechViewModel.stopPlayback()
            },
            onCancelDownload = { if (activeDownloadId != null) ModelDownloadManager.cancelQueued(activeDownloadId) },
            onOpenModels = { com.tiggy.bako.telemetry.PerformanceTelemetryHub.setExpanded(false); page = AppPage.Models },
            onOpenChat = { com.tiggy.bako.telemetry.PerformanceTelemetryHub.setExpanded(false); viewModel.setDomain(AppDomain.Conversation); page = AppPage.Workspace },
            onOpenComputeSheet = { com.tiggy.bako.telemetry.PerformanceTelemetryHub.setExpanded(false); showComputeSheet = true }
        )
        if (spotlight.active) {
            SpotlightGuideOverlay(
                controller = spotlight,
                onPrepareDestination = { dest ->
                    when (dest) {
                        SpotlightDestination.Chat -> {
                            viewModel.setDomain(AppDomain.Conversation); page = AppPage.Workspace
                            if (!wide && drawer.isOpen) drawer.close()
                        }
                        SpotlightDestination.Sidebar, SpotlightDestination.SidebarModesExpanded -> {
                            viewModel.setDomain(AppDomain.Conversation); page = AppPage.Workspace
                            if (!wide && !drawer.isOpen) drawer.open()
                        }
                        SpotlightDestination.Image -> {
                            if (!wide && drawer.isOpen) drawer.close()
                            viewModel.setDomain(AppDomain.ImageStudio); page = AppPage.Workspace
                        }
                        SpotlightDestination.Ocr -> {
                            if (!wide && drawer.isOpen) drawer.close()
                            viewModel.setDomain(AppDomain.OcrStudio); page = AppPage.Workspace
                        }
                        SpotlightDestination.KnowledgeBase -> {
                            if (!wide && drawer.isOpen) drawer.close()
                            page = AppPage.KnowledgeBase
                        }
                        SpotlightDestination.Models -> {
                            if (!wide && drawer.isOpen) drawer.close()
                            page = AppPage.Models
                        }
                        SpotlightDestination.Settings -> {
                            if (!wide && drawer.isOpen) drawer.close()
                            page = AppPage.Settings
                        }
                    }
                }
            )
        }
    }
    }
    state.alert?.let { message ->
        OmniGlassDialog(onDismissRequest = viewModel::clearError, title = { Text(tr(R.string.common_action_needed)) }, text = { Text(message) },
            confirmButton = { LiquidGlassPill(selected = true, onClick = viewModel::clearError) { Text(tr(R.string.common_got_it), color = liquidGlassAccentInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge) } })
    }
    previewImagePath?.let { path -> ImagePreviewDialog(path, viewModel, onDismiss = { previewImagePath = null }) }
    if (showModeSheet) {
        WorkspaceModeSheet(currentDomain = state.domain, activity = activity, onSelect = { picked -> showModeSheet = false; viewModel.setDomain(picked); page = AppPage.Workspace }, onDismiss = { showModeSheet = false })
    }
    if (showComputeSheet) { ComputeTargetSheet(onDismiss = { showComputeSheet = false }) }
    if (showDiagnosticsConsent) {
        DiagnosticsConsentDialog(
            onAccept = {
                com.tiggy.bako.diagnostics.DiagnosticsConsentStore.recordInitialDecision(context, allowAutoUpload = true)
                showDiagnosticsConsent = false
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportPendingCrashIfConsented(context) }
                }
            },
            onDecline = {
                com.tiggy.bako.diagnostics.DiagnosticsConsentStore.recordInitialDecision(context, allowAutoUpload = false)
                showDiagnosticsConsent = false
            }
        )
    }
    // Host Phone A owner-approval dialog for incoming LAN pairing requests
    pendingPairRequests.firstOrNull()?.let { req ->
        OmniGlassDialog(onDismissRequest = { LocalApiServerController.denyPendingPeer(req.requestId) }, title = { Text(tr(R.string.peer_approve_dialog_title)) },
            text = { Text(tr(R.string.peer_approve_dialog_body, req.clientName, req.remoteIp)) },
            confirmButton = { LiquidGlassPill(selected = true, onClick = { LocalApiServerController.approvePendingPeer(req.requestId) }) { Text(tr(R.string.peer_approve_allow), color = liquidGlassAccentInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge) } },
            dismissButton = { TextButton(onClick = { LocalApiServerController.denyPendingPeer(req.requestId) }) { Text(tr(R.string.peer_approve_deny), color = liquidGlassDangerInk(LocalOmniPalette.current)) } })
    }
    // Client Phone B confirmation dialog when opened via NFC tap or QR `bako://connect?...`
    computeState.pendingConnectUri?.let { uri ->
        OmniGlassDialog(
            onDismissRequest = ComputeTargetManager::dismissPendingConnectUri,
            title = { Text(tr(R.string.peer_incoming_uri_title)) },
            text = { Text(tr(R.string.peer_incoming_uri_body, uri.deviceName ?: uri.host, uri.host, uri.port)) },
            confirmButton = {
                LiquidGlassPill(selected = true, onClick = {
                    ComputeTargetManager.connectAndPair(context, uri); showComputeSheet = true
                }) {
                    Text(tr(R.string.peer_connect_action), color = liquidGlassAccentInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = { TextButton(onClick = ComputeTargetManager::dismissPendingConnectUri) { Text(tr(R.string.common_cancel), color = OmniColors.Muted) } }
        )
    }
    if (com.tiggy.bako.BuildConfig.ENABLE_SELF_UPDATER && updateState.showDialog && updateState.latest != null) {
        AppUpdateDialog(
            state = updateState,
            onDownloadOrInstall = {
                val ready = updateState.readyApkPath?.let(::File)?.takeIf { it.isFile }
                if (ready != null) { AppUpdateManager.launchApkInstaller(context, ready) } else { AppUpdateManager.startUpdateDownload(context) }
            },
            onCancelDownload = AppUpdateManager::cancelDownload,
            onIgnore = { AppUpdateManager.ignoreCurrentUpdate(context) },
            onDismiss = AppUpdateManager::dismissDialog
        )
    }
}

@Composable private fun AppUpdateDialog(state: AppUpdateUiState, onDownloadOrInstall: () -> Unit, onCancelDownload: () -> Unit, onIgnore: () -> Unit, onDismiss: () -> Unit) {
    val latest = state.latest ?: return; val localizedCtx = LocalLocalizedContext.current; val preferZh = remember(localizedCtx) { localizedCtx.resources.configuration.locales[0]?.language?.startsWith("zh") == true }
    val notes = remember(latest, preferZh) { latest.localizedNotes(preferZh) }; val readyFile = state.readyApkPath?.let(::File)?.takeIf { it.isFile }
    OmniGlassDialog(
        onDismissRequest = { if (!state.downloading) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { Text(tr(R.string.update_dialog_title, latest.versionName), color = OmniColors.Ink); UpdateNewBadge() }
        },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val meta = buildList {
                    if (state.currentVersion.isNotBlank()) add("v${state.currentVersion} → v${latest.versionName}")
                    if (latest.apkSizeBytes > 0L) add(formatBytesCompact(latest.apkSizeBytes))
                }.joinToString(" · ")
                if (meta.isNotBlank()) { Text(meta, color = OmniColors.Muted, style = MaterialTheme.typography.labelMedium) }
                if (notes.isNotBlank()) { Text(notes, color = OmniColors.Ink, style = MaterialTheme.typography.bodySmall) }
                if (state.downloading) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val pct = (state.progress * 100f).toInt().coerceIn(0, 100)
                        val progressText = if (state.totalBytes > 0L) {
                            tr(R.string.update_downloading_fmt, pct, formatBytesCompact(state.downloadedBytes), formatBytesCompact(state.totalBytes))
                        } else { tr(R.string.update_downloading_preparing) }
                        Text(progressText, color = OmniColors.Accent, style = MaterialTheme.typography.labelSmall)
                        if (state.totalBytes > 0L) {
                            LinearProgressIndicator(progress = { state.progress }, drawStopIndicator = {}, gapSize = 0.dp, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)), color = OmniColors.Accent, trackColor = OmniColors.Field)
                        } else { LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)), color = OmniColors.Accent, trackColor = OmniColors.Field) }
                    }
                }
                state.error?.let { err -> Text(err, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            if (state.downloading) {
                TextButton(onClick = onCancelDownload) { Text(tr(R.string.common_cancel), color = OmniColors.Danger) }
            } else { TextButton(onClick = onDownloadOrInstall) { Text(if (readyFile != null) tr(R.string.update_install_now) else tr(R.string.update_download_now), color = OmniColors.Accent) } }
        },
        dismissButton = {
            if (!state.downloading) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onIgnore) { Text(tr(R.string.update_ignore_version), color = OmniColors.Dim) }; TextButton(onClick = onDismiss) { Text(tr(R.string.update_later), color = OmniColors.Muted) }
                }
            }
        }
    )
}

@Composable private fun Destination(page: AppPage, state: QwenUiState, viewModel: QwenViewModel, llmViewModel: LlmViewModel, decisionViewModel: DecisionViewModel, hubViewModel: ModelHubViewModel,
    kbViewModel: KnowledgeBaseViewModel, speechViewModel: SpeechViewModel, transcribeViewModel: TranscribeViewModel, ocrViewModel: OcrViewModel, imageEnhanceViewModel: ImageEnhanceViewModel, onMenu: (() -> Unit)?,
    onPreview: (String) -> Unit, onPage: (AppPage) -> Unit, onSwitchMode: () -> Unit, onOpenGuide: () -> Unit) {
    when (page) {
        AppPage.Workspace -> when (state.domain) {
            AppDomain.Conversation -> LlmChatScreen(viewModel = llmViewModel, kbViewModel = kbViewModel, speechViewModel = speechViewModel, transcribeViewModel = transcribeViewModel,
                onMenu = onMenu, onModels = { onPage(AppPage.Models) }, onManageKnowledgeBases = { onPage(AppPage.KnowledgeBase) }, onPreviewImage = onPreview, onOpenSettings = { onPage(AppPage.Settings) })
            AppDomain.Decision -> DecisionScreen(viewModel = decisionViewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) }, onSwitchMode = onSwitchMode)
            AppDomain.ImageStudio -> ImageWorkspace(state = state, viewModel = viewModel, enhanceViewModel = imageEnhanceViewModel, onMenu = onMenu, onPreview = onPreview,
                onModels = { onPage(AppPage.Models) }, onSwitchMode = onSwitchMode)
            AppDomain.MusicStudio -> MusicWorkspace(state = state, viewModel = viewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) }, onSwitchMode = onSwitchMode)
            AppDomain.VideoStudio -> VideoWorkspace(state = state, viewModel = viewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) }, onSwitchMode = onSwitchMode)
            AppDomain.VoiceStudio -> SpeechWorkspace(viewModel = speechViewModel, transcribeViewModel = transcribeViewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) }, onSwitchMode = onSwitchMode)
            AppDomain.TranscribeStudio -> TranscribeWorkspace(viewModel = transcribeViewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) },
                onSummarizeInChat = { prompt -> llmViewModel.createConversation(); llmViewModel.updateDraft(prompt); viewModel.setDomain(AppDomain.Conversation); onPage(AppPage.Workspace) }, onSwitchMode = onSwitchMode)
            AppDomain.OcrStudio -> OcrWorkspace(viewModel = ocrViewModel, onMenu = onMenu, onModels = { onPage(AppPage.Models) },
                onAskInChat = { prompt -> llmViewModel.createConversation(); llmViewModel.updateDraft(prompt); viewModel.setDomain(AppDomain.Conversation); onPage(AppPage.Workspace) },
                onImportToKnowledgeBase = { uri -> kbViewModel.importDocument(uri) }, onSwitchMode = onSwitchMode)
            AppDomain.CompanionRoom -> CompanionRoomScreen(llmViewModel = llmViewModel, speechViewModel = speechViewModel, transcribeViewModel = transcribeViewModel, onMenu = onMenu,
                onSwitchMode = onSwitchMode, onModels = { onPage(AppPage.Models) })
        }
        AppPage.KnowledgeBase -> KnowledgeBasePage(kbViewModel = kbViewModel, onMenu = onMenu,
            onUseInChat = { base -> llmViewModel.selectKnowledgeBase(base.id, base.name); viewModel.setDomain(AppDomain.Conversation); onPage(AppPage.Workspace) }, onOpenModels = { onPage(AppPage.Models) })
        AppPage.Library -> LibraryScreen(state, viewModel, speechViewModel, onMenu, onPreview, onOpenWorkspace = { domain -> viewModel.setDomain(domain); onPage(AppPage.Workspace) })
        AppPage.Models -> ModelsPage(
            state = state,
            viewModel = viewModel,
            llmViewModel = llmViewModel,
            decisionViewModel = decisionViewModel,
            hubViewModel = hubViewModel,
            speechViewModel = speechViewModel,
            transcribeViewModel = transcribeViewModel,
            ocrViewModel = ocrViewModel,
            imageEnhanceViewModel = imageEnhanceViewModel,
            onMenu = onMenu,
            onUseHubModel = { model ->
                when (model.type) {
                    HubModelType.GgufChat, HubModelType.MnnChat -> { llmViewModel.selectModel(model.id); viewModel.setDomain(AppDomain.Conversation); onPage(AppPage.Workspace) }
                    HubModelType.DecisionGguf -> { decisionViewModel.selectModel(model.id); viewModel.setDomain(AppDomain.Decision); onPage(AppPage.Workspace) }
                    HubModelType.SdImage -> { viewModel.selectCustomImageModel(model.id); viewModel.setDomain(AppDomain.ImageStudio); onPage(AppPage.Workspace) }
                    HubModelType.VideoWan -> { viewModel.selectVideoModel(model.id); viewModel.setDomain(AppDomain.VideoStudio); onPage(AppPage.Workspace) }
                    HubModelType.MusicAudio -> { viewModel.selectMusicModel(model.id); viewModel.setDomain(AppDomain.MusicStudio); onPage(AppPage.Workspace) }
                    HubModelType.SpeechTts -> { speechViewModel.selectModel(model.id); viewModel.setDomain(AppDomain.VoiceStudio); onPage(AppPage.Workspace) }
                    HubModelType.SpeechAsr -> { transcribeViewModel.selectModel(model.id); viewModel.setDomain(AppDomain.TranscribeStudio); onPage(AppPage.Workspace) }
                    HubModelType.SpeechS2S -> { viewModel.setDomain(AppDomain.Conversation); onPage(AppPage.Workspace) }
                    HubModelType.DocumentOcr -> { ocrViewModel.selectModel(model.id); viewModel.setDomain(AppDomain.OcrStudio); onPage(AppPage.Workspace) }
                    HubModelType.ImageUpscaler, HubModelType.ImageMatting -> { viewModel.setDomain(AppDomain.ImageStudio); onPage(AppPage.Workspace) }
                    HubModelType.Embedding -> { kbViewModel.selectEmbeddingModel(model.id); onPage(AppPage.KnowledgeBase) }
                }
            }
        )
        AppPage.Settings -> SettingsPage(state, viewModel, llmViewModel, decisionViewModel, hubViewModel, speechViewModel, onMenu, onOpenGuide = onOpenGuide); AppPage.About -> AboutPage(onMenu)
    }
}

/** Full-screen image viewer with the follow-up actions a finished image supports. */
@Composable private fun ImagePreviewDialog(path: String, viewModel: QwenViewModel, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current; val shareTitle = tr(R.string.image_share_title)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) { Icon(Icons.Outlined.Close, tr(R.string.common_close_preview), tint = androidx.compose.ui.graphics.Color.White) }
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                OmniAsyncImage(path, null, Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)), maxDimension = 2048)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onDismiss(); viewModel.editImage(path) }) { Text(tr(R.string.common_continue_edit), color = androidx.compose.ui.graphics.Color.White) }
                TextButton(onClick = { onDismiss(); viewModel.useImageAsVideoFirstFrame(path) }) { Text(tr(R.string.common_make_video), color = androidx.compose.ui.graphics.Color.White) }
                TextButton(onClick = {
                    runCatching { shareMediaFile(context, java.io.File(path), "image/png", shareTitle) }
                }) { Text(tr(R.string.common_share), color = androidx.compose.ui.graphics.Color.White) }
            }
        }
    }
}
