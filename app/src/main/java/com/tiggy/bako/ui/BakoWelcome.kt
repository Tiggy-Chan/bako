package com.tiggy.bako.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.drawable.AnimatedVectorDrawable
import android.net.Uri
import android.widget.ImageView
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.tiggy.bako.R

internal const val BAKO_REPO_URL = "https://github.com/Tiggy-Chan/bako"
internal val LocalWelcomeVisible = compositionLocalOf { true }

/** The vector runs on RenderThread. A hidden page keeps only the static fold. */
@Composable
private fun BakoMotionMark(compact: Boolean) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val motion = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val play = LocalWelcomeVisible.current && lifecycle == Lifecycle.State.RESUMED &&
        motion?.scaleFactor != 0f && ValueAnimator.areAnimatorsEnabled()
    // Render at full size, including the transparent safe zone around the adaptive icon.
    val diameter = if (compact) 76.dp else 128.dp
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
private fun StarBakoLink() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copied = tr(R.string.common_copied)
    val palette = LocalOmniPalette.current
    LiquidGlassPill(
        kind = GlassSurfaceKind.Clear,
        minHeight = 48.dp,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        onClick = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BAKO_REPO_URL))) }
                .onFailure {
                    clipboard.setText(AnnotatedString(BAKO_REPO_URL))
                    Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                }
        }
    ) {
        Icon(Icons.Outlined.StarOutline, null, tint = liquidGlassAccentInk(palette), modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(7.dp))
        Text(tr(R.string.about_star_button), color = palette.ink, style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Outlined.NorthEast, null, tint = palette.muted, modifier = Modifier.size(15.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BakoWelcome(
    padding: PaddingValues,
    needsModel: Boolean,
    showShortcuts: Boolean,
    onModels: () -> Unit,
    onQuickPrompt: (String) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val space = (maxHeight - padding.calculateTopPadding() - padding.calculateBottomPadding()).coerceAtLeast(0.dp)
        val compact = space < 380.dp
        // Only impose a minimum. The keyboard, translations or large type can make the group taller.
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)
                .heightIn(min = space).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            BakoMotionMark(compact)
            Spacer(Modifier.height(if (compact) 4.dp else 10.dp))
            Text("Bako", color = OmniColors.Ink, fontSize = if (compact) 26.sp else 36.sp,
                lineHeight = if (compact) 31.sp else 42.sp, letterSpacing = (-1.3).sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
            StarBakoLink()
            if (needsModel) {
                Spacer(Modifier.height(if (compact) 16.dp else 32.dp))
                LiquidGlassControl(
                    modifier = Modifier.widthIn(max = 340.dp).liquidGlassInteractive(swellAmount = 0.018f),
                    kind = GlassSurfaceKind.Frosted,
                    onClick = onModels
                ) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Download, null, tint = OmniColors.Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(tr(R.string.common_open_models), color = OmniColors.Ink,
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(tr(R.string.chat_start_subtitle), color = OmniColors.Muted,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.Outlined.ChevronRight, null, tint = OmniColors.Dim, modifier = Modifier.size(18.dp))
                    }
                }
            } else if (showShortcuts) {
                Spacer(Modifier.height(if (compact) 16.dp else 36.dp))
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
        }
    }
}
