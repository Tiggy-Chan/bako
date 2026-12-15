package com.tiggy.bako.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmMarkdownHtmlTest {

    @Test
    fun parseBlocks_extractsFencedHtmlWithLanguageAndClosedState() {
        val md = """
            Here is a quick card:

            ```html
            <!DOCTYPE html>
            <html><head><title>Pomodoro</title></head><body><h1>25:00</h1></body></html>
            ```

            Done.
        """.trimIndent()

        val blocks = parseBlocks(md)
        val codeBlocks = blocks.filterIsInstance<LlmBlock.Code>()
        assertEquals(1, codeBlocks.size)
        val htmlBlock = codeBlocks.first()
        assertEquals("html", htmlBlock.language)
        assertTrue(htmlBlock.closed)
        assertEquals("html", detectRenderableHtmlKind(htmlBlock.language, htmlBlock.text))
        assertEquals("Pomodoro", extractHtmlTitle(htmlBlock.text))
    }

    @Test
    fun parseBlocks_tracksStreamingUnclosedFence() {
        val streaming = "```html\n<!DOCTYPE html><html><body><div>loading..."
        val blocks = parseBlocks(streaming)
        val code = blocks.filterIsInstance<LlmBlock.Code>().single()
        assertEquals("html", code.language)
        assertFalse(code.closed)
        assertEquals("html", detectRenderableHtmlKind(code.language, code.text))
    }

    @Test
    fun parseBlocks_extractsBareHtmlAndBareSvgDocuments() {
        val bareHtml = """
            Preview below:
            <!DOCTYPE html>
            <html><head><title>Chart</title></head><body><canvas id="c"></canvas></body></html>
            After text.
        """.trimIndent()
        val htmlBlocks = parseBlocks(bareHtml).filterIsInstance<LlmBlock.Code>()
        assertEquals(1, htmlBlocks.size)
        assertEquals("html", htmlBlocks.single().language)
        assertTrue(htmlBlocks.single().closed)
        assertEquals("Chart", extractHtmlTitle(htmlBlocks.single().text))

        val bareSvg = """
            Logo:
            <svg viewBox="0 0 100 100" xmlns="http://www.w3.org/2000/svg"><circle cx="50" cy="50" r="40"/></svg>
        """.trimIndent()
        val svgBlocks = parseBlocks(bareSvg).filterIsInstance<LlmBlock.Code>()
        assertEquals(1, svgBlocks.size)
        assertEquals("svg", svgBlocks.single().language)
        assertTrue(svgBlocks.single().closed)
        assertEquals("svg", detectRenderableHtmlKind(svgBlocks.single().language, svgBlocks.single().text))
    }

    @Test
    fun detectRenderableHtmlKind_rejectsOrdinaryCodeBlocks() {
        assertNull(detectRenderableHtmlKind("kotlin", "fun main() { println(\"<html>\") }"))
        assertNull(detectRenderableHtmlKind("python", "print('<div>hi</div>')"))
        assertNull(detectRenderableHtmlKind("html", "<p>hi</p>")) // too short (<16 chars)
        assertEquals("svg", detectRenderableHtmlKind("xml", "<svg viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\"/></svg>"))
    }

    @Test
    fun buildSandboxedHtml_injectsOfflineCspForHtmlAndSvg() {
        val htmlDoc = buildSandboxedHtml(
            raw = "<!DOCTYPE html><html><head><title>Demo</title></head><body><button>Go</button></body></html>",
            mimeType = "text/html",
            filePath = "inline.html"
        )
        assertTrue(htmlDoc.contains("Content-Security-Policy"))
        assertTrue(htmlDoc.contains("default-src 'none'"))
        assertTrue(htmlDoc.contains("<button>Go</button>"))

        val fragmentDoc = buildSandboxedHtml(
            raw = "<div class=\"card\">Hello</div>",
            mimeType = "text/html",
            filePath = "snippet.html"
        )
        assertTrue(fragmentDoc.contains("Content-Security-Policy"))
        assertTrue(fragmentDoc.contains("<div class=\"card\">Hello</div>"))

        val svgDoc = buildSandboxedHtml(
            raw = "<svg viewBox=\"0 0 24 24\"><circle cx=\"12\" cy=\"12\" r=\"10\"/></svg>",
            mimeType = "image/svg+xml",
            filePath = "inline.svg"
        )
        assertTrue(svgDoc.contains("Content-Security-Policy"))
        assertTrue(svgDoc.contains("default-src 'none'"))
        assertTrue(svgDoc.contains("<circle cx=\"12\" cy=\"12\" r=\"10\"/>"))

        // Offline WebView sandbox URL allowlist must permit data:/about:/blob: (used by loadDataWithBaseURL)
        // and bako.local while blocking all external/file/content origins.
        assertTrue(isAllowedSandboxUrl("data", ""))
        assertTrue(isAllowedSandboxUrl("about", ""))
        assertTrue(isAllowedSandboxUrl("blob", ""))
        assertTrue(isAllowedSandboxUrl("https", "bako.local"))
        assertFalse(isAllowedSandboxUrl("https", "example.com"))
        assertFalse(isAllowedSandboxUrl("http", "127.0.0.1"))
        assertFalse(isAllowedSandboxUrl("file", ""))
        assertFalse(isAllowedSandboxUrl("content", ""))
    }

    @Test
    fun parseBlocks_rendersTablesBlockquotesDividersH4AndStripsResidualToolMarkup() {
        val md = """
            #### 实机摘要
            > 第一行引用<br>第二行引用

            ---

            | 项 | 状态 | 备注 |
            |---|:---:|---:|
            | NPU | **正常** | `HTP0`<br>稳定 |

            - [x] 已完成
              - 嵌套条目

            <tool_call>
            <function=generate_image><parameter=prompt>leak</parameter></function>
            </tool_call>
        """.trimIndent()
        val blocks = parseBlocks(md)
        assertTrue(blocks.any { it is LlmBlock.Heading && it.level == 4 && it.text == "实机摘要" })
        assertTrue(blocks.any { it is LlmBlock.Blockquote && it.text == "第一行引用\n第二行引用" })
        assertTrue(blocks.any { it is LlmBlock.Divider })
        val table = blocks.filterIsInstance<LlmBlock.Table>().single()
        assertEquals(listOf("项", "状态", "备注"), table.headers)
        assertEquals(listOf(TableAlign.Left, TableAlign.Center, TableAlign.Right), table.alignments)
        assertEquals("`HTP0`\n稳定", table.rows.single()[2])
        val items = blocks.filterIsInstance<LlmBlock.ListItem>()
        assertEquals(2, items.size)
        assertEquals("☑", items[0].marker)
        assertEquals(1, items[1].indentLevel)
        assertFalse(blocks.toString().contains("tool_call"))
        assertFalse(blocks.toString().contains("<function="))
    }

    @Test
    fun inlineMarkdown_stripsFormattingSyntaxAndConvertsBreaks() {
        val styled = inlineMarkdown(
            "**粗体与`代码`** 和 *斜体* 以及 ~~删除~~<br>下一行",
            androidx.compose.ui.graphics.Color.LightGray,
            androidx.compose.ui.graphics.Color.Blue
        )
        assertFalse(styled.text.contains("**"))
        assertFalse(styled.text.contains("~~"))
        assertFalse(styled.text.contains("`"))
        assertFalse(styled.text.contains("<br>"))
        assertTrue(styled.text.contains("粗体与"))
        assertTrue(styled.text.contains("斜体"))
        assertTrue(styled.text.contains("\n下一行"))
    }
}
