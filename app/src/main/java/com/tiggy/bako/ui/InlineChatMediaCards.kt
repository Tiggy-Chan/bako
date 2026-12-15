package com.tiggy.bako.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.widget.Toast
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tiggy.bako.agent.AgentArtifact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Rich inline image card inside Chat replies with aspect-safe preview, full-screen zoom, and 1-tap share.
 */
@Composable
internal fun ChatInlineImageCard(
    artifact: AgentArtifact,
    onPreviewImage: (String) -> Unit
) {
    val context = LocalContext.current
    val bmp by produceState<Bitmap?>(initialValue = null, artifact.filePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val f = File(artifact.filePath)
                if (!f.isFile) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 1024 && bounds.outHeight / (sample * 2) >= 1024) sample *= 2
                BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth().widthIn(max = 320.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (bmp != null) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = artifact.label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 280.dp)
                        .clickable { onPreviewImage(artifact.filePath) }
                )
            } else {
                Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Image, null, tint = OmniColors.Dim, modifier = Modifier.size(28.dp))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(artifact.label.ifBlank { "生成图像" }, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (artifact.summary.isNotBlank()) {
                        Text(artifact.summary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(
                    onClick = { onPreviewImage(artifact.filePath) },
                    modifier = Modifier.size(32.dp)
                ) { Icon(Icons.Outlined.OpenInFull, contentDescription = "查看大图", tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
                IconButton(
                    onClick = {
                        runCatching { shareMediaFile(context, File(artifact.filePath), artifact.mimeType.ifBlank { "image/png" }, artifact.label) }
                            .onFailure { Toast.makeText(context, it.message ?: "分享失败", Toast.LENGTH_SHORT).show() }
                    },
                    modifier = Modifier.size(32.dp)
                ) { Icon(Icons.Outlined.Share, contentDescription = "分享图片", tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
            }
        }
    }
}

/**
 * Self-contained inline audio player inside Chat replies (for TTS speech & YuE2/ACE-Step music)
 * with play/pause, real progress scrubbing, duration readout, and 1-tap share.
 */
@Composable
internal fun ChatInlineAudioCard(
    artifact: AgentArtifact
) {
    val context = LocalContext.current
    var playing by remember(artifact.filePath) { mutableStateOf(false) }
    var positionMs by remember(artifact.filePath) { mutableIntStateOf(0) }
    var durationMs by remember(artifact.filePath) { mutableIntStateOf(0) }
    var player by remember(artifact.filePath) { mutableStateOf<MediaPlayer?>(null) }

    LaunchedEffect(artifact.filePath) {
        val dur = withContext(Dispatchers.IO) {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(artifact.filePath)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
                } finally { r.release() }
            }.getOrDefault(0)
        }
        if (dur > 0) durationMs = dur
    }

    LaunchedEffect(playing, player) {
        while (playing) {
            val p = player
            if (p != null) {
                runCatching {
                    if (p.isPlaying) {
                        positionMs = p.currentPosition
                        if (p.duration > 0) durationMs = p.duration
                    }
                }
            }
            delay(200L)
        }
    }

    DisposableEffect(artifact.filePath) {
        onDispose {
            runCatching { player?.stop(); player?.release() }
            player = null
        }
    }

    fun togglePlay() {
        val file = File(artifact.filePath)
        if (!file.isFile) {
            Toast.makeText(context, "音频文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val existing = player
        if (existing != null) {
            runCatching {
                if (existing.isPlaying) {
                    existing.pause(); playing = false
                } else {
                    existing.start(); playing = true
                }
            }.onFailure {
                runCatching { existing.release() }
                player = null; playing = false
            }
            return
        }
        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setUsage(AudioAttributes.USAGE_MEDIA).build())
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    playing = false
                    positionMs = 0
                }
                prepare()
                if (duration > 0) durationMs = duration
                start()
            }
            player = mp
            playing = true
        }.onFailure { err ->
            Toast.makeText(context, err.message ?: "无法播放音频", Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    onClick = ::togglePlay,
                    shape = CircleShape,
                    color = OmniColors.AccentSoft,
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, contentDescription = if (playing) "暂停" else "播放", tint = OmniColors.Accent, modifier = Modifier.size(20.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(artifact.label.ifBlank { "本地音频" }, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (artifact.summary.isNotBlank()) {
                        Text(artifact.summary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(
                    onClick = {
                        runCatching { shareMediaFile(context, File(artifact.filePath), artifact.mimeType.ifBlank { "audio/wav" }, artifact.label) }
                            .onFailure { Toast.makeText(context, it.message ?: "分享失败", Toast.LENGTH_SHORT).show() }
                    },
                    modifier = Modifier.size(32.dp)
                ) { Icon(Icons.Outlined.Share, contentDescription = "分享音频", tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
            }
            if (durationMs > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(formatMediaTimeMs(positionMs), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = positionMs.coerceIn(0, durationMs).toFloat(),
                        onValueChange = { next ->
                            positionMs = next.toInt()
                            runCatching { player?.seekTo(next.toInt()) }
                        },
                        valueRange = 0f..durationMs.toFloat(),
                        modifier = Modifier.weight(1f).height(24.dp),
                        colors = SliderDefaults.colors(thumbColor = OmniColors.Accent, activeTrackColor = OmniColors.Accent, inactiveTrackColor = OmniColors.Line)
                    )
                    Text(formatMediaTimeMs(durationMs), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/**
 * Native inline video preview & player inside Chat replies (Wan2.2 `.webm` / `.mp4`) with real
 * first-frame thumbnail, inline VideoView playback, full-screen playback dialog, and 1-tap share.
 */
@Composable
internal fun ChatInlineVideoCard(
    artifact: AgentArtifact
) {
    val context = LocalContext.current
    var playingInline by remember(artifact.filePath) { mutableStateOf(false) }
    var fullScreen by remember(artifact.filePath) { mutableStateOf(false) }

    val meta by produceState<Triple<Bitmap?, Int, Pair<Int, Int>>>(initialValue = Triple(null, 0, 0 to 0), artifact.filePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val f = File(artifact.filePath)
                if (!f.isFile) return@runCatching Triple(null, 0, 0 to 0)
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(f.absolutePath)
                    val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: (frame?.width ?: 0)
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: (frame?.height ?: 0)
                    Triple(frame, dur, w to h)
                } finally { retriever.release() }
            }.getOrDefault(Triple(null, 0, 0 to 0))
        }
    }
    val (thumb, durationMs, dims) = meta
    val aspect = remember(dims) {
        if (dims.first > 0 && dims.second > 0) (dims.first.toFloat() / dims.second.toFloat()).coerceIn(0.56f, 1.78f) else 16f / 9f
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth().widthIn(max = 320.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .heightIn(max = 300.dp)
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (playingInline && File(artifact.filePath).isFile) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setVideoURI(Uri.fromFile(File(artifact.filePath)))
                                setOnPreparedListener { mp -> mp.isLooping = true; start() }
                                setOnErrorListener { _, _, _ -> playingInline = false; Toast.makeText(ctx, "无法播放此视频", Toast.LENGTH_SHORT).show(); true }
                            }
                        },
                        onRelease = { runCatching { it.stopPlayback() } },
                        modifier = Modifier.fillMaxSize().clickable { playingInline = false }
                    )
                } else {
                    if (thumb != null) {
                        Image(bitmap = thumb.asImageBitmap(), contentDescription = artifact.label, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                    Surface(
                        onClick = { playingInline = true },
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.55f),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = "播放视频", tint = Color.White, modifier = Modifier.size(28.dp))
                        }
                    }
                    if (durationMs > 0) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Color.Black.copy(alpha = 0.65f),
                            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                        ) {
                            Text(formatMediaTimeMs(durationMs), color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    Text(artifact.label.ifBlank { "生成视频" }, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (artifact.summary.isNotBlank()) {
                        Text(artifact.summary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = { playingInline = false; fullScreen = true }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.OpenInFull, contentDescription = "全屏播放", tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = {
                        runCatching { shareMediaFile(context, File(artifact.filePath), artifact.mimeType.ifBlank { "video/webm" }, artifact.label) }
                            .onFailure { Toast.makeText(context, it.message ?: "分享失败", Toast.LENGTH_SHORT).show() }
                    },
                    modifier = Modifier.size(32.dp)
                ) { Icon(Icons.Outlined.Share, contentDescription = "分享视频", tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
            }
        }
    }

    if (fullScreen && File(artifact.filePath).isFile) {
        Dialog(onDismissRequest = { fullScreen = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { fullScreen = false }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = Color.White)
                    }
                    Text(artifact.label, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setVideoURI(Uri.fromFile(File(artifact.filePath)))
                                setOnPreparedListener { mp -> mp.isLooping = true; start() }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

private fun formatMediaTimeMs(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val m = totalSec / 60
    val s = totalSec % 60
    return String.format(Locale.US, "%d:%02d", m, s)
}
