package com.tiggy.bako.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tiggy.bako.diagnostics.DiagnosticsConsentStore
import com.tiggy.bako.diagnostics.DiagnosticsExporter
import com.tiggy.bako.diagnostics.DiagnosticsFeedbackPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One-time first-launch consent dialog asking whether the user allows uploading strictly redacted
 * error/crash diagnostics to `logs.bako.run`. Choosing decline keeps Bako 100% offline locally.
 */
@Composable
fun DiagnosticsConsentDialog(
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDecline,
        containerColor = OmniColors.Raised,
        title = { Text("帮助改进 Bako", color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "发生错误或崩溃时，是否允许自动上传脱敏诊断日志至 logs.bako.run？",
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.bodyMedium
                )
                Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "• 仅含机型、芯片、内存、后端与报错摘要\n• 不含聊天记录、密钥、路径与序列号\n• 随时可在「设置」关闭，保持离线",
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept) { Text("同意上传", color = OmniColors.Accent, fontWeight = FontWeight.Medium) }
        },
        dismissButton = {
            TextButton(onClick = onDecline) { Text("仅本机离线", color = OmniColors.Muted) }
        }
    )
}

/**
 * Transparent, opt-in redacted diagnostics review sheet shown when the user chooses to report an
 * error or manually upload/export logs from Settings / Chat / Scan.
 */
@Composable
fun DiagnosticsFeedbackDialog(
    errorSummary: String,
    category: String = "runtime",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val endpointUrl = remember(context) { DiagnosticsConsentStore.endpointUrl(context) }
    var preview by remember { mutableStateOf<DiagnosticsFeedbackPreview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var userNote by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    var uploadResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    LaunchedEffect(errorSummary, category) {
        preview = null; userNote = ""; loading = true; loadError = null; uploadResult = null
        runCatching {
            withContext(Dispatchers.IO) { DiagnosticsExporter.buildFeedbackPreview(context, errorSummary, category) }
        }.onSuccess { built ->
            preview = built; loading = false
        }.onFailure { err ->
            loadError = err.message ?: "无法生成脱敏诊断预览"; loading = false
        }
    }
    var alreadyUploaded by remember { mutableStateOf(false) }
    LaunchedEffect(preview, userNote, uploadResult) {
        val p = preview
        alreadyUploaded = if (p == null || (p.redactedError.isBlank() && userNote.isBlank())) {
            false
        } else {
            withContext(Dispatchers.IO) { DiagnosticsExporter.hasUploadedIdentical(context, p, userNote) }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!uploading) onDismiss() },
        containerColor = OmniColors.Raised,
        title = { Text("上传 / 导出脱敏诊断日志", color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "已自动剥离密钥、路径、IP 与聊天内容，确认后才会发送。",
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                OmniTextField(
                    value = userNote,
                    onValueChange = { userNote = it.take(400); uploadResult = null },
                    label = "补充备注（可选）",
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                uploadResult?.let { (ok, msg) ->
                    Text(msg, color = if (ok) OmniColors.Success else OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
                }
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                        Text("正在收集并脱敏运行环境与日志…", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    loadError != null -> Text(loadError.orEmpty(), color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
                    preview != null -> {
                        Text("即将发送的脱敏内容预览（指纹 ${preview!!.fingerprint}）", color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium)
                        Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = preview!!.markdownSummary,
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            preview?.zipFile?.let { zip ->
                                TextButton(enabled = !uploading, onClick = {
                                    runCatching {
                                        context.startActivity(Intent.createChooser(DiagnosticsExporter.buildShareIntent(context, zip), zip.name))
                                    }.onFailure { err -> Toast.makeText(context, err.message ?: "导出失败", Toast.LENGTH_SHORT).show() }
                                }) { Text("导出 .zip", color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium) }
                            }
                            TextButton(enabled = !uploading, onClick = {
                                runCatching {
                                    context.startActivity(DiagnosticsExporter.buildGitHubIssueIntent(preview!!, userNote))
                                }.onFailure { err -> Toast.makeText(context, err.message ?: "无法打开浏览器", Toast.LENGTH_SHORT).show() }
                            }) { Text("去 GitHub", color = OmniColors.Muted, style = MaterialTheme.typography.labelMedium) }
                            TextButton(enabled = !uploading, onClick = {
                                runCatching {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Bako Diagnostics", preview!!.markdownSummary))
                                    Toast.makeText(context, "已复制脱敏摘要", Toast.LENGTH_SHORT).show()
                                }
                            }) { Text("复制", color = OmniColors.Muted, style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            preview?.let { p ->
                val hasContent = p.redactedError.isNotBlank() || userNote.isNotBlank()
                TextButton(
                    enabled = !uploading && hasContent && !alreadyUploaded,
                    onClick = {
                        uploading = true; uploadResult = null
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                DiagnosticsExporter.submitToRelayEndpoint(endpointUrl, p, userNote = userNote, trigger = "manual", context = context)
                            }
                            uploading = false
                            res.onSuccess { body ->
                                if (body.startsWith("already_uploaded:")) {
                                    uploadResult = true to "相同日志已上传（指纹 ${p.fingerprint}），无需重复提交"
                                } else {
                                    uploadResult = true to "已上传（指纹 ${p.fingerprint}），可在「反馈与许愿」查看进度"
                                    Toast.makeText(context, "脱敏诊断日志已上传", Toast.LENGTH_SHORT).show()
                                }
                            }.onFailure { err ->
                                uploadResult = false to "${err.message ?: "上传失败"}（可改用「导出 .zip」或「去 GitHub」）"
                            }
                        }
                    }
                ) {
                    if (uploading) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        when {
                            uploading -> "上传中…"
                            alreadyUploaded -> "已上传"
                            !hasContent -> "请填写备注"
                            else -> "上传日志"
                        },
                        color = if (hasContent && !alreadyUploaded) OmniColors.Accent else OmniColors.Dim,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !uploading, onClick = onDismiss) { Text("关闭", color = OmniColors.Muted) }
        }
    )
}
