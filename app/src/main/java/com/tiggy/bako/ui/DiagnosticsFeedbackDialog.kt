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
import com.tiggy.bako.diagnostics.DiagnosticsExporter
import com.tiggy.bako.diagnostics.DiagnosticsFeedbackPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Transparent, opt-in redacted diagnostics review sheet shown when the user chooses to report an
 * error or submit logs from Settings / Chat / Scan. Nothing is ever sent without explicit review
 * and confirmation.
 */
@Composable
fun DiagnosticsFeedbackDialog(
    errorSummary: String,
    category: String = "runtime",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<DiagnosticsFeedbackPreview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var userNote by remember { mutableStateOf("") }

    LaunchedEffect(errorSummary, category) {
        loading = true; loadError = null
        runCatching {
            withContext(Dispatchers.IO) { DiagnosticsExporter.buildFeedbackPreview(context, errorSummary, category) }
        }.onSuccess { built ->
            preview = built; loading = false
        }.onFailure { err ->
            loadError = err.message ?: "无法生成脱敏诊断预览"; loading = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OmniColors.Raised,
        title = { Text("提交脱敏诊断反馈", color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "隐私说明：下方日志已自动剥离 API Key、Token、邮箱、个人路径、局域网 IP、设备序列号与聊天记录。仅在你点击确认后才会打开反馈页或导出本地 .zip，绝不静默上传。",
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
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                        Text("正在收集并脱敏运行环境与日志…", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    loadError != null -> Text(loadError.orEmpty(), color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
                    preview != null -> {
                        Text("即将包含的脱敏内容预览", color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium)
                        Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = preview!!.markdownSummary,
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                preview?.zipFile?.let { zip ->
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent.createChooser(DiagnosticsExporter.buildShareIntent(context, zip), zip.name))
                        }.onFailure { err -> Toast.makeText(context, err.message ?: "导出失败", Toast.LENGTH_SHORT).show() }
                    }) {
                        Text("导出 .zip", color = OmniColors.Ink)
                    }
                }
                preview?.let { p ->
                    TextButton(onClick = {
                        scope.launch {
                            runCatching {
                                context.startActivity(DiagnosticsExporter.buildGitHubIssueIntent(p, userNote))
                                onDismiss()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "无法打开浏览器", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) {
                        Text("去 GitHub 反馈", color = OmniColors.Accent)
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                preview?.let { p ->
                    TextButton(onClick = {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Bako Diagnostics", p.markdownSummary))
                            Toast.makeText(context, "已复制脱敏摘要", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text("复制", color = OmniColors.Muted)
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消", color = OmniColors.Muted) }
            }
        }
    )
}
