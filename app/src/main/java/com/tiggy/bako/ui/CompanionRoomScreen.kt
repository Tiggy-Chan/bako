package com.tiggy.bako.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.LocalCafe
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.TranscribeViewModel
import com.tiggy.bako.data.LlmMessageStatus
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.pets.PetBitmapCache
import com.tiggy.bako.pets.PetPack
import com.tiggy.bako.pets.PetRepository
import com.tiggy.bako.pets.room.CompanionInteractionEngine
import com.tiggy.bako.pets.room.CompanionMemoryItem
import com.tiggy.bako.pets.room.CompanionReactionKind
import com.tiggy.bako.pets.room.CompanionRoomStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class RoomDrawerMode { Collapsed, Half, Full }

/**
 * Full-page "Companion Room (伙伴小屋)" interactive stage:
 * - High-res transparent character portrait (Bako-chan or any installed AI-girl / user pack)
 * - Zero-token touch reactions (headpat / face poke / body tap / 3-tap dizzy) + accelerometer shake
 * - Quiet corner props, local affinity leveling, and editable "她记得的事" memory sheet
 * - Inline bottom chat bar + expandable half/full transcript drawer connected to Local/Agent/Remote Bako
 * - Auto local Ming-3 TTS read-aloud with immediate interrupt on typing or microphone recording
 */
