package com.tiggy.bako.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.drawable.AnimatedVectorDrawable
import android.widget.ImageView
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.tiggy.bako.R

internal const val BAKO_REPO_URL = "https://github.com/Tiggy-Chan/bako"
internal val LocalWelcomeVisible = compositionLocalOf { true }

/** The vector runs on RenderThread. A hidden page keeps only the static crystal. */
@Composable
private fun BakoMotionMark(diameter: Dp) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val motion = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val play = LocalWelcomeVisible.current && LocalWindowInfo.current.isWindowFocused &&
        lifecycle == Lifecycle.State.RESUMED &&
        motion?.scaleFactor != 0f && ValueAnimator.areAnimatorsEnabled()
    // Render at full size, including the transparent safe zone around the adaptive icon.
    AndroidView(
        modifier = Modifier.size(diameter).requiredSize(diameter * 1.68f),
        factory = { context ->
            ImageView(context).apply { importantForAccessibility = ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO }
        },
        onRelease = { (it.drawable as? AnimatedVectorDrawable)?.stop() },
        update = { view ->
            val animation = view.drawable as? AnimatedVectorDrawable
            if (play && animation == null) {
                view.setImageResource(R.drawable.bako_motion)
                (view.drawable as AnimatedVectorDrawable).start()
            } else if (!play && (animation != null || view.drawable == null)) {
                animation?.stop()
                view.setImageResource(R.drawable.ic_bako_mark)
            }
        }
    )
}

@Composable
internal fun StarBakoLink(iconOnly: Boolean = false) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copied = tr(R.string.common_copied)
    val palette = LocalOmniPalette.current
    val label = tr(R.string.about_star_button)
    val openRepository = {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, BAKO_REPO_URL.toUri()))
        } catch (_: android.content.ActivityNotFoundException) {
            clipboard.setText(AnnotatedString(BAKO_REPO_URL))
            Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            clipboard.setText(AnnotatedString(BAKO_REPO_URL))
            Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
        }
    }
    if (iconOnly) {
        IconButton(onClick = openRepository, modifier = Modifier.liquidGlassInteractive()) {
            Icon(Icons.Outlined.StarOutline, label, tint = palette.ink, modifier = Modifier.size(23.dp))
        }
        return
    }
    LiquidGlassPill(
        kind = GlassSurfaceKind.Clear,
        minHeight = 48.dp,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        onClick = openRepository
    ) {
        Icon(Icons.Outlined.StarOutline, null, tint = liquidGlassAccentInk(palette), modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(7.dp))
        Text(label, color = palette.ink, style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Outlined.NorthEast, null, tint = palette.muted, modifier = Modifier.size(15.dp))
    }
}

@Composable
internal fun BakoWelcome(padding: PaddingValues) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        val diameter = minOf(maxHeight * 0.48f, maxWidth * 0.40f, 160.dp)
        // In a short window the keyboard can leave less than one icon of vertical space.
        if (diameter >= 28.dp) BakoMotionMark(diameter)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatShortcuts(onQuickPrompt: (String) -> Unit) {
    FlowRow(
        modifier = Modifier.widthIn(max = 380.dp),
        maxItemsInEachRow = 2,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        ComposerChip("帮我画一张图", { onQuickPrompt("帮我画：$BAKO_CHAN_PORTRAIT_PROMPT") }, Icons.Outlined.Image)
        ComposerChip("优化本机设置", { onQuickPrompt("检查我当前的设备硬件与设置，帮我优化本地推理配置") }, Icons.Outlined.Tune)
        ComposerChip("看看推荐模型", { onQuickPrompt("查看当前本机已就绪与可下载的推荐模型") }, Icons.Outlined.Memory)
        ComposerChip("诊断排查报错", { onQuickPrompt("帮我检查最近是否有异常退出并准备一份脱敏诊断摘要") }, Icons.Outlined.Troubleshoot)
    }
}
