package com.tiggy.bako.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

sealed interface ShareCardBlock {
    data class Heading(val text: String, val level: Int) : ShareCardBlock
    data class Paragraph(val text: String) : ShareCardBlock
    data class BulletItem(val marker: String, val text: String) : ShareCardBlock
    data class CodeBlock(val language: String, val code: String) : ShareCardBlock
}

/**
 * Quiet, restrained iOS-aesthetic Android [Bitmap] + [Canvas] share card renderer for chat replies.
 *
 * Produces crisp 1080px-wide PNG cards with neutral light/dark surfaces, hairline borders,
 * clean typography, subtle monospace code containers, optional user prompt quote header, and
 * minimal metadata footer — zero gradients, glow blobs, or decorative badges.
 */
object ShareCardRenderer {
    const val CARD_WIDTH_PX = 1080
    private const val OUTER_MARGIN_PX = 48f
    private const val CARD_CORNER_RADIUS_PX = 32f
    private const val CARD_PADDING_H_PX = 56f
    private const val CARD_PADDING_V_PX = 56f
    private const val MIN_HEIGHT_PX = 520
    private const val MAX_HEIGHT_PX = 5600
    private const val MAX_PROMPT_LINES = 6
    private const val MAX_CODE_LINES = 36
    private const val SHARE_CARDS_DIR = "share-cards"
    private const val MAX_RETAINED_CARDS = 12

    private val HEADING_REGEX = Regex("^(#{1,4})\\s+(.+)$")
    private val BULLET_REGEX = Regex("^[-*+]\\s+(.+)$")
    private val NUMBERED_REGEX = Regex("^(\\d+[.)])\\s+(.+)$")
    private val HORIZONTAL_RULE_REGEX = Regex("^([-*_])\\1{2,}$")
    private val IMAGE_REGEX = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
    private val LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val BOLD_ASTERISK_REGEX = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_UNDERSCORE_REGEX = Regex("(?<![A-Za-z0-9])__(.+?)__(?![A-Za-z0-9])")
    private val ITALIC_ASTERISK_REGEX = Regex("(?<!\\*)\\*([^*\n]+)\\*(?!\\*)")
    private val ITALIC_UNDERSCORE_REGEX = Regex("(?<![A-Za-z0-9_])_([^_\n]+)_(?![A-Za-z0-9_])")
    private val STRIKETHROUGH_REGEX = Regex("~~(.+?)~~")
    private val INLINE_CODE_REGEX = Regex("`([^`\n]+)`")

    private data class CardPalette(
        val canvasBg: Int,
        val cardBg: Int,
        val border: Int,
        val ink: Int,
        val secondaryInk: Int,
        val mutedInk: Int,
        val blockBg: Int,
        val quoteRail: Int,
        val codeInk: Int
    )

    private sealed interface MeasuredCardItem {
        val topGap: Float
        val height: Float

        data class HeadingItem(val layout: StaticLayout, override val topGap: Float) : MeasuredCardItem {
            override val height: Float get() = layout.height.toFloat()
        }

        data class ParagraphItem(val layout: StaticLayout, override val topGap: Float) : MeasuredCardItem {
            override val height: Float get() = layout.height.toFloat()
        }

        data class BulletMeasured(
            val marker: String,
            val indentPx: Float,
            val layout: StaticLayout,
            override val topGap: Float
        ) : MeasuredCardItem {
            override val height: Float get() = layout.height.toFloat()
        }

        data class CodeMeasured(
            val language: String,
            val layout: StaticLayout,
            val boxHeight: Float,
            override val topGap: Float
        ) : MeasuredCardItem {
            override val height: Float get() = boxHeight
        }
    }

    private val LightCardPalette = CardPalette(
        canvasBg = 0xFFF7F7F8.toInt(),
        cardBg = 0xFFFFFFFF.toInt(),
        border = 0xFFE5E5EA.toInt(),
        ink = 0xFF111111.toInt(),
        secondaryInk = 0xFF3A3A3C.toInt(),
        mutedInk = 0xFF6E6E73.toInt(),
        blockBg = 0xFFF2F2F7.toInt(),
        quoteRail = 0xFFC7C7CC.toInt(),
        codeInk = 0xFF1C1C1E.toInt()
    )