@Composable
fun CompanionRoomScreen(
    llmViewModel: LlmViewModel,
    speechViewModel: SpeechViewModel,
    transcribeViewModel: TranscribeViewModel,
    onMenu: (() -> Unit)?,
    onSwitchMode: () -> Unit,
    onModels: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val petState by PetRepository.state.collectAsStateWithLifecycle()
    val roomProfiles by CompanionRoomStore.profiles.collectAsStateWithLifecycle()
    val llmState by llmViewModel.state.collectAsStateWithLifecycle()
    val speechState by speechViewModel.state.collectAsStateWithLifecycle()
    val asrState by transcribeViewModel.state.collectAsStateWithLifecycle()
    val computeState by ComputeTargetManager.state.collectAsStateWithLifecycle()
    val openComputeSheet = LocalOpenComputeTargetSheet.current

    val activePet = petState.activePet
    val petId = activePet?.id ?: "bako-chan"
    val profile = roomProfiles[petId] ?: CompanionRoomStore.profileFor(petId)
    val affinity = profile.affinityLevel()
    val autoSpeak = petState.settings.autoSpeakInRoom

    LaunchedEffect(Unit) {
        CompanionRoomStore.ensureInitialized(context)
        PetRepository.ensureInitialized(context)
    }

    var portraitBitmap by remember(petId) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(activePet?.id) {
        portraitBitmap = activePet?.let { PetBitmapCache.loadPortraitImage(context, it, maxSidePx = 1152) }
    }

    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    val interactionEngine = remember(petId) { CompanionInteractionEngine() }
    val scaleAnim = remember { Animatable(1f) }
    val rotAnim = remember { Animatable(0f) }
    val offsetYAnim = remember { Animatable(0f) }

    var stageDialogue by remember(petId) {
        mutableStateOf(activePet?.quotes?.idle?.firstOrNull() ?: "欢迎来到伙伴小屋。")
    }
    var drawerMode by remember { mutableStateOf(RoomDrawerMode.Collapsed) }
    var showPicker by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showMemories by remember { mutableStateOf(false) }
    var portraitSize by remember { mutableStateOf(IntSize.Zero) }
    var lastSpokenMessageId by remember { mutableStateOf<String?>(null) }
    var dictatingBusy by remember { mutableStateOf(false) }

    fun interruptSpeechImmediately() {
        if (speechState.running) speechViewModel.cancelSynthesis()
        if (speechState.isPlaying) speechViewModel.stopPlayback()
    }

    fun triggerReaction(kind: CompanionReactionKind, pet: PetPack) {
        val quote = when (kind) {
            CompanionReactionKind.Headpat -> pet.quotes.pick(pet.quotes.tapHead, "摸头充电完成。")
            CompanionReactionKind.FacePoke -> pet.quotes.pick(pet.quotes.tapFace, "别戳脸啦～")
            CompanionReactionKind.BodyTap -> pet.quotes.pick(pet.quotes.tapBody, "有什么想聊的直接告诉我吧。")
            CompanionReactionKind.Dizzy -> pet.quotes.pick(pet.quotes.dizzy, "呜哇……转晕了，等我缓两秒……")
            CompanionReactionKind.Shake -> pet.quotes.pick(pet.quotes.shake, "好晃呀，稳住手机！")
            CompanionReactionKind.PropTea -> "谢谢你的热茶，感觉暖洋洋的。"
            CompanionReactionKind.PropCube -> {
                val peer = computeState.activeRemotePeer
                if (peer != null) "当前正连接远端算力：${peer.deviceName}。" else "本机本地算力安静待命中。"
            }
        }
        stageDialogue = quote
        val gain = when (kind) {
            CompanionReactionKind.Headpat, CompanionReactionKind.PropTea -> 2
            CompanionReactionKind.FacePoke, CompanionReactionKind.BodyTap, CompanionReactionKind.PropCube -> 1
            CompanionReactionKind.Dizzy, CompanionReactionKind.Shake -> 0
        }
        if (gain > 0) CompanionRoomStore.addAffinity(context, pet.id, gain)

        if (!reducedMotion) {
            scope.launch {
                when (kind) {
                    CompanionReactionKind.Headpat -> {
                        offsetYAnim.snapTo(8f)
                        offsetYAnim.animateTo(0f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium))
                    }
                    CompanionReactionKind.FacePoke, CompanionReactionKind.BodyTap,
                    CompanionReactionKind.PropTea, CompanionReactionKind.PropCube -> {
                        scaleAnim.snapTo(0.95f)
                        scaleAnim.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium))
                    }
                    CompanionReactionKind.Dizzy -> {
                        for (angle in listOf(-6f, 6f, -4f, 4f, 0f)) {
                            rotAnim.animateTo(angle, spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow))
                        }
                    }
                    CompanionReactionKind.Shake -> {
                        for (angle in listOf(5f, -5f, 2.5f, 0f)) {
                            rotAnim.animateTo(angle, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium))
                        }
                    }
                }
            }
        }
    }

    // Accelerometer shake detection (strictly skipped when system Reduced Motion is enabled)
    DisposableEffect(activePet?.id, reducedMotion) {
        if (reducedMotion || activePet == null) {
            onDispose { }
        } else {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.values.size < 3) return
                    if (interactionEngine.onAccelerometerSample(event.values[0], event.values[1], event.values[2])) {
                        triggerReaction(CompanionReactionKind.Shake, activePet)
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            if (sm != null && accel != null) {
                sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
            }
            onDispose { sm?.unregisterListener(listener) }
        }
    }

    // Sync live chat replies to stage dialogue & auto local Ming-3 TTS read-aloud
    val messages = llmState.conversation?.messages.orEmpty()
    val latestAssistant = messages.lastOrNull { it.role == "assistant" }
    LaunchedEffect(latestAssistant?.id, latestAssistant?.content, latestAssistant?.status, llmState.phase, autoSpeak) {
        if (latestAssistant != null && latestAssistant.content.isNotBlank()) {
            stageDialogue = latestAssistant.content.trim().take(260)
            if (autoSpeak &&
                llmState.phase == LlmPhase.Idle &&
                latestAssistant.status == LlmMessageStatus.Complete &&
                latestAssistant.id != lastSpokenMessageId
            ) {
                lastSpokenMessageId = latestAssistant.id
                val binding = petState.effectiveVoiceBinding(activePet)
                speechViewModel.speakWithPetVoice(
                    messageId = latestAssistant.id,
                    markdownContent = latestAssistant.content,
                    voiceId = binding.voiceId,
                    emotion = binding.emotion,
                    voiceProfileId = binding.voiceProfileId
                )
            }
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            interruptSpeechImmediately()
            transcribeViewModel.startRecording()
        } else {
            Toast.makeText(context, trStaticMicDenied(), Toast.LENGTH_SHORT).show()
        }
    }

    fun toggleRoomVoiceInput() {
        interruptSpeechImmediately()
        if (asrState.isRecording) {
            scope.launch {
                val stopped = transcribeViewModel.recorder.stop()
                val wav = stopped?.first ?: return@launch
                dictatingBusy = true
                val res = transcribeViewModel.transcribeAudioDirect(wav)
                wav.delete()
                dictatingBusy = false
                res.onSuccess { text ->
                    val clean = text.trim()
                    if (clean.isNotEmpty()) {
                        llmViewModel.updateDraft(clean)
                    }
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "转写失败，请检查语音转写模型或远端设备", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                transcribeViewModel.startRecording()
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(OmniColors.Background)
            .imePadding()
            .navigationBarsPadding()
    ) {
        WorkspaceTopBar(
            title = activePet?.name ?: tr(R.string.nav_companion_room),
            subtitle = "${affinity.titleZh} Lv.${affinity.level} · ${affinity.currentPoints}/${affinity.nextThreshold}",
            onMenu = onMenu,
            onTitleClick = onSwitchMode,
            titleDropdownCue = true,
            actions = {
                IconButton(
                    onClick = {
                        val next = !autoSpeak
                        if (!next) interruptSpeechImmediately()
                        PetRepository.updateSettings(context) { it.copy(autoSpeakInRoom = next) }
                    }
                ) {
                    Icon(
                        if (autoSpeak) Icons.AutoMirrored.Outlined.VolumeUp else Icons.AutoMirrored.Outlined.VolumeOff,
                        contentDescription = tr(R.string.room_auto_tts_toggle),
                        tint = if (autoSpeak) OmniColors.Accent else OmniColors.Muted,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = { showMemories = true }) {
                    Icon(Icons.Outlined.BookmarkBorder, tr(R.string.room_memories_title), tint = OmniColors.Muted, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = { showPicker = true }) {
                    Icon(Icons.Outlined.Face, tr(R.string.pet_menu_switch), tint = OmniColors.Muted, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Outlined.Tune, tr(R.string.pet_menu_settings), tint = OmniColors.Muted, modifier = Modifier.size(20.dp))
                }
            }
        )

        // Stage + Expandable Transcript Drawer
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // 1. Portrait Stage (visible in Collapsed and Half modes)
            if (drawerMode != RoomDrawerMode.Full) {
                val stageHeightFraction = if (drawerMode == RoomDrawerMode.Half) 0.48f else 1f
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(stageHeightFraction)
                        .align(Alignment.TopCenter),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    // Subtle matte floor plane
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(110.dp)
                            .align(Alignment.BottomCenter)
                            .background(OmniColors.Surface.copy(alpha = 0.65f))
                    )

                    // Interactive Full-Body Portrait
                    val bmp = portraitBitmap
                    if (bmp != null && activePet != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = activePet.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxHeight(0.92f)
                                .padding(top = 8.dp, bottom = 12.dp)
                                .onSizeChanged { portraitSize = it }
                                .graphicsLayer {
                                    scaleX = scaleAnim.value
                                    scaleY = scaleAnim.value
                                    rotationZ = rotAnim.value
                                    translationY = offsetYAnim.value
                                }
                                .pointerInput(activePet.id, portraitSize) {
                                    detectTapGestures { offset ->
                                        val normY = if (portraitSize.height > 0) offset.y / portraitSize.height.toFloat() else 0.5f
                                        triggerReaction(interactionEngine.onPortraitTap(normY), activePet)
                                    }
                                }
                        )
                    }

                    // Quiet Corner Props (left & right bottom corners)
                    if (activePet != null && drawerMode == RoomDrawerMode.Collapsed) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 12.dp, top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RoomPropChip(
                                icon = Icons.Outlined.LocalCafe,
                                label = tr(R.string.room_prop_tea),
                                onClick = { triggerReaction(CompanionReactionKind.PropTea, activePet) }
                            )
                            RoomPropChip(
                                icon = Icons.Outlined.BookmarkBorder,
                                label = "${tr(R.string.room_memories_short)} (${profile.memories.size})",
                                onClick = { showMemories = true }
                            )
                        }
                        if (openComputeSheet != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(end = 12.dp, top = 12.dp)
                            ) {
                                RoomPropChip(
                                    icon = Icons.Outlined.Devices,
                                    label = computeState.activeRemotePeer?.deviceName?.take(10) ?: tr(R.string.peer_sidebar_local),
                                    onClick = {
                                        triggerReaction(CompanionReactionKind.PropCube, activePet)
                                        openComputeSheet()
                                    }
                                )
                            }
                        }
                    }

                    // Quiet speech card over lower stage
                    if (drawerMode == RoomDrawerMode.Collapsed) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = OmniColors.Raised.copy(alpha = 0.94f),
                            border = BorderStroke(0.5.dp, OmniColors.Line),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .fillMaxWidth()
                                .widthIn(max = 520.dp)
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        activePet?.name ?: "Bako 娘",
                                        color = OmniColors.Accent,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (llmState.busy) {
                                        Text("回应中…", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                    } else if (speechState.isPlaying) {
                                        TextButton(
                                            onClick = { interruptSpeechImmediately() },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                        ) {
                                            Text("停止播报", style = MaterialTheme.typography.labelSmall, color = OmniColors.Muted)
                                        }
                                    }
                                }
                                Text(
                                    text = stageDialogue,
                                    color = OmniColors.Ink,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // 2. Expandable Half / Full Transcript Drawer
            if (drawerMode != RoomDrawerMode.Collapsed) {
                val drawerFraction = if (drawerMode == RoomDrawerMode.Full) 1f else 0.54f
                Surface(
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(drawerFraction)
                        .align(Alignment.BottomCenter)
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                tr(R.string.room_transcript_title, messages.size),
                                color = OmniColors.Ink,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                IconButton(
                                    onClick = {
                                        drawerMode = if (drawerMode == RoomDrawerMode.Full) RoomDrawerMode.Half else RoomDrawerMode.Full
                                    },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        if (drawerMode == RoomDrawerMode.Full) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                                        null,
                                        tint = OmniColors.Muted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = { drawerMode = RoomDrawerMode.Collapsed },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Outlined.Close, null, tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                        if (messages.isEmpty()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(tr(R.string.room_transcript_empty), color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                contentPadding = PaddingValues(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(messages, key = { it.id }) { msg ->
                                    val isUser = msg.role == "user"
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (isUser) OmniColors.Selected else OmniColors.Raised,
                                            border = BorderStroke(0.5.dp, OmniColors.Line),
                                            modifier = Modifier.widthIn(max = 320.dp)
                                        ) {
                                            Text(
                                                msg.content.ifBlank { if (msg.status == LlmMessageStatus.Streaming) "…" else "" },
                                                color = OmniColors.Ink,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Compact Transcript Pull-Up Handle + Lightweight Bottom Chat Bar
        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
        Surface(color = OmniColors.Surface, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(
                        onClick = {
                            drawerMode = when (drawerMode) {
                                RoomDrawerMode.Collapsed -> RoomDrawerMode.Half
                                RoomDrawerMode.Half -> RoomDrawerMode.Full
                                RoomDrawerMode.Full -> RoomDrawerMode.Collapsed
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Icon(
                            if (drawerMode == RoomDrawerMode.Collapsed) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            when (drawerMode) {
                                RoomDrawerMode.Collapsed -> tr(R.string.room_open_drawer, messages.size)
                                RoomDrawerMode.Half -> tr(R.string.room_expand_full)
                                RoomDrawerMode.Full -> tr(R.string.room_collapse_drawer)
                            },
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    if (!llmState.modelReady) {
                        TextButton(onClick = onModels, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text(tr(R.string.common_open_models), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OmniTextField(
                        value = llmState.draft,
                        onValueChange = { text ->
                            // Typing IMMEDIATELY interrupts auto TTS playback
                            interruptSpeechImmediately()
                            llmViewModel.updateDraft(text)
                        },
                        label = "",
                        placeholder = tr(R.string.room_input_placeholder, activePet?.name ?: "Bako 娘"),
                        maxLines = 3,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { toggleRoomVoiceInput() },
                        enabled = !dictatingBusy && !llmState.busy,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(if (asrState.isRecording) OmniColors.Danger.copy(alpha = 0.16f) else OmniColors.Field)
                    ) {
                        Icon(
                            if (asrState.isRecording) Icons.Outlined.Stop else Icons.Outlined.Mic,
                            contentDescription = tr(R.string.nav_transcribe),
                            tint = if (asrState.isRecording) OmniColors.Danger else OmniColors.Muted,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            if (llmState.busy) {
                                llmViewModel.cancel()
                            } else {
                                interruptSpeechImmediately()
                                CompanionRoomStore.addAffinity(context, petId, 2)
                                llmViewModel.send()
                            }
                        },
                        enabled = llmState.busy || llmState.draft.isNotBlank(),
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                if (llmState.busy || llmState.draft.isNotBlank()) OmniColors.Accent else OmniColors.Field
                            )
                    ) {
                        Icon(
                            if (llmState.busy) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.Send,
                            contentDescription = tr(R.string.common_send),
                            tint = if (llmState.busy || llmState.draft.isNotBlank()) OmniColors.OnAccent else OmniColors.Dim,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }

    if (showPicker) {
        PetPickerSheet(
            onDismiss = { showPicker = false },
            onOpenSettings = { showSettings = true }
        )
    }

    if (showSettings) {
        PetSettingsSheet(
            speechViewModel = speechViewModel,
            onDismiss = { showSettings = false },
            onOpenPicker = { showPicker = true }
        )
    }

    if (showMemories) {
        CompanionMemoriesSheet(
            petName = activePet?.name ?: "Bako 娘",
            memories = profile.memories,
            onAdd = { text -> CompanionRoomStore.addMemory(context, petId, text) },
            onEdit = { id, text -> CompanionRoomStore.updateMemory(context, petId, id, text) },
            onDelete = { id -> CompanionRoomStore.deleteMemory(context, petId, id) },
            onDismiss = { showMemories = false }
        )
    }
}

@Composable
private fun RoomPropChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = OmniColors.Raised.copy(alpha = 0.9f),
        border = BorderStroke(0.5.dp, OmniColors.Line)
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(icon, null, tint = OmniColors.Muted, modifier = Modifier.size(14.dp))
            Text(label, color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
private fun CompanionMemoriesSheet(
    petName: String,
    memories: List<CompanionMemoryItem>,
    onAdd: (String) -> Unit,
    onEdit: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember { mutableStateOf("") }
    var editingItem by remember { mutableStateOf<CompanionMemoryItem?>(null) }
    var editText by remember { mutableStateOf("") }

    OmniSheet(onDismiss = onDismiss, title = tr(R.string.room_memories_sheet_title, petName)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                tr(R.string.room_memories_desc),
                color = OmniColors.Muted,
                style = MaterialTheme.typography.bodySmall
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmniTextField(
                    value = draft,
                    onValueChange = { draft = it.take(240) },
                    label = "",
                    placeholder = "例如：我习惯用 Kotlin 写 Android，偏好简洁回答",
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        if (draft.isNotBlank()) {
                            onAdd(draft)
                            draft = ""
                        }
                    },
                    enabled = draft.isNotBlank()
                ) {
                    Text(tr(R.string.agent_add_provider))
                }
            }
            if (memories.isEmpty()) {
                Text(tr(R.string.room_memories_empty), color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f, fill = false).heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(memories, key = { it.id }) { item ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = OmniColors.Field,
                            border = BorderStroke(0.5.dp, OmniColors.Line),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    item.text,
                                    color = OmniColors.Ink,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        editingItem = item
                                        editText = item.text
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(Icons.Outlined.Edit, null, tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                                }
                                IconButton(
                                    onClick = { onDelete(item.id) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(Icons.Outlined.DeleteOutline, null, tint = OmniColors.Dim, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { editingItem = null },
            containerColor = OmniColors.Raised,
            title = { Text(tr(R.string.room_memory_edit_title), color = OmniColors.Ink) },
            text = {
                OmniTextField(
                    value = editText,
                    onValueChange = { editText = it.take(240) },
                    label = tr(R.string.room_memory_edit_title),
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onEdit(item.id, editText)
                        editingItem = null
                    },
                    enabled = editText.isNotBlank()
                ) {
                    Text(tr(R.string.common_apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { editingItem = null }) {
                    Text(tr(R.string.common_cancel))
                }
            }
        )
    }
}

private fun trStaticMicDenied(): String = "请授予麦克风权限以使用离线语音输入"
