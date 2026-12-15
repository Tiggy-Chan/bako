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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
 * Shared strictly-offline sandboxed WebView used both by workspace HTML/SVG artifacts and inline
 * HTML/SVG code blocks emitted directly inside chat replies (DeepSeek / ChatGPT style).
 *
 * Security invariants:
 * - Zero outbound network access: `blockNetworkLoads=true`, `blockNetworkImage=true`, and
 *   `shouldInterceptRequest` blocks all non-`bako.local` origins with HTTP 403.
 * - Zero local filesystem access: `allowFileAccess=false`, `allowContentAccess=false`.
 * - Zero external navigation: `shouldOverrideUrlLoading` intercepts all links.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SandboxedHtmlWebView(
    htmlDocument: String,
    reloadNonce: Int = 0,
    modifier: Modifier = Modifier
) {
    val lastLoaded = remember { arrayOfNulls<String>(1) }
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    @Suppress("DEPRECATION")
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
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val scheme = request?.url?.scheme?.lowercase(Locale.US).orEmpty()
                        val host = request?.url?.host?.lowercase(Locale.US).orEmpty()
                        if (isAllowedSandboxUrl(scheme, host)) return null
                        return WebResourceResponse("text/plain", "utf-8", 403, "Offline Sandbox Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                }
            }
        },
        update = { webView ->
            val key = "$reloadNonce|${htmlDocument.hashCode()}|${htmlDocument.length}"
            if (lastLoaded[0] != key) {
                lastLoaded[0] = key
                webView.loadDataWithBaseURL("https://bako.local/", htmlDocument, "text/html", "UTF-8", null)
            }
        },
        modifier = modifier
    )
}

/**
 * Full-height interactive offline preview sheet for inline HTML/SVG blocks emitted in chat replies.
 */
@Composable
fun InlineHtmlPreviewSheet(
    title: String,
    rawSource: String,
    isSvg: Boolean,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    var showSource by remember(rawSource) { mutableStateOf(false) }
    var reloadNonce by remember(rawSource) { mutableIntStateOf(0) }
    val htmlDocument = remember(rawSource, isSvg) {
        buildSandboxedHtml(rawSource, if (isSvg) "image/svg+xml" else "text/html", if (isSvg) "inline.svg" else "inline.html")
    }
    OmniSheet(title = title, onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (isSvg) "离线沙盒 · SVG 矢量预览" else "离线沙盒 · HTML 交互预览",
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showSource = !showSource }, modifier = Modifier.size(36.dp)) {
                        Icon(if (showSource) Icons.Outlined.Visibility else Icons.Outlined.Code, contentDescription = if (showSource) "预览" else "源码", tint = OmniColors.Ink, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { reloadNonce++ }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "刷新", tint = OmniColors.Ink, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onCopy, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "复制源码", tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                    }
                }
            }
            if (showSource) {
                Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().height(480.dp)) {
                    Text(
                        text = rawSource.take(48_000),
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp)
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().height(480.dp).clip(RoundedCornerShape(14.dp))
                ) {
                    SandboxedHtmlWebView(htmlDocument = htmlDocument, reloadNonce = reloadNonce, modifier = Modifier.fillMaxSize())
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable fun OfflineArtifactPreviewSheet(artifact: AgentArtifact, onDismiss: () -> Unit) {
    val context = LocalContext.current; var showSource by remember(artifact.filePath) { mutableStateOf(false) }; var reloadNonce by remember(artifact.filePath) { mutableIntStateOf(0) }
    val sourceText = remember(artifact.filePath, reloadNonce) {
        runCatching {
            val file = File(artifact.filePath)
            if (file.isFile) file.readText(Charsets.UTF_8) else "<!-- File not found -->"
        }.getOrElse { "<!-- Failed to read artifact: ${it.message} -->" }
    }
    val htmlDocument = remember(sourceText, artifact.mimeType, artifact.filePath) { buildSandboxedHtml(sourceText, artifact.mimeType, artifact.filePath) }
    fun exportArtifact() {
        runCatching {
            val file = File(artifact.filePath); require(file.isFile) { "Artifact file missing" }; val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = artifact.mimeType.ifBlank { "text/plain" }; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, artifact.label); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, artifact.label))
        }.onFailure { err ->
            Toast.makeText(context, err.message ?: "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    OmniSheet(title = artifact.label, onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(text = "Offline Sandbox · ${artifact.mimeType}", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { showSource = !showSource }, modifier = Modifier.size(36.dp)) {
                        Icon(if (showSource) Icons.Outlined.Visibility else Icons.Outlined.Code, contentDescription = if (showSource) "Preview" else "Source", tint = OmniColors.Ink, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { reloadNonce++ }, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.Refresh, contentDescription = "Reload", tint = OmniColors.Ink, modifier = Modifier.size(18.dp)) }
                    IconButton(onClick = { exportArtifact() }, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.IosShare, contentDescription = "Export", tint = OmniColors.Accent, modifier = Modifier.size(18.dp)) }
                }
            }
            if (showSource) {
                Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().height(420.dp)) {
                    Text(text = sourceText.take(32_000), color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier
                        .verticalScroll(rememberScrollState()) .horizontalScroll(rememberScrollState()) .padding(12.dp))
                }
            } else {
                Surface(shape = RoundedCornerShape(14.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().height(420.dp).clip(RoundedCornerShape(14.dp))) {
                    SandboxedHtmlWebView(htmlDocument = htmlDocument, reloadNonce = reloadNonce, modifier = Modifier.fillMaxWidth().height(420.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

internal fun isAllowedSandboxUrl(scheme: String, host: String): Boolean {
    val s = scheme.lowercase(Locale.US)
    val h = host.lowercase(Locale.US)
    if (s == "data" || s == "about" || s == "blob") return true
    return (s == "https" || s == "http") && h == "bako.local"
}

internal fun buildSandboxedHtml(raw: String, mimeType: String, filePath: String): String {
    val cspMeta = """<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:;">"""
    val ext = filePath.substringAfterLast('.', "").lowercase(Locale.US); val isSvg = mimeType == "image/svg+xml" || ext == "svg"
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
    val hasStyle = raw.contains("<style", ignoreCase = true)
    val baseStyle = if (hasStyle) "" else "<style>html,body{margin:0;padding:14px;font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#ffffff;color:#111827;box-sizing:border-box;}</style>"
    val headMatch = Regex("(?i)<head[^>]*>").find(raw)
    if (headMatch != null) { return raw.replaceRange(headMatch.range, "${headMatch.value}\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n$cspMeta\n$baseStyle") }
    val htmlMatch = Regex("(?i)<html[^>]*>").find(raw)
    if (htmlMatch != null) { return raw.replaceRange(htmlMatch.range, "${htmlMatch.value}\n<head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">$cspMeta$baseStyle</head>") }
    return "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">$cspMeta$baseStyle</head><body>$raw</body></html>"
}
