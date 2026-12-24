package com.tiggy.bako.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.tiggy.bako.R

internal const val BAKO_REPO_URL = "https://github.com/Tiggy-Chan/bako"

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
internal fun BakoLaunchSplash(alpha: Float) {
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                this.alpha = alpha
                compositingStrategy = CompositingStrategy.Auto
            }
            .background(OmniColors.Background)
            .clearAndSetSemantics {}
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
    ) {
        Image(
            painter = painterResource(R.drawable.bako_splash_fullbody),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .align(BiasAlignment(0f, -0.04f))
                .fillMaxHeight(0.58f)
                .fillMaxWidth(0.84f)
        )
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