    private val DarkCardPalette = CardPalette(
        canvasBg = 0xFF111214.toInt(),
        cardBg = 0xFF18191C.toInt(),
        border = 0xFF2C2C2E.toInt(),
        ink = 0xFFF2F2F7.toInt(),
        secondaryInk = 0xFFC7C7CC.toInt(),
        mutedInk = 0xFF6E6E73.toInt(),
        blockBg = 0xFF202226.toInt(),
        quoteRail = 0xFF48484A.toInt(),
        codeInk = 0xFFE5E5EA.toInt()
    )

    /**
     * Parses Markdown into clean display blocks (headings, paragraphs, bullet/numbered items,
     * and fenced code blocks) while stripping inline Markdown markup cleanly.
     */
    fun parseShareCardBlocks(markdown: String): List<ShareCardBlock> {
        val normalized = markdown.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()

        val blocks = mutableListOf<ShareCardBlock>()
        val paragraphLines = mutableListOf<String>()
        val lines = normalized.split('\n')

        fun flushParagraph() {
            if (paragraphLines.isNotEmpty()) {
                val joined = paragraphLines.joinToString("\n").trim()
                if (joined.isNotEmpty()) {
                    blocks += ShareCardBlock.Paragraph(stripInlineMarkdown(joined))
                }
                paragraphLines.clear()
            }
        }

        var i = 0
        while (i < lines.size) {
            val rawLine = lines[i]
            val trimmed = rawLine.trim()

            // Fenced code block (```lang ... ```)
            if (trimmed.startsWith("```")) {
                flushParagraph()
                val lang = trimmed.removePrefix("```").trim().take(24)
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines += lines[i]
                    i++
                }
                if (i < lines.size) i++ // consume closing fence
                val codeText = codeLines.joinToString("\n").trimEnd()
                if (codeText.isNotEmpty()) {
                    blocks += ShareCardBlock.CodeBlock(language = lang, code = codeText)
                }
                continue
            }

            if (trimmed.isEmpty() || HORIZONTAL_RULE_REGEX.matches(trimmed)) {
                flushParagraph()
                i++
                continue
            }

            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                flushParagraph()
                val level = headingMatch.groupValues[1].length
                val text = stripInlineMarkdown(headingMatch.groupValues[2].trim())
                if (text.isNotEmpty()) {
                    blocks += ShareCardBlock.Heading(text = text, level = level)
                }
                i++
                continue
            }

            val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
            if (bulletMatch != null) {
                flushParagraph()
                val text = stripInlineMarkdown(bulletMatch.groupValues[1].trim())
                if (text.isNotEmpty()) {
                    blocks += ShareCardBlock.BulletItem(marker = "•", text = text)
                }
                i++
                continue
            }

            val numberedMatch = NUMBERED_REGEX.matchEntire(trimmed)
            if (numberedMatch != null) {
                flushParagraph()
                val marker = numberedMatch.groupValues[1]
                val text = stripInlineMarkdown(numberedMatch.groupValues[2].trim())
                if (text.isNotEmpty()) {
                    blocks += ShareCardBlock.BulletItem(marker = marker, text = text)
                }
                i++
                continue
            }

