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
        title = { Text("帮助改进 Bako 稳定性", color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "是否允许在发生错误或崩溃时，将严格脱敏的诊断日志上传至诊断服务器（logs.bako.run），以帮助我们定位不同机型与 GPU/NPU 驱动问题？",
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.bodyMedium
                )
                Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "隐私与透明承诺：\n• 仅含机型、SoC、内存、后端状态、异常堆栈与脱敏运行轨迹\n• 绝不包含聊天记录、提示词、API Key、个人路径与设备序列号\n• 所有脱敏日志与修复答复均在 logs.bako.run 公开透明展示，你也可在本机「设置 → 我的反馈与许愿进度」精准跟踪仅属于自己上传记录的处理结果\n• 选择「不同意」将完全本机离线运行，随时可在设置中调整",
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept) { Text("同意上传脱敏错误日志", color = OmniColors.Accent, fontWeight = FontWeight.Medium) }
        },
        dismissButton = {
            TextButton(onClick = onDecline) { Text("不同意，仅本机离线", color = OmniColors.Muted) }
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
        loading = true; loadError = null; uploadResult = null
        runCatching {
            withContext(Dispatchers.IO) { DiagnosticsExporter.buildFeedbackPreview(context, errorSummary, category) }
        }.onSuccess { built ->
            preview = built; loading = false
        }.onFailure { err ->
            loadError = err.message ?: "无法生成脱敏诊断预览"; loading = false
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
                        "隐私说明：下方日志已自动剥离 API Key、Token、邮箱、个人路径、局域网 IP、设备序列号与聊天记录。仅在你点击确认后才会上传至 logs.bako.run 或导出本地 .zip。",
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                OmniTextField(
                    value = userNote,
                    onValueChange = { userNote = it.take(400) },
                    label = "补充复现步骤（可选，同样会自动脱敏）",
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
                TextButton(
                    enabled = !uploading,
                    onClick = {
                        uploading = true; uploadResult = null
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                DiagnosticsExporter.submitToRelayEndpoint(endpointUrl, p, userNote = userNote, trigger = "manual", context = context)
                            }
                            uploading = false
                            res.onSuccess {
                                uploadResult = true to "已安全上传脱敏日志（指纹 ${p.fingerprint}），可在「设置 → 我的反馈与许愿进度」或 logs.bako.run 跟踪处理进展，感谢反馈！"
                                Toast.makeText(context, "脱敏诊断日志已上传", Toast.LENGTH_SHORT).show()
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
                    Text(if (uploading) "上传中…" else "确认上传日志", color = OmniColors.Accent, fontWeight = FontWeight.Medium)
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !uploading, onClick = onDismiss) { Text("关闭", color = OmniColors.Muted) }
        }
    )
}
