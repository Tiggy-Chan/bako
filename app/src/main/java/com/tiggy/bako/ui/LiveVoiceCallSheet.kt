package com.tiggy.bako.ui

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.TranscribeViewModel
import com.tiggy.bako.engine.AudioRecorderHelper
import com.tiggy.bako.voice.OrtVoiceTurnDetector
import com.tiggy.bako.voice.TurnEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private enum class LiveCallBackendMode { Cascaded, NativeS2s }

private data class LiveVoiceTurn(
    val id: String,
    val role: String,
    val text: String
)

/**
 * Calm iOS-style Offline Live Voice Call sheet launched directly from the Chat top bar.
 * Powered by ONNX Runtime Silero VAD v6.2 (MIT) + Smart-Turn v3.2 (BSD-2-Clause) for hands-free
 * noise-resistant turn detection & barge-in, with manual tap-to-stop fallback.
 */
@Composable
fun LiveVoiceCallSheet(
    llmViewModel: LlmViewModel,
    transcribeViewModel: TranscribeViewModel,
    speechViewModel: SpeechViewModel,
    onDismiss: () -> Unit,
    onModels: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val asrState by transcribeViewModel.state.collectAsStateWithLifecycle()
    val speechState by speechViewModel.state.collectAsStateWithLifecycle()

    val hasNativeS2s = asrState.activeS2sModel?.ready == true
    var mode by remember { mutableStateOf(if (hasNativeS2s) LiveCallBackendMode.NativeS2s else LiveCallBackendMode.Cascaded) }
    var handsFreeAutoTurn by remember { mutableStateOf(true) }
    var stageText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var vadLabel by remember { mutableStateOf("初始化语音端点检测…") }
    var liveVadProb by remember { mutableFloatStateOf(0f) }
    val turns = remember { mutableStateListOf<LiveVoiceTurn>() }

    val mediaPlayerRef = remember { mutableStateOf<MediaPlayer?>(null) }
    val detectorRef = remember { mutableStateOf<OrtVoiceTurnDetector?>(null) }
    val autoTurnPendingRef = remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val det = withContext(Dispatchers.IO) { OrtVoiceTurnDetector.create(context) }
        detectorRef.value = det
        vadLabel = when {
            det.usingNeuralVad && det.usingSmartTurn -> "Silero VAD v6.2 · Smart-Turn v3.2（防误触/防抢话）"
            det.usingNeuralVad -> "Silero VAD v6.2（本地神经端点检测）"
            else -> "自适应能量 VAD"
        }
    }

    LaunchedEffect(speechState.isPlaying) {
        detectorRef.value?.setAssistantSpeaking(speechState.isPlaying || (mediaPlayerRef.value?.isPlaying == true))
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                mediaPlayerRef.value?.stop()
                mediaPlayerRef.value?.release()
                mediaPlayerRef.value = null
            }
            transcribeViewModel.cancelRecording()
            runCatching { detectorRef.value?.close() }
            detectorRef.value = null
        }
    }

    fun stopAllPlayback() {
        runCatching {
            mediaPlayerRef.value?.let { if (it.isPlaying) it.stop() }
        }
        speechViewModel.stopPlayback()
        detectorRef.value?.setAssistantSpeaking(false)
    }

    fun playWavReply(file: File, onFinished: () -> Unit = {}) {
        runCatching {
            mediaPlayerRef.value?.release()
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stageText = ""
                    detectorRef.value?.setAssistantSpeaking(false)
                    onFinished()
                }
                prepare()
                start()
            }
            mediaPlayerRef.value = mp
            detectorRef.value?.setAssistantSpeaking(true)
        }
    }

    lateinit var startTurnRecording: () -> Unit

    fun processRecordedWav(wavFile: File, resumeHandsFree: Boolean) {
        scope.launch {
            busy = true
            errorMsg = null
            try {
                if (mode == LiveCallBackendMode.NativeS2s) {
                    stageText = "端到端语音理解与生成中…"
                    val res = transcribeViewModel.runNativeS2sDirect(wavFile) { stage -> stageText = stage }
                    res.onSuccess { turn ->
                        turns += LiveVoiceTurn("u-${System.currentTimeMillis()}", "user", "（语音提问）")
                        if (turn.replyText.isNotBlank()) {
                            turns += LiveVoiceTurn("a-${System.currentTimeMillis()}", "assistant", turn.replyText)
                        }
                        stageText = "正在播放回复…"
                        playWavReply(turn.replyWavFile) {
                            if (resumeHandsFree && handsFreeAutoTurn) startTurnRecording()
                        }
                    }.onFailure { err ->
                        errorMsg = err.message ?: "端到端语音回复失败"
                        stageText = ""
                    }
                } else {
                    stageText = "正在离线转写语音…"
                    val asrRes = transcribeViewModel.transcribeAudioDirect(wavFile)
                    val userText = asrRes.getOrElse { err ->
                        errorMsg = err.message ?: "离线转写失败"
                        stageText = ""
                        return@launch
                    }.trim()
                    if (userText.isEmpty() || userText.startsWith("（未检测到")) {
                        errorMsg = "未识别到清晰语音，请再说一次"
                        stageText = ""
                        return@launch
                    }
                    turns += LiveVoiceTurn("u-${System.currentTimeMillis()}", "user", userText)

                    stageText = "正在本地思考回复…"
                    val beforeCount = llmViewModel.state.value.conversation?.messages?.size ?: 0
                    llmViewModel.updateDraft(userText)
                    llmViewModel.send()
                    llmViewModel.state.first { s ->
                        s.phase != com.tiggy.bako.LlmPhase.Generating &&
                            s.phase != com.tiggy.bako.LlmPhase.Loading &&
                            (s.conversation?.messages?.size ?: 0) > beforeCount
                    }
                    val replyMsg = llmViewModel.state.value.conversation?.messages
                        ?.lastOrNull { it.role == "assistant" }
                    val replyText = replyMsg?.content?.trim().orEmpty()
                    if (replyText.isBlank()) {
                        errorMsg = llmViewModel.state.value.alert ?: "对话模型未返回回复"
                        stageText = ""
                        return@launch
                    }
                    turns += LiveVoiceTurn("a-${System.currentTimeMillis()}", "assistant", replyText)

                    if (speechViewModel.missingComponents().isEmpty()) {
                        stageText = "正在离线合成语音回复…"
                        speechViewModel.speakChatMessage(replyMsg?.id ?: "live-${System.currentTimeMillis()}", replyText)
                    } else {
                        stageText = "已完成回复（下载语音模型可自动播报）"
                    }
                }
            } finally {
                busy = false
                autoTurnPendingRef.value = false
                wavFile.delete()
            }
        }
    }

    fun handleAutoTurnCompleted() {
        if (autoTurnPendingRef.value || busy) return
        autoTurnPendingRef.value = true
        scope.launch {
            val det = detectorRef.value
            val pcm = det?.snapshotUtterancePcm()
            val captured = transcribeViewModel.recorder.stop()
            if (pcm != null && pcm.size >= 4_000) {
                captured?.first?.delete()
                val utteranceWav = withContext(Dispatchers.IO) {
                    AudioRecorderHelper.writePcmFloatToMono16kWav(pcm, transcribeViewModel.newTempVoiceWavFile())
                }
                det.reset()
                processRecordedWav(utteranceWav, resumeHandsFree = true)
            } else if (captured != null) {
                det?.reset()
                processRecordedWav(captured.first, resumeHandsFree = true)
            } else {
                autoTurnPendingRef.value = false
            }
        }
    }

    val micDeniedMsg = tr(R.string.asr_mic_permission_denied)
    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startTurnRecording()
        } else {
            Toast.makeText(context, micDeniedMsg, Toast.LENGTH_SHORT).show()
        }
    }

    startTurnRecording = {
        errorMsg = null
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            stopAllPlayback()
            val det = detectorRef.value
            if (handsFreeAutoTurn && det != null) {
                autoTurnPendingRef.value = false
                det.startListening(assistantSpeaking = false)
                stageText = "等待说话…"
                val floatChunk = FloatArray(512)
                transcribeViewModel.startVoiceCallRecording { shortBuf, read ->
                    if (!handsFreeAutoTurn || autoTurnPendingRef.value) return@startVoiceCallRecording
                    if (read == 512) {
                        for (i in 0 until 512) floatChunk[i] = shortBuf[i] / 32768f
                        val evt = det.processChunk(floatChunk)
                        val prob = det.telemetry.vadProb
                        scope.launch {
                            liveVadProb = prob
                            when (evt) {
                                TurnEvent.SpeechStarted -> stageText = "检测到说话，正在聆听…"
                                TurnEvent.BargeIn -> {
                                    stopAllPlayback()
                                    stageText = "已打断播报，正在聆听…"
                                }
                                TurnEvent.TurnCompleted -> {
                                    stageText = "检测到说完，准备回复…"
                                    handleAutoTurnCompleted()
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            } else {
                transcribeViewModel.startRecording()
            }
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun stopAndRespondManual() {
        if (autoTurnPendingRef.value || busy) return
        autoTurnPendingRef.value = true
        scope.launch {
            val captured = transcribeViewModel.recorder.stop()
            detectorRef.value?.reset()
            if (captured == null) {
                autoTurnPendingRef.value = false
                errorMsg = "未录到有效语音，请再试一次"
                return@launch
            }
            processRecordedWav(captured.first, resumeHandsFree = false)
        }
    }

    OmniSheet(tr(R.string.live_call_title), onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val cascadedSelected = mode == LiveCallBackendMode.Cascaded
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (cascadedSelected) OmniColors.AccentSoft else OmniColors.Field,
                    border = BorderStroke(0.6.dp, if (cascadedSelected) OmniColors.Accent else OmniColors.Line),
                    modifier = Modifier.clickable(enabled = !busy && !asrState.isRecording) { mode = LiveCallBackendMode.Cascaded }
                ) {
                    Text(
                        tr(R.string.live_call_mode_cascaded),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (cascadedSelected) OmniColors.Accent else OmniColors.Ink,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
                val s2sSelected = mode == LiveCallBackendMode.NativeS2s
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (s2sSelected) OmniColors.AccentSoft else OmniColors.Field,
                    border = BorderStroke(0.6.dp, if (s2sSelected) OmniColors.Accent else OmniColors.Line),
                    modifier = Modifier.clickable(enabled = !busy && !asrState.isRecording) { mode = LiveCallBackendMode.NativeS2s }
                ) {
                    Text(
                        if (hasNativeS2s) tr(R.string.live_call_mode_s2s) else "${tr(R.string.live_call_mode_s2s)} (未下载)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (s2sSelected) OmniColors.Accent else OmniColors.Muted,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            // Hands-free Silero VAD + Smart-Turn toggle
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OmniColors.Field,
                border = BorderStroke(0.5.dp, OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("智能断句自动轮转", style = MaterialTheme.typography.labelMedium, color = OmniColors.Ink)
                        Text(vadLabel, style = MaterialTheme.typography.labelSmall, color = OmniColors.Dim)
                    }
                    Switch(
                        checked = handsFreeAutoTurn,
                        onCheckedChange = { if (!asrState.isRecording && !busy) handsFreeAutoTurn = it },
                        enabled = !asrState.isRecording && !busy
                    )
                }
            }

            // Real-time amplitude ring (scales with actual microphone RMS or VAD speech probability)
            val visualLevel = if (asrState.isRecording) maxOf(asrState.micAmplitude, liveVadProb * 0.75f) else 0f
            val ringDp = (76f + visualLevel * 28f).dp
            Box(
                modifier = Modifier.size(112.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(ringDp)
                        .clip(CircleShape)
                        .background(
                            if (asrState.isRecording) OmniColors.Danger.copy(alpha = 0.14f)
                            else OmniColors.AccentSoft
                        )
                        .border(
                            1.dp,
                            if (asrState.isRecording) OmniColors.Danger else OmniColors.Accent,
                            CircleShape
                        )
                )
                Icon(
                    imageVector = if (asrState.isRecording) Icons.Outlined.Stop else Icons.Outlined.Mic,
                    contentDescription = null,
                    tint = if (asrState.isRecording) OmniColors.Danger else OmniColors.Accent,
                    modifier = Modifier.size(30.dp)
                )
            }

            val statusLine = when {
                asrState.isRecording && stageText.isNotBlank() -> String.format(
                    Locale.US,
                    "%s · %02d:%02d",
                    stageText,
                    asrState.recordingSec / 60,
                    asrState.recordingSec % 60
                )
                asrState.isRecording -> String.format(
                    Locale.US,
                    "%s · %02d:%02d",
                    tr(R.string.live_call_listening),
                    asrState.recordingSec / 60,
                    asrState.recordingSec % 60
                )
                busy -> stageText.ifBlank { tr(R.string.live_call_processing) }
                speechState.running -> tr(R.string.live_call_synthesizing)
                speechState.isPlaying -> tr(R.string.live_call_speaking)
                else -> stageText.ifBlank { tr(R.string.live_call_idle_hint) }
            }
            Text(statusLine, style = MaterialTheme.typography.bodyMedium, color = OmniColors.Ink, textAlign = TextAlign.Center)

            errorMsg?.let { err ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(err, style = MaterialTheme.typography.bodySmall, color = OmniColors.Danger, textAlign = TextAlign.Center)
                    if (err.contains("模型")) {
                        Text(
                            tr(R.string.common_open_models),
                            style = MaterialTheme.typography.labelMedium,
                            color = OmniColors.Accent,
                            modifier = Modifier.clickable {
                                onDismiss()
                                onModels()
                            }
                        )
                    }
                }
            }

            if (turns.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(OmniColors.Field)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(turns, key = { it.id }) { turn ->
                        Text(
                            text = "${if (turn.role == "user") "我：" else "助手："}${turn.text}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (turn.role == "user") OmniColors.Muted else OmniColors.Ink
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = { if (asrState.isRecording) stopAndRespondManual() else startTurnRecording() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (asrState.isRecording) OmniColors.Danger else OmniColors.Accent,
                        contentColor = OmniColors.OnAccent
                    )
                ) {
                    Icon(if (asrState.isRecording) Icons.Outlined.Stop else Icons.Outlined.Mic, null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (asrState.isRecording) tr(R.string.live_call_finish_turn) else tr(R.string.live_call_tap_speak))
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Field, contentColor = OmniColors.Ink),
                    contentPadding = PaddingValues(horizontal = 16.dp)
                ) {
                    Icon(Icons.Outlined.CallEnd, tr(R.string.live_call_end), tint = OmniColors.Danger, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}