            // Blockquote lines fold neatly into clean paragraph text without raw '>' markers.
            val cleanedLine = if (trimmed.startsWith(">")) {
                trimmed.removePrefix(">").trimStart()
            } else {
                trimmed
            }
            if (cleanedLine.isNotEmpty()) {
                paragraphLines += cleanedLine
            }
            i++
        }
        flushParagraph()
        return blocks
    }

    /** Strips Markdown syntax while preserving readable paragraphs, bullets, and code bodies. */
    fun stripMarkdownForCard(markdown: String): String {
        val blocks = parseShareCardBlocks(markdown)
        if (blocks.isEmpty()) return ""
        return blocks.joinToString("\n\n") { block ->
            when (block) {
                is ShareCardBlock.Heading -> block.text
                is ShareCardBlock.Paragraph -> block.text
                is ShareCardBlock.BulletItem -> "${block.marker} ${block.text}"
                is ShareCardBlock.CodeBlock -> block.code
            }
        }
    }

    internal fun stripInlineMarkdown(text: String): String {
        var out = text
        out = IMAGE_REGEX.replace(out) { m -> m.groupValues[1] }
        out = LINK_REGEX.replace(out) { m -> m.groupValues[1] }
        out = INLINE_CODE_REGEX.replace(out) { m -> m.groupValues[1] }
        out = BOLD_ASTERISK_REGEX.replace(out) { m -> m.groupValues[1] }
        out = BOLD_UNDERSCORE_REGEX.replace(out) { m -> m.groupValues[1] }
        out = STRIKETHROUGH_REGEX.replace(out) { m -> m.groupValues[1] }
        out = ITALIC_ASTERISK_REGEX.replace(out) { m -> m.groupValues[1] }
        out = ITALIC_UNDERSCORE_REGEX.replace(out) { m -> m.groupValues[1] }
        return out.trim()
    }

    /**
     * Renders a clean 1080px-wide PNG reply card into `<cacheDir>/share-cards/bako-card-<ts>.png`.
     */
    fun renderReplyShareCardToPng(
        context: Context,
        replyMarkdown: String,
        promptText: String? = null,
        modelName: String? = null,
        darkTheme: Boolean = false,
        timestampMs: Long = System.currentTimeMillis()
    ): File {
        val palette = if (darkTheme) DarkCardPalette else LightCardPalette
        val contentWidth = (CARD_WIDTH_PX - OUTER_MARGIN_PX * 2f - CARD_PADDING_H_PX * 2f).toInt()

        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 33f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subHeadingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 29f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.ink
            textSize = 28f
            typeface = Typeface.SANS_SERIF
        }
        val bulletMarkerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.mutedInk
            textSize = 28f
            typeface = Typeface.SANS_SERIF
        }
        val promptPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.secondaryInk
            textSize = 25f
            typeface = Typeface.SANS_SERIF
        }
        val codeLangPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.mutedInk
            textSize = 20f
            typeface = Typeface.SANS_SERIF
        }
        val codePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.codeInk
            textSize = 22f
            typeface = Typeface.MONOSPACE
        }
        val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.mutedInk
            textSize = 22f
            typeface = Typeface.SANS_SERIF
        }

        val cleanPrompt = promptText?.trim()?.takeIf { it.isNotEmpty() }?.let(::stripInlineMarkdown)
        val promptLayout = cleanPrompt?.let {
            buildStaticLayout(
                text = it,
                paint = promptPaint,
                widthPx = contentWidth - 48,
                lineSpacingMult = 1.38f,
                maxLines = MAX_PROMPT_LINES
            )
        }

        val blocks = parseShareCardBlocks(replyMarkdown).ifEmpty {
            listOf(ShareCardBlock.Paragraph(replyMarkdown.trim().ifEmpty { "—" }))
        }

        val footerText = buildFooterText(modelName, timestampMs)
        val footerLayout = buildStaticLayout(footerText, footerPaint, contentWidth, lineSpacingMult = 1.2f, maxLines = 1)
        val footerBlockHeight = 36f + 1f + 24f + footerLayout.height.toFloat()

        // Measure prompt block if present.
        val promptBoxPaddingV = 22f
        val promptSectionHeight = if (promptLayout != null) {
            promptLayout.height.toFloat() + promptBoxPaddingV * 2f + 28f + 1f + 28f
        } else {
            0f
        }

        // Measure body blocks while keeping total height safely inside MAX_HEIGHT_PX.
        val maxBodyBudget = (MAX_HEIGHT_PX - OUTER_MARGIN_PX * 2f - CARD_PADDING_V_PX * 2f - promptSectionHeight - footerBlockHeight)
            .coerceAtLeast(320f)

        val measuredItems = mutableListOf<MeasuredCardItem>()
        var accumulatedBodyHeight = 0f
        var truncated = false

        for ((index, block) in blocks.withIndex()) {
            val isFirst = index == 0
            val item: MeasuredCardItem = when (block) {
                is ShareCardBlock.Heading -> {
                    val paint = if (block.level <= 2) headingPaint else subHeadingPaint
                    val layout = buildStaticLayout(block.text, paint, contentWidth, lineSpacingMult = 1.28f)
                    MeasuredCardItem.HeadingItem(layout, topGap = if (isFirst) 0f else 28f)
                }
                is ShareCardBlock.Paragraph -> {
                    val layout = buildStaticLayout(block.text, bodyPaint, contentWidth, lineSpacingMult = 1.44f)
                    MeasuredCardItem.ParagraphItem(layout, topGap = if (isFirst) 0f else 22f)
                }
                is ShareCardBlock.BulletItem -> {
                    val indent = max(34f, bulletMarkerPaint.measureText(block.marker) + 14f)
                    val layout = buildStaticLayout(
                        block.text,
                        bodyPaint,
                        (contentWidth - ceil(indent).toInt()).coerceAtLeast(120),
                        lineSpacingMult = 1.42f
                    )
                    val prevWasBullet = index > 0 && blocks[index - 1] is ShareCardBlock.BulletItem
                    MeasuredCardItem.BulletMeasured(
                        marker = block.marker,
                        indentPx = indent,
                        layout = layout,
                        topGap = when {
                            isFirst -> 0f
                            prevWasBullet -> 12f
                            else -> 20f
                        }
                    )
                }
                is ShareCardBlock.CodeBlock -> {
                    val codeInnerPadH = 24f
                    val codeInnerPadV = 20f
                    val langHeaderH = if (block.language.isNotBlank()) 30f else 0f
                    val layout = buildStaticLayout(
                        text = block.code,
                        paint = codePaint,
                        widthPx = (contentWidth - (codeInnerPadH * 2f).toInt()).coerceAtLeast(120),
                        lineSpacingMult = 1.38f,
                        maxLines = MAX_CODE_LINES
                    )
                    val boxH = codeInnerPadV * 2f + langHeaderH + layout.height.toFloat()
                    MeasuredCardItem.CodeMeasured(
                        language = block.language,
                        layout = layout,
                        boxHeight = boxH,
                        topGap = if (isFirst) 0f else 24f
                    )
                }
            }

            val nextHeight = accumulatedBodyHeight + item.topGap + item.height
            if (nextHeight > maxBodyBudget - 44f && measuredItems.isNotEmpty()) {
                truncated = true
                break
            }
            measuredItems += item
            accumulatedBodyHeight = nextHeight
        }

        val truncationLayout = if (truncated) {
            buildStaticLayout("…", footerPaint, contentWidth, lineSpacingMult = 1.2f, maxLines = 1)
        } else null
        val truncationExtra = if (truncationLayout != null) 16f + truncationLayout.height.toFloat() else 0f

        val cardContentHeight = promptSectionHeight + accumulatedBodyHeight + truncationExtra + footerBlockHeight
        val rawTotalHeight = ceil(OUTER_MARGIN_PX * 2f + CARD_PADDING_V_PX * 2f + cardContentHeight).toInt()
        val totalHeight = rawTotalHeight.coerceIn(MIN_HEIGHT_PX, MAX_HEIGHT_PX)

        val bitmap = Bitmap.createBitmap(CARD_WIDTH_PX, totalHeight, Bitmap.Config.ARGB_8888)
        val outDir = File(context.applicationContext.cacheDir, SHARE_CARDS_DIR).apply { mkdirs() }
        val outFile = File(outDir, "bako-card-$timestampMs.png")

        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(palette.canvasBg)

            val cardRect = RectF(
                OUTER_MARGIN_PX,
                OUTER_MARGIN_PX,
                CARD_WIDTH_PX - OUTER_MARGIN_PX,
                totalHeight - OUTER_MARGIN_PX
            )
            val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = palette.cardBg
            }
            val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.5f
                color = palette.border
            }
            canvas.drawRoundRect(cardRect, CARD_CORNER_RADIUS_PX, CARD_CORNER_RADIUS_PX, cardFillPaint)
            canvas.drawRoundRect(cardRect, CARD_CORNER_RADIUS_PX, CARD_CORNER_RADIUS_PX, hairlinePaint)

            val contentLeft = OUTER_MARGIN_PX + CARD_PADDING_H_PX
            val contentRight = CARD_WIDTH_PX - OUTER_MARGIN_PX - CARD_PADDING_H_PX
            var cursorY = OUTER_MARGIN_PX + CARD_PADDING_V_PX

            // Optional user prompt quote header
            if (promptLayout != null) {
                val quoteBoxHeight = promptLayout.height.toFloat() + promptBoxPaddingV * 2f
                val quoteRect = RectF(contentLeft, cursorY, contentRight, cursorY + quoteBoxHeight)
                val blockFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = palette.blockBg
                }
                canvas.drawRoundRect(quoteRect, 18f, 18f, blockFillPaint)

                val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = palette.quoteRail
                }
                val railRect = RectF(
                    contentLeft + 18f,
                    cursorY + 18f,
                    contentLeft + 23f,
                    cursorY + quoteBoxHeight - 18f
                )
                canvas.drawRoundRect(railRect, 2.5f, 2.5f, railPaint)

                canvas.save()
                canvas.translate(contentLeft + 38f, cursorY + promptBoxPaddingV)
                promptLayout.draw(canvas)
                canvas.restore()

                cursorY += quoteBoxHeight + 28f
                canvas.drawLine(contentLeft, cursorY, contentRight, cursorY, hairlinePaint)
                cursorY += 29f
            }

            // Assistant reply body blocks
            val codeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = palette.blockBg
            }
            val codeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1f
                color = palette.border
            }

            for (item in measuredItems) {
                cursorY += item.topGap
                when (item) {
                    is MeasuredCardItem.HeadingItem -> {
                        canvas.save()
                        canvas.translate(contentLeft, cursorY)
                        item.layout.draw(canvas)
                        canvas.restore()
                    }
                    is MeasuredCardItem.ParagraphItem -> {
                        canvas.save()
                        canvas.translate(contentLeft, cursorY)
                        item.layout.draw(canvas)
                        canvas.restore()
                    }
                    is MeasuredCardItem.BulletMeasured -> {
                        val baseline = cursorY + item.layout.getLineBaseline(0).toFloat()
                        canvas.drawText(item.marker, contentLeft, baseline, bulletMarkerPaint)
                        canvas.save()
                        canvas.translate(contentLeft + item.indentPx, cursorY)
                        item.layout.draw(canvas)
                        canvas.restore()
                    }
                    is MeasuredCardItem.CodeMeasured -> {
                        val boxRect = RectF(contentLeft, cursorY, contentRight, cursorY + item.boxHeight)
                        canvas.drawRoundRect(boxRect, 16f, 16f, codeFillPaint)
                        canvas.drawRoundRect(boxRect, 16f, 16f, codeBorderPaint)
                        var innerY = cursorY + 20f
                        if (item.language.isNotBlank()) {
                            canvas.drawText(
                                item.language,
                                contentLeft + 24f,
                                innerY - codeLangPaint.fontMetrics.ascent,
                                codeLangPaint
                            )
                            innerY += 30f
                        }
                        canvas.save()
                        canvas.translate(contentLeft + 24f, innerY)
                        item.layout.draw(canvas)
                        canvas.restore()
                    }
                }
                cursorY += item.height
            }

            if (truncationLayout != null) {
                cursorY += 16f
                canvas.save()
                canvas.translate(contentLeft, cursorY)
                truncationLayout.draw(canvas)
                canvas.restore()
            }

            // Subtle hairline footer pinned cleanly to the bottom of the card
            val footerTopY = totalHeight - OUTER_MARGIN_PX - CARD_PADDING_V_PX - footerLayout.height.toFloat()
            val dividerY = footerTopY - 24f
            canvas.drawLine(contentLeft, dividerY, contentRight, dividerY, hairlinePaint)
            canvas.save()
            canvas.translate(contentLeft, footerTopY)
            footerLayout.draw(canvas)
            canvas.restore()

            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            pruneOldCards(outDir, keep = outFile)
            return outFile
        } finally {
            bitmap.recycle()
        }
    }

    /** Builds a `FileProvider` PNG share [Intent] for the generated share card. */
    fun buildShareIntent(context: Context, pngFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", pngFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    internal fun buildFooterText(modelName: String?, timestampMs: Long): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestampMs))
        val cleanModel = modelName?.trim()?.take(48).orEmpty()
        return if (cleanModel.isNotEmpty()) {
            "Bako · $cleanModel · $dateStr"
        } else {
            "Bako · $dateStr"
        }
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        widthPx: Int,
        lineSpacingMult: Float = 1.4f,
        maxLines: Int = Int.MAX_VALUE
    ): StaticLayout {
        val safeWidth = max(1, min(widthPx, CARD_WIDTH_PX))
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, safeWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, lineSpacingMult)
            .setIncludePad(false)
        if (maxLines < Int.MAX_VALUE) {
            builder.setMaxLines(maxLines)
            builder.setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }

    private fun pruneOldCards(dir: File, keep: File) {
        runCatching {
            val cards = dir.listFiles { f -> f.isFile && f.extension.equals("png", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            for (stale in cards.drop(MAX_RETAINED_CARDS)) {
                if (stale.absolutePath != keep.absolutePath) {
                    stale.delete()
                }
            }
        }
    }
}

/** Convenience top-level wrapper for [ShareCardRenderer.renderReplyShareCardToPng]. */
fun renderReplyShareCardToPng(
    context: Context,
    replyMarkdown: String,
    promptText: String? = null,
    modelName: String? = null,
    darkTheme: Boolean = false,
    timestampMs: Long = System.currentTimeMillis()
): File = ShareCardRenderer.renderReplyShareCardToPng(
    context = context,
    replyMarkdown = replyMarkdown,
    promptText = promptText,
    modelName = modelName,
    darkTheme = darkTheme,
    timestampMs = timestampMs
)
