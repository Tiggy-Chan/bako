package com.tiggy.bako.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.tiggy.bako.agent.AgentArtifact
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale

/**
 * Offline sandboxed WebView preview & export sheet for HTML / SVG / JS artifacts created by
 * Bako's Code + Multimodal Agent.
 *
 * Security invariants:
 * - Zero outbound network access: `blockNetworkLoads=true`, `blockNetworkImage=true`, and
 *   `shouldInterceptRequest` blocks all non-`bako.local` origins with HTTP 403.
 * - Zero local filesystem access: `allowFileAccess=false`, `allowContentAccess=false`.
 * - Zero external navigation: `shouldOverrideUrlLoading` intercepts all links.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun OfflineArtifactPreviewSheet(
    artifact: AgentArtifact,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var showSource by remember(artifact.filePath) { mutableStateOf(false) }
    var reloadNonce by remember(artifact.filePath) { mutableIntStateOf(0) }

    val sourceText = remember(artifact.filePath, reloadNonce) {
        runCatching {
            val file = File(artifact.filePath)
            if (file.isFile) file.readText(Charsets.UTF_8) else "<!-- File not found -->"
        }.getOrElse { "<!-- Failed to read artifact: ${it.message} -->" }
    }

    val htmlDocument = remember(sourceText, artifact.mimeType, artifact.filePath) {
        buildSandboxedHtml(sourceText, artifact.mimeType, artifact.filePath)
    }

    fun exportArtifact() {
        runCatching {
            val file = File(artifact.filePath)
            require(file.isFile) { "Artifact file missing" }
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = artifact.mimeType.ifBlank { "text/plain" }
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, artifact.label)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, artifact.label))
        }.onFailure { err ->
            Toast.makeText(context, err.message ?: "Export failed", Toast.LENGTH_SHORT).show()
        }
    }

    OmniSheet(title = artifact.label, onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Offline Sandbox · ${artifact.mimeType}",
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showSource = !showSource }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            if (showSource) Icons.Outlined.Visibility else Icons.Outlined.Code,
                            contentDescription = if (showSource) "Preview" else "Source",
                            tint = OmniColors.Ink,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = { reloadNonce++ }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Reload", tint = OmniColors.Ink, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { exportArtifact() }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.IosShare, contentDescription = "Export", tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                    }
                }
            }

            if (showSource) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().height(420.dp)
                ) {
                    Text(
                        text = sourceText.take(32_000),
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp)
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().height(420.dp).clip(RoundedCornerShape(14.dp))
                ) {
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = false
                                    databaseEnabled = false
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    @Suppress("DEPRECATION")
                                    allowFileAccessFromFileURLs = false
                                    @Suppress("DEPRECATION")
                                    allowUniversalAccessFromFileURLs = false
                                    blockNetworkLoads = true
                                    blockNetworkImage = true
                                    cacheMode = WebSettings.LOAD_NO_CACHE
                                    builtInZoomControls = true
                                    displayZoomControls = false
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): WebResourceResponse? {
                                        val host = request?.url?.host?.lowercase(Locale.US).orEmpty()
                                        if (host == "bako.local") return null
                                        return WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            403,
                                            "Offline Sandbox Blocked",
                                            emptyMap(),
                                            ByteArrayInputStream(ByteArray(0))
                                        )
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean = true
                                }
                            }
                        },
                        update = { webView ->
                            webView.loadDataWithBaseURL(
                                "https://bako.local/",
                                htmlDocument,
                                "text/html",
                                "UTF-8",
                                null
                            )
                        },
                        modifier = Modifier.fillMaxWidth().height(420.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

private fun buildSandboxedHtml(raw: String, mimeType: String, filePath: String): String {
    val cspMeta = """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:;">"""
    val ext = filePath.substringAfterLast('.', "").lowercase(Locale.US)
    val isSvg = mimeType == "image/svg+xml" || ext == "svg"
    if (isSvg) {
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
$cspMeta
<style>
html, body { margin: 0; padding: 16px; min-height: 100vh; box-sizing: border-box; display: flex; align-items: center; justify-content: center; background: #ffffff; }
svg { max-width: 100%; height: auto; }
</style>
</head>
<body>
$raw
</body>
</html>"""
    }
    val headMatch = Regex("(?i)<head[^>]*>").find(raw)
    if (headMatch != null) {
        return raw.replaceRange(headMatch.range, "${headMatch.value}\n$cspMeta")
    }
    val htmlMatch = Regex("(?i)<html[^>]*>").find(raw)
    if (htmlMatch != null) {
        return raw.replaceRange(htmlMatch.range, "${htmlMatch.value}\n<head><meta charset=\"utf-8\">$cspMeta</head>")
    }
    return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">$cspMeta</head><body>$raw</body></html>"
}
