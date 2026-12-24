package com.tiggy.bako.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal enum class TableAlign { Left, Center, Right }

internal sealed interface LlmBlock {
    data class Paragraph(val text: String) : LlmBlock
    data class Heading(val text: String, val level: Int) : LlmBlock
    data class ListItem(val text: String, val marker: String, val indentLevel: Int = 0) : LlmBlock
    data class Blockquote(val text: String) : LlmBlock
    data object Divider : LlmBlock
    data class Table(val headers: List<String>, val alignments: List<TableAlign>, val rows: List<List<String>>) : LlmBlock
    data class Code(val text: String, val language: String = "", val closed: Boolean = true) : LlmBlock
}

@Composable fun LlmMarkdown(text: String, modifier: Modifier = Modifier, color: Color = OmniColors.Ink) {
    val blocks = remember(text) { parseBlocks(text) }
    val context = LocalContext.current
    var fullScreenHtml by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }

    Column(modifier = modifier) {
        blocks.forEachIndexed { idx, block ->
            if (idx > 0) {
                val prev = blocks[idx - 1]
                val gap = when {
                    block is LlmBlock.Heading -> 14.dp
                    prev is LlmBlock.Heading -> 4.dp
                    prev is LlmBlock.ListItem && block is LlmBlock.ListItem -> 5.dp
                    block is LlmBlock.Divider || prev is LlmBlock.Divider -> 6.dp
                    else -> 10.dp
                }
                Spacer(Modifier.height(gap))
            }
            when (block) {
                is LlmBlock.Paragraph -> if (block.text.isNotBlank()) {
                    SelectionContainer {
                        InlineMarkdown(block.text, color, MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp))
                    }
                }
                is LlmBlock.Heading -> SelectionContainer {
                    val headingStyle = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold, lineHeight = 26.sp)
                        2 -> MaterialTheme.typography.titleMedium.copy(fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 23.sp)
                        3 -> MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 21.sp)
                        else -> MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 21.sp)
                    }
                    InlineMarkdown(block.text, color, headingStyle)
                }
                is LlmBlock.ListItem -> SelectionContainer {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = (block.indentLevel * 16).dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = block.marker,
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium)
                        )
                        Box(Modifier.weight(1f)) {
                            InlineMarkdown(block.text, color, MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 22.sp))
                        }
                    }
                }
                is LlmBlock.Blockquote -> SelectionContainer {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                            Box(
                                Modifier
                                    .width(3.dp)
                                    .fillMaxHeight()
                                    .background(OmniColors.Accent.copy(alpha = 0.55f), RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp))
                            )
                            Box(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
                                InlineMarkdown(block.text, OmniColors.Ink.copy(alpha = 0.9f), MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 20.sp))
                            }
                        }
                    }
                }
                is LlmBlock.Divider -> HorizontalDivider(
                    thickness = 0.6.dp,
                    color = OmniColors.Line,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                )
                is LlmBlock.Table -> MarkdownTableCard(block, color)
                is LlmBlock.Code -> {
                    val htmlKind = detectRenderableHtmlKind(block.language, block.text)
                    if (htmlKind != null) {
                        val isSvg = htmlKind == "svg"
                        val title = extractHtmlTitle(block.text) ?: if (isSvg) "SVG 图形预览" else "HTML 页面预览"
                        InlineHtmlPreviewCard(
                            cardKey = "${idx}_${htmlKind}_${block.closed}",
                            title = title,
                            rawSource = block.text,
                            isSvg = isSvg,
                            closed = block.closed,
                            onCopy = { copyPlainText(context, block.text) },
                            onExpandFullScreen = { fullScreenHtml = Triple(title, block.text, isSvg) }
                        )
                    } else {
                        CodeBlockCard(code = block.text, language = block.language, onCopy = { copyPlainText(context, block.text) })
                    }
                }
            }
        }
    }

    fullScreenHtml?.let { (title, src, isSvg) ->
        InlineHtmlPreviewSheet(
            title = title,
            rawSource = src,
            isSvg = isSvg,
            onCopy = { copyPlainText(context, src) },
            onDismiss = { fullScreenHtml = null }
        )
    }
}

