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

    @Test fun splashAndWelcomeAnimateRealPathsOnTheLauncherMark() {
        val vector = resource("drawable/ic_bako_mark")
        val names = vector.descendants("*").map { it.getAttribute("android:name") }.filter { it.isNotBlank() }
        assertEquals(names.size, names.distinct().size)
        val ice = vector.descendants("group").single { it.getAttribute("android:name") == "ice" }
        val layers = ice.descendants("group").map { it.getAttribute("android:name") }
        assertEquals(listOf("crystal", "orb", "faces"), layers)
        for (name in listOf("bako_launch", "bako_motion")) {
            val animation = resource("drawable/$name")
            assertEquals("@drawable/ic_bako_mark", animation.getAttribute("android:drawable"))
            val targets = animation.descendants("target")
            assertTrue(targets.isNotEmpty())
            for (target in targets) {
                val id = target.getAttribute("android:name")
                assertTrue("Missing vector target $id", id in names)
                for (animator in target.descendants("objectAnimator")) {
                    val loops = animator.getAttribute("android:repeatCount") == "-1"
                    assertEquals(name == "bako_motion", loops)
                }
            }
        }
        for (night in listOf("", "-night")) {
            for (round in listOf("", "_round")) {
                val icon = resource("mipmap$night-anydpi-v26/ic_launcher$round")
                assertEquals("@drawable/ic_bako_mark", icon.descendants("foreground").single().getAttribute("android:drawable"))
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
