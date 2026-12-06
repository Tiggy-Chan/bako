package com.tiggy.bako

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class L10nIntegrityTest {
    private val placeholderRegex = Regex("""%(?:(\d+)\$)?[-+#0,(]*(?:\d+)?(?:\.\d+)?[sdifxXoeEgGaAbBcChH%]""")

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(dir, "LICENSE").isFile && File(dir, "app/src/main/res/values/strings.xml").isFile) {
                return dir
            }
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val name = el.attributes?.getNamedItem("name")?.nodeValue.orEmpty().trim()
            assertTrue("${file.path}: empty string name", name.isNotEmpty())
            assertTrue("${file.path}: duplicate key '$name'", !map.containsKey(name))
            map[name] = el.textContent.orEmpty()
        }
        return map
    }

    private fun placeholders(text: String): List<String> =
        placeholderRegex.findAll(text).map { it.value }.filter { it != "%%" }.sorted().toList()

    @Test
    fun allLocaleStringsHaveValidXmlNoOrphansAndMatchingPlaceholders() {
        val resDir = File(repoRoot(), "app/src/main/res")
        val baseFile = File(resDir, "values/strings.xml")
        val base = parseStrings(baseFile)
        val basePh = base.mapValues { (_, v) -> placeholders(v) }

        val localeFiles = resDir.listFiles { f -> f.isDirectory && f.name.startsWith("values-") }
            .orEmpty()
            .map { File(it, "strings.xml") }
            .filter { it.isFile }
            .sortedBy { it.path }

        assertTrue("Expected localized strings.xml files", localeFiles.size >= 13)
        val issues = mutableListOf<String>()
        for (locFile in localeFiles) {
            val loc = parseStrings(locFile)
            val label = "${locFile.parentFile?.name.orEmpty()}/strings.xml"
            for ((k, v) in loc) {
                if (!base.containsKey(k)) {
                    issues += "$label: orphan key '$k'"
                } else if (placeholders(v) != basePh[k]) {
                    issues += "$label: placeholder mismatch for '$k' (expected ${basePh[k]}, got ${placeholders(v)})"
                }
            }
        }
        assertTrue("L10n integrity errors:\n${issues.joinToString("\n")}", issues.isEmpty())
    }
}