@Composable
private fun MarkdownTableCard(table: LlmBlock.Table, color: Color) {
    val colCount = maxOf(table.headers.size, table.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
    val colWidths = remember(table) {
        List(colCount) { col ->
            val maxChars = maxOf(
                table.headers.getOrNull(col)?.length ?: 0,
                table.rows.maxOfOrNull { row ->
                    row.getOrNull(col)?.split('\n')?.maxOfOrNull { it.length } ?: 0
                } ?: 0
            )
            when {
                maxChars <= 4 -> 58.dp
                maxChars <= 10 -> 108.dp
                maxChars <= 20 -> 164.dp
                else -> 220.dp
            }
        }
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.6.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val minTableWidth = maxWidth
            SelectionContainer {
                Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    Row(
                        modifier = Modifier.widthIn(min = minTableWidth).background(OmniColors.Field).padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for (c in 0 until colCount) {
                            val align = table.alignments.getOrNull(c) ?: TableAlign.Left
                            Box(Modifier.width(colWidths[c]).padding(horizontal = 10.dp, vertical = 8.dp)) {
                                InlineMarkdown(
                                    text = table.headers.getOrNull(c).orEmpty(),
                                    color = color,
                                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 19.sp),
                                    textAlign = align.toTextAlign()
                                )
                            }
                        }
                    }
                    table.rows.forEachIndexed { rIdx, row ->
                        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line, modifier = Modifier.widthIn(min = minTableWidth))
                        val rowBg = if (rIdx % 2 == 1) OmniColors.Field.copy(alpha = 0.35f) else Color.Transparent
                        Row(
                            modifier = Modifier.widthIn(min = minTableWidth).background(rowBg).padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            for (c in 0 until colCount) {
                                val align = table.alignments.getOrNull(c) ?: TableAlign.Left
                                Box(Modifier.width(colWidths[c]).padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    InlineMarkdown(
                                        text = row.getOrNull(c).orEmpty(),
                                        color = color,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 19.sp),
                                        textAlign = align.toTextAlign()
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun TableAlign.toTextAlign(): TextAlign = when (this) {
    TableAlign.Left -> TextAlign.Start
    TableAlign.Center -> TextAlign.Center
    TableAlign.Right -> TextAlign.End
}

@Composable
private fun CodeBlockCard(code: String, language: String, onCopy: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (language.isNotBlank() || code.length > 40) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = language.ifBlank { "code" }.lowercase(Locale.US),
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onCopy, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "复制代码", tint = OmniColors.Dim, modifier = Modifier.size(15.dp))
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SelectionContainer {
                Text(
                    text = code,
                    color = OmniColors.Ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp)
                )
            }
        }
    }
}

@Composable
private fun InlineHtmlPreviewCard(
    cardKey: String,
    title: String,
    rawSource: String,
    isSvg: Boolean,
    closed: Boolean,
    onCopy: () -> Unit,
    onExpandFullScreen: () -> Unit
) {
    var showSource by remember(cardKey) { mutableStateOf(!closed) }
    var reloadNonce by remember(cardKey) { mutableIntStateOf(0) }
    LaunchedEffect(closed) { if (closed) showSource = false }
    val htmlDocument = remember(rawSource, isSvg) {
        buildSandboxedHtml(rawSource, if (isSvg) "image/svg+xml" else "text/html", if (isSvg) "inline.svg" else "inline.html")
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.6.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (isSvg) Icons.Outlined.AutoAwesomeMosaic else Icons.Outlined.Web,
                    contentDescription = null,
                    tint = OmniColors.Accent,
                    modifier = Modifier.size(16.dp)
                )
                Column(Modifier.weight(1f)) {
                    Text(title, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, maxLines = 1)
                    Text(
                        text = when {
                            !closed -> "代码生成中，完成后自动渲染…"
                            showSource -> if (isSvg) "SVG 源码" else "HTML 源码"
                            else -> "离线沙盒实时预览"
                        },
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                TextButton(
                    onClick = { showSource = !showSource },
                    enabled = closed,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text(if (showSource) "预览" else "源码", style = MaterialTheme.typography.labelSmall, color = OmniColors.Accent)
                }
                if (!showSource && closed) {
                    IconButton(onClick = { reloadNonce++ }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "刷新", tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = onExpandFullScreen, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.OpenInFull, contentDescription = "全屏交互", tint = OmniColors.Ink, modifier = Modifier.size(16.dp))
                    }
                }
                IconButton(onClick = onCopy, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "复制", tint = OmniColors.Dim, modifier = Modifier.size(15.dp))
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            if (showSource) {
                SelectionContainer {
                    Text(
                        text = rawSource.take(16_000),
                        color = OmniColors.Ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 80.dp, max = 260.dp)
                            .background(OmniColors.Field)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp)
                    )
                }
            } else {
                SandboxedHtmlWebView(
                    htmlDocument = htmlDocument,
                    reloadNonce = reloadNonce,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp))
                )
            }
        }
    }
}

