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

    @Test fun splashAndWelcomeUseStaticFullBodyBakoChanWithoutFixedDuration() {
        val splashAsset = File(res, "drawable-nodpi/bako_splash_fullbody.webp")
        assertTrue("Missing splash asset ${splashAsset.path}", splashAsset.isFile && splashAsset.length() > 1_000L)

        val v31Theme = resource("values-v31/themes")
        val items = v31Theme.descendants("item").associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("@drawable/bako_splash_fullbody", items["android:windowSplashScreenAnimatedIcon"])
        assertTrue("Static splash must not impose a fixed animation duration", !items.containsKey("android:windowSplashScreenAnimationDuration"))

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

    @Test fun starLinkGoesDirectlyToProject() {
        val uri = URI(BAKO_REPO_URL)
        assertEquals("https", uri.scheme)
        assertEquals("github.com", uri.authority)
        assertEquals("/Tiggy-Chan/bako", uri.path)
        assertTrue(uri.query == null && uri.fragment == null)
    }
}
