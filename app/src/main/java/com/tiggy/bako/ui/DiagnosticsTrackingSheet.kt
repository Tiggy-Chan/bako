package com.tiggy.bako.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore
import com.tiggy.bako.diagnostics.TrackedSubmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class FeedbackHubTab(val label: String) {
    MySubmissions("我的反馈进度"),
    WishWall("提交许愿")
}

private data class WishCategoryOption(val key: String, val label: String)

private val WISH_CATEGORIES = listOf(
    WishCategoryOption("feature", "功能建议"),
    WishCategoryOption("model", "模型支持"),
    WishCategoryOption("performance", "性能优化"),
    WishCategoryOption("ui", "界面体验")
)

/**
 * Private per-device tracker for logs & wishes uploaded from THIS phone, plus the in-app Wish Wall
 * composer. Syncs ONLY items matched by this phone's local `receipt_token` from `logs.bako.run`.
 */
@Composable
fun DiagnosticsTrackingSheet(
    initialTabWish: Boolean = false,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val submissions by DiagnosticsSubmissionStore.items.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf(if (initialTabWish) FeedbackHubTab.WishWall else FeedbackHubTab.MySubmissions) }
    var syncing by remember { mutableStateOf(false) }
    var syncNotice by remember { mutableStateOf<String?>(null) }

    var wishCategory by remember { mutableStateOf(WISH_CATEGORIES.first().key) }
    var wishTitle by remember { mutableStateOf("") }
    var wishDetail by remember { mutableStateOf("") }
    var submittingWish by remember { mutableStateOf(false) }
    var wishResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    fun triggerSync(silent: Boolean = false) {
        if (syncing) return
        syncing = true
        if (!silent) syncNotice = null
        scope.launch {
            val res = withContext(Dispatchers.IO) { DiagnosticsSubmissionStore.syncStatuses(context) }
            syncing = false
            res.onSuccess { changed ->
                withContext(Dispatchers.IO) { DiagnosticsSubmissionStore.markAllRead(context) }
                if (!silent) {
                    syncNotice = if (changed > 0) "已同步 $changed 条最新处理进展" else "已是最新状态"
                }
            }.onFailure { err ->
                if (!silent) syncNotice = err.message ?: "同步失败，请检查网络"
            }
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { DiagnosticsSubmissionStore.ensureLoaded(context) }
        if (DiagnosticsSubmissionStore.current(context).isNotEmpty()) {
            triggerSync(silent = true)
        }
    }
    LaunchedEffect(tab) {
        if (tab == FeedbackHubTab.MySubmissions) {
            withContext(Dispatchers.IO) { DiagnosticsSubmissionStore.markAllRead(context) }
        }
    }

    OmniSheet(title = "反馈进度与许愿墙", onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FeedbackHubTab.entries.forEach { item ->
                    val selected = tab == item
                    Surface(
                        onClick = { tab = item; syncNotice = null; wishResult = null },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) OmniColors.AccentSoft else OmniColors.Field,
                        border = BorderStroke(0.5.dp, if (selected) OmniColors.Accent.copy(alpha = 0.4f) else OmniColors.Line),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(Modifier.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                            Text(
                                item.label,
                                color = if (selected) OmniColors.Accent else OmniColors.Muted,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
                IconButton(
                    onClick = {
                        runCatching {
                            val origin = DiagnosticsSubmissionStore.relayBaseOrigin(com.tiggy.bako.diagnostics.DiagnosticsConsentStore.endpointUrl(context))
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(origin)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure { Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show() }
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, "打开 logs.bako.run 公示页", tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                }
            }

            when (tab) {
                FeedbackHubTab.MySubmissions -> {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "仅显示本机上传的脱敏日志与许愿进度（凭本机独立凭据核验，绝不与其他设备串号）。完整透明公示见 logs.bako.run。",
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { triggerSync(silent = false) },
                                enabled = !syncing && submissions.isNotEmpty(),
                                modifier = Modifier.size(34.dp)
                            ) {
                                if (syncing) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                                } else {
                                    Icon(Icons.Outlined.Refresh, "刷新进度", tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                    syncNotice?.let { notice ->
                        Text(notice, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall)
                    }
                    if (submissions.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = OmniColors.Surface,
                            border = BorderStroke(0.5.dp, OmniColors.Line),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("本机暂无已追踪的反馈或许愿", color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    "当你上传脱敏日志或在「提交许愿」留言后，本机将自动保存专属回执并同步处理状态与开发者答复。",
                                    color = OmniColors.Dim,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(submissions, key = { "${it.kind}:${it.id}" }) { item ->
                                TrackedSubmissionCard(item)
                            }
                        }
                    }
                }

                FeedbackHubTab.WishWall -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "欢迎告诉我们你希望 Bako 新增的能力或改进点。内容会自动脱敏并经筛选过滤后评估排期，24 小时内最多提交 2 条，审核与回应将精准同步到本机。",
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        WISH_CATEGORIES.forEach { cat ->
                            val selected = wishCategory == cat.key
                            Surface(
                                onClick = { wishCategory = cat.key },
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) OmniColors.AccentSoft else OmniColors.Field,
                                border = BorderStroke(0.5.dp, if (selected) OmniColors.Accent.copy(alpha = 0.45f) else OmniColors.Line),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(Modifier.padding(vertical = 7.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        cat.label,
                                        color = if (selected) OmniColors.Accent else OmniColors.Muted,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    OmniTextField(
                        value = wishTitle,
                        onValueChange = { wishTitle = it.take(80); wishResult = null },
                        label = "一句话描述你的想法（4–80 字）",
                        minLines = 1,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OmniTextField(
                        value = wishDetail,
                        onValueChange = { wishDetail = it.take(600); wishResult = null },
                        label = "补充使用场景或期望效果（可选，最多 600 字）",
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    wishResult?.let { (ok, msg) ->
                        Text(msg, color = if (ok) OmniColors.Success else OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button(
                            enabled = !submittingWish && wishTitle.trim().length >= 4,
                            onClick = {
                                submittingWish = true
                                wishResult = null
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        DiagnosticsSubmissionStore.submitWish(context, wishCategory, wishTitle, wishDetail)
                                    }
                                    submittingWish = false
                                    res.onSuccess {
                                        wishTitle = ""
                                        wishDetail = ""
                                        wishResult = null
                                        syncNotice = "许愿已收到！已加入「我的反馈进度」持续跟踪审核与排期。"
                                        tab = FeedbackHubTab.MySubmissions
                                    }.onFailure { err ->
                                        wishResult = false to (err.message ?: "提交失败，请稍后重试")
                                    }
                                }
                            }
                        ) {
                            if (submittingWish) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.OnAccent)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(if (submittingWish) "校验并提交中…" else "提交许愿")
                        }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackedSubmissionCard(item: TrackedSubmission) {
    val (sevLabel, sevColor) = severityBadgeStyle(item.severity, item.kind)
    val (stLabel, stColor) = statusBadgeStyle(item.status)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Raised,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(sevLabel, sevColor)
                StatusPill(stLabel, stColor)
                if (item.fixedVersion.isNotBlank()) {
                    StatusPill("版本 ${item.fixedVersion}", OmniColors.Accent)
                }
            }
            Text(
                item.title.ifBlank { if (item.kind == "wish") "许愿记录" else "诊断日志 #${item.fingerprint}" },
                color = OmniColors.Ink,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (item.reply.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = OmniColors.Field,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("开发者答复", color = OmniColors.Accent, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                        Text(item.reply, color = OmniColors.Ink, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(
                buildString {
                    append(if (item.kind == "wish") "许愿" else "日志")
                    if (item.fingerprint.isNotBlank()) append(" · 指纹 ${item.fingerprint}")
                    if (item.submittedAtIso.isNotBlank()) append(" · ${item.submittedAtIso.take(10)}")
                },
                color = OmniColors.Dim,
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
private fun StatusPill(label: String, tint: Color) {
    Box(
        modifier = Modifier
            .background(tint.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(label, color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun severityBadgeStyle(severity: String, kind: String): Pair<String, Color> {
    if (kind == "wish") return "许愿" to OmniColors.Accent
    return when (severity.lowercase()) {
        "p0" -> "P0 紧急" to OmniColors.Danger
        "p1" -> "P1 高" to OmniColors.Warning
        "p2" -> "P2 中" to OmniColors.Accent
        "p3", "env" -> "P3 环境/低" to OmniColors.Muted
        else -> "待分级" to OmniColors.Muted
    }
}

@Composable
private fun statusBadgeStyle(status: String): Pair<String, Color> = when (status.lowercase()) {
    "fixed" -> "已修复" to OmniColors.Success
    "fixing" -> "修复中" to OmniColors.Accent
    "triaging" -> "排查中" to OmniColors.Warning
    "env_or_usage" -> "使用/环境问题" to OmniColors.Muted
    "wontfix" -> "暂不处理" to OmniColors.Dim
    "pending_review" -> "待筛选" to OmniColors.Muted
    "evaluating" -> "评估中" to OmniColors.Warning
    "planned" -> "已采纳" to OmniColors.Accent
    "shipped" -> "已上线" to OmniColors.Success
    "declined" -> "暂不计划" to OmniColors.Dim
    else -> "已收录" to OmniColors.Muted
}