private fun copyPlainText(context: Context, text: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("code", text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun InlineMarkdown(
    text: String,
    color: Color,
    style: TextStyle,
    textAlign: TextAlign = TextAlign.Unspecified
) {
    val codeBackground = OmniColors.Selected
    val linkColor = OmniColors.Accent
    val mutedColor = OmniColors.Muted
    Text(
        text = remember(text, codeBackground, linkColor, mutedColor) {
            inlineMarkdown(text, codeBackground, linkColor, mutedColor)
        },
        style = style.copy(color = color),
        textAlign = textAlign,
        modifier = if (textAlign != TextAlign.Unspecified) Modifier.fillMaxWidth() else Modifier
    )
}

private val HeadingPattern = Regex("^(#{1,6})\\s+(.+?)(?:\\s+#+\\s*)?$")
private val DividerPattern = Regex("^(?:[-*_]\\s*){3,}$")
private val TaskBulletPattern = Regex("^(\\s*)[-+*]\\s+\\[([ xX])]\\s+(.+)$")
private val BulletPattern = Regex("^(\\s*)(?:[-+*]|•)\\s+(.+)$")
private val NumberedPattern = Regex("^(\\s*)(\\d+[.)])\\s+(.+)$")
private val TableSeparatorPattern = Regex("^\\|?(?:\\s*:?-{2,}:?\\s*\\|)+(?:\\s*:?-{2,}:?\\s*\\|?)?$")
private val HtmlBreakPattern = Regex("(?i)<br\\s*/?>")
private val HtmlTitlePattern = Regex("(?is)<title[^>]*>([^<]{1,64})</title>")
private val ToolCallClosedPattern = Regex("(?is)<tool_call>.*?</tool_call>")
private val FunctionClosedPattern = Regex("(?is)<function=[^>]+>.*?</function>")
private val ToolCallUnclosedPattern = Regex("(?is)(?:<tool_call>|<function=|<parameter=|\\bfunction=[A-Za-z0-9_.-]+>).*$")

// Single-pass inline markdown tokenizer (code, links, bold-italic, bold, strike, italic, escaped chars).
private val InlineMarkdownPattern = Regex(
    "`([^`\\n]+)`" +
        "|\\[([^\\]\\n]+)\\]\\((https?://[^)\\s]+)\\)" +
        "|\\*\\*\\*([^\\n]+?)\\*\\*\\*" +
        "|\\*\\*([^\\n]+?)\\*\\*" +
        "|__([^_\\n]+?)__" +
        "|~~([^~\\n]+?)~~" +
        "|(?<![*\\w])\\*([^\\s*](?:[^*\\n]*?[^\\s*])?)\\*(?![*\\w])" +
        "|\\\\([\\\\`*_{}\\[\\]()#+\\-.!|~])"
)

/**
 * Strips any residual raw `<tool_call>` / `<function=...>` / `<parameter=...>` markup so internal
 * tool invocation XML is never exposed visually in chat bubbles. Pure-JVM testable.
 */
internal fun stripResidualToolMarkup(raw: String): String {
    if (!raw.contains("tool_call", ignoreCase = true) &&
        !raw.contains("function=", ignoreCase = true) &&
        !raw.contains("<parameter=", ignoreCase = true)
    ) {
        return raw
    }
    var cleaned = ToolCallClosedPattern.replace(raw, "")
    cleaned = FunctionClosedPattern.replace(cleaned, "")
    cleaned = ToolCallUnclosedPattern.replace(cleaned, "")
    return cleaned.replace(Regex("\n{3,}"), "\n\n").trim()
}

internal fun normalizeInlineBreaks(text: String): String = HtmlBreakPattern.replace(text, "\n")

private fun splitTableCells(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.substring(1)
    if (s.endsWith("|")) s = s.substring(0, s.length - 1)
    val cells = mutableListOf<String>()
    val cur = StringBuilder()
    var escaped = false
    for (ch in s) {
        if (escaped) {
            cur.append(ch); escaped = false
        } else if (ch == '\\') {
            escaped = true
        } else if (ch == '|') {
            cells += normalizeInlineBreaks(cur.toString().trim())
            cur.setLength(0)
        } else {
            cur.append(ch)
        }
    }
    cells += normalizeInlineBreaks(cur.toString().trim())
    return cells
}

private fun parseTableAlignments(sepLine: String): List<TableAlign> =
    splitTableCells(sepLine).map { cell ->
        val t = cell.trim()
        when {
            t.startsWith(":") && t.endsWith(":") -> TableAlign.Center
            t.endsWith(":") -> TableAlign.Right
            else -> TableAlign.Left
        }
    }

/**
 * Determines whether a fenced or bare code block should be rendered natively in Bako's offline
 * sandboxed HTML/SVG previewer. Pure-JVM testable.
 */
internal fun detectRenderableHtmlKind(language: String, code: String): String? {
    val lang = language.trim().lowercase(Locale.US)
    val trimmed = code.trim()
    if (trimmed.length < 16) return null
    val low = trimmed.lowercase(Locale.US)
    if (lang == "svg" || (lang == "xml" && low.contains("<svg") && low.contains("</svg>"))) {
        return if (low.contains("<svg")) "svg" else null
    }
    if (lang == "html" || lang == "htm") {
        return if (low.contains("<") && low.contains(">")) "html" else null
    }
    if (lang.isEmpty()) {
        if (low.startsWith("<svg") && low.contains("</svg>")) return "svg"
        if ((low.startsWith("<!doctype html") || low.startsWith("<html")) && (low.contains("</html>") || low.contains("</body>"))) return "html"
    }
    return null
}

internal fun extractHtmlTitle(raw: String): String? =
    HtmlTitlePattern.find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

internal fun parseBlocks(text: String): List<LlmBlock> {
    val sanitized = stripResidualToolMarkup(text)
    val result = mutableListOf<LlmBlock>()
    val paragraph = mutableListOf<String>()
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            val joined = normalizeInlineBreaks(paragraph.joinToString("\n")).trim()
            if (joined.isNotEmpty()) result += LlmBlock.Paragraph(joined)
            paragraph.clear()
        }
    }
    val lines = sanitized.replace("\r\n", "\n").split('\n')
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val trimmedStart = line.trimStart()
        val trimmed = line.trim()
        val fenceMarker = when {
            trimmedStart.startsWith("```") -> "```"
            trimmedStart.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (fenceMarker != null) {
            flushParagraph()
            val lang = trimmedStart.removePrefix(fenceMarker).trim().substringBefore(' ').substringBefore('\t')
            val code = mutableListOf<String>()
            index++
            var closed = false
            while (index < lines.size) {
                if (lines[index].trimStart().startsWith(fenceMarker)) { closed = true; break }
                code += lines[index]
                index++
            }
            result += LlmBlock.Code(text = code.joinToString("\n"), language = lang, closed = closed)
        } else if (trimmedStart.startsWith("<!DOCTYPE html", ignoreCase = true) || trimmedStart.startsWith("<html", ignoreCase = true)) {
            flushParagraph()
            val htmlLines = mutableListOf(line)
            var closed = line.contains("</html>", ignoreCase = true)
            while (!closed && index + 1 < lines.size) {
                index++
                htmlLines += lines[index]
                if (lines[index].contains("</html>", ignoreCase = true)) closed = true
            }
            result += LlmBlock.Code(text = htmlLines.joinToString("\n"), language = "html", closed = closed)
        } else if (trimmedStart.startsWith("<svg", ignoreCase = true)) {
            flushParagraph()
            val svgLines = mutableListOf(line)
            var closed = line.contains("</svg>", ignoreCase = true)
            while (!closed && index + 1 < lines.size) {
                index++
                svgLines += lines[index]
                if (lines[index].contains("</svg>", ignoreCase = true)) closed = true
            }
            result += LlmBlock.Code(text = svgLines.joinToString("\n"), language = "svg", closed = closed)
        } else if (trimmed.contains('|') && index + 1 < lines.size && TableSeparatorPattern.matches(lines[index + 1].trim())) {
            flushParagraph()
            val headers = splitTableCells(trimmed)
            val alignments = parseTableAlignments(lines[index + 1].trim())
            index += 2
            val rows = mutableListOf<List<String>>()
            while (index < lines.size) {
                val rTrim = lines[index].trim()
                if (rTrim.isEmpty() || !rTrim.contains('|')) {
                    index--
                    break
                }
                rows += splitTableCells(rTrim)
                index++
            }
            result += LlmBlock.Table(headers = headers, alignments = alignments, rows = rows)
        } else if (trimmedStart.startsWith(">")) {
            flushParagraph()
            val quoteLines = mutableListOf<String>()
            while (index < lines.size && lines[index].trimStart().startsWith(">")) {
                var q = lines[index].trimStart()
                while (q.startsWith(">")) {
                    q = q.removePrefix(">").trimStart()
                }
                quoteLines += q
                index++
            }
            index--
            val body = normalizeInlineBreaks(quoteLines.joinToString("\n")).trim()
            if (body.isNotEmpty()) result += LlmBlock.Blockquote(body)
        } else if (trimmed.isEmpty()) {
            flushParagraph()
        } else if (DividerPattern.matches(trimmed)) {
            flushParagraph()
            result += LlmBlock.Divider
        } else {
            val heading = HeadingPattern.find(trimmed)
            val task = TaskBulletPattern.find(line)
            val bullet = BulletPattern.find(line)
            val numbered = NumberedPattern.find(line)
            when {
                heading != null -> {
                    flushParagraph()
                    result += LlmBlock.Heading(normalizeInlineBreaks(heading.groupValues[2].trim()), heading.groupValues[1].length)
                }
                task != null -> {
                    flushParagraph()
                    val indent = (task.groupValues[1].length / 2).coerceIn(0, 3)
                    val checked = task.groupValues[2].equals("x", ignoreCase = true)
                    result += LlmBlock.ListItem(normalizeInlineBreaks(task.groupValues[3].trim()), if (checked) "☑" else "☐", indent)
                }
                bullet != null -> {
                    flushParagraph()
                    val indent = (bullet.groupValues[1].length / 2).coerceIn(0, 3)
                    result += LlmBlock.ListItem(normalizeInlineBreaks(bullet.groupValues[2].trim()), if (indent == 0) "•" else "◦", indent)
                }
                numbered != null -> {
                    flushParagraph()
                    val indent = (numbered.groupValues[1].length / 2).coerceIn(0, 3)
                    result += LlmBlock.ListItem(normalizeInlineBreaks(numbered.groupValues[3].trim()), numbered.groupValues[2], indent)
                }
                else -> paragraph += line
            }
        }
        index++
    }
    flushParagraph()
    return result.ifEmpty { listOf(LlmBlock.Paragraph("")) }
}

