package com.tiggy.bako.ui

import java.io.File
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class BakoBrandTest {
    private val res = File("src/main/res").takeIf { it.isDirectory } ?: File("app/src/main/res")
    private fun resource(path: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, "$path.xml")).documentElement

    private fun Element.descendants(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return List(nodes.length) { nodes.item(it) as Element }
    }

    @Test fun splashUsesTallFullBodyBakoChanAndSuppressesSmallSystemIcon() {
        val splashAsset = File(res, "drawable-nodpi/bako_splash_fullbody.webp")
        assertTrue("Missing splash asset ${splashAsset.path}", splashAsset.isFile && splashAsset.length() > 1_000L)
        val (w, h) = readWebpDimensions(splashAsset)
        assertTrue("Splash portrait should be tall full-body (got ${w}x${h})", h > w * 2)

        val emptySplash = File(res, "drawable/bako_splash_empty.xml")
        assertTrue("Missing transparent system splash drawable ${emptySplash.path}", emptySplash.isFile)

        val v31Theme = resource("values-v31/themes")
        val items = v31Theme.descendants("item").associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("@color/bako_window", items["android:windowSplashScreenBackground"])
        assertEquals("@drawable/bako_splash_empty", items["android:windowSplashScreenAnimatedIcon"])
        assertTrue("Static splash must not impose a fixed animation duration", !items.containsKey("android:windowSplashScreenAnimationDuration"))

        val lightTheme = resource("values/themes")
        val lightWindow = lightTheme.descendants("color").first { it.getAttribute("name") == "bako_window" }.textContent.trim()
        assertEquals("#ECEEF3", lightWindow)

        val nightColors = resource("values-night/colors")
        val nightWindow = nightColors.descendants("color").first { it.getAttribute("name") == "bako_window" }.textContent.trim()
        assertEquals("#0F1115", nightWindow)

        val windowDrawable = resource("drawable/bako_window")
        val refs = windowDrawable.descendants("item").map { it.getAttribute("android:drawable") }
        assertTrue(refs.contains("@drawable/bako_splash_fullbody"))

        val logoFg = File(res, "drawable-nodpi/ic_bako_logo_fg.webp")
        val logoAvatar = File(res, "drawable-nodpi/bako_logo_avatar.webp")
        assertTrue("Missing adaptive logo foreground ${logoFg.path}", logoFg.isFile && logoFg.length() > 1_000L)
        assertTrue("Missing avatar logo ${logoAvatar.path}", logoAvatar.isFile && logoAvatar.length() > 1_000L)
        for (night in listOf("", "-night")) {
            for (round in listOf("", "_round")) {
                val icon = resource("mipmap$night-anydpi-v26/ic_launcher$round")
                assertEquals("@drawable/ic_bako_logo_fg", icon.descendants("foreground").single().getAttribute("android:drawable"))
            }
        }
    }

    private fun readWebpDimensions(file: File): Pair<Int, Int> {
        val bytes = file.readBytes()
        require(bytes.size >= 30 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WEBP") { "Invalid WebP: ${file.path}" }
        val chunk = String(bytes, 12, 4)
        return when (chunk) {
            "VP8X" -> {
                val w = 1 + ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16))
                val h = 1 + ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or ((bytes[29].toInt() and 0xFF) shl 16))
                w to h
            }
            "VP8L" -> {
                val b0 = bytes[21].toInt() and 0xFF; val b1 = bytes[22].toInt() and 0xFF
                val b2 = bytes[23].toInt() and 0xFF; val b3 = bytes[24].toInt() and 0xFF
                val w = 1 + (((b1 and 0x3F) shl 8) or b0)
                val h = 1 + (((b3 and 0x0F) shl 10) or (b2 shl 2) or ((b1 and 0xC0) shr 6))
                w to h
            }
            "VP8 " -> {
                val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                w to h
            }
            else -> error("Unsupported WebP chunk $chunk")
        }
    }

    @Test fun starLinkGoesDirectlyToProject() {
        val uri = URI(BAKO_REPO_URL)
        assertEquals("https", uri.scheme)
        assertEquals("github.com", uri.authority)
        assertEquals("/Tiggy-Chan/bako", uri.path)
        assertTrue(uri.query == null && uri.fragment == null)
    }
}