internal fun inlineMarkdown(
    text: String,
    codeBackground: Color,
    linkColor: Color,
    mutedColor: Color = Color.Gray
): AnnotatedString {
    val builder = AnnotatedString.Builder()
    appendInlineStyled(builder, normalizeInlineBreaks(text), codeBackground, linkColor, mutedColor)
    return builder.toAnnotatedString()
}

private fun appendInlineStyled(
    builder: AnnotatedString.Builder,
    text: String,
    codeBackground: Color,
    linkColor: Color,
    mutedColor: Color
) {
    var cursor = 0
    InlineMarkdownPattern.findAll(text).forEach { match ->
        if (match.range.first > cursor) {
            builder.append(text.substring(cursor, match.range.first))
        }
        val code = match.groups[1]
        val linkLabel = match.groups[2]
        val linkUrl = match.groups[3]
        val boldItalic = match.groups[4]
        val boldStar = match.groups[5]
        val boldUnder = match.groups[6]
        val strike = match.groups[7]
        val italic = match.groups[8]
        val escaped = match.groups[9]
        when {
            code != null -> {
                val start = builder.length
                builder.append(" ${code.value} ")
                builder.addStyle(
                    SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, background = codeBackground),
                    start,
                    builder.length
                )
            }
            linkLabel != null && linkUrl != null -> {
                builder.withLink(LinkAnnotation.Url(linkUrl.value)) {
                    withStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)) {
                        append(linkLabel.value)
                    }
                }
            }
            boldItalic != null -> {
                val start = builder.length
                appendInlineStyled(builder, boldItalic.value, codeBackground, linkColor, mutedColor)
                builder.addStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontStyle = FontStyle.Italic), start, builder.length)
            }
            boldStar != null || boldUnder != null -> {
                val inner = (boldStar ?: boldUnder)!!.value
                val start = builder.length
                appendInlineStyled(builder, inner, codeBackground, linkColor, mutedColor)
                builder.addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), start, builder.length)
            }
            strike != null -> {
                val start = builder.length
                appendInlineStyled(builder, strike.value, codeBackground, linkColor, mutedColor)
                builder.addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = mutedColor), start, builder.length)
            }
            italic != null -> {
                val start = builder.length
                appendInlineStyled(builder, italic.value, codeBackground, linkColor, mutedColor)
                builder.addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, builder.length)
            }
            escaped != null -> builder.append(escaped.value)
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        builder.append(text.substring(cursor))
    }
}
