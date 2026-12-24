package com.tiggy.bako.pets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PetPackParserTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(dir, "LICENSE").isFile && File(dir, "app/src/main/assets/pets").isDirectory) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    @Test
    fun officialBakoChanManifestsAndAllSixSpritesAreValid() {
        val officialIds = listOf("bako-chan", "bako-christmas-elf", "bako-christmas-santa", "bako-christmas-snow")
        assertEquals("bako-christmas-santa", PetSettings.DEFAULT_PET_ID)
        assertEquals("bako-chan", PetSettings.CLASSIC_BAKO_ID)
        for (id in officialIds) {
            assertTrue("$id must be reserved", id in PetPackParser.RESERVED_PET_IDS)
            val bakoDir = File(repoRoot(), "app/src/main/assets/pets/$id")
            val manifest = File(bakoDir, "pet.json")
            assertTrue("Missing pet.json for $id", manifest.isFile)
            val pack = PetPackParser.parseManifest(manifest.readText(), isAssetBacked = true, basePath = "pets/$id", fallbackId = id)
            assertNotNull("Failed to parse $id", pack)
            assertEquals(id, pack!!.id)
            assertTrue(pack.localizedName(isZh = true).startsWith("Bako 酱"))
            assertTrue(pack.localizedName(isZh = false).startsWith("Bako-chan"))
            assertFalse(pack.name.contains("娘"))
            assertEquals("official", pack.packSource)
            assertFalse(pack.nonCommercialOnly)
            assertTrue("Missing portrait for $id", File(bakoDir, pack.portraitFile).isFile)
            for (mood in listOf("idle", "thinking", "working", "happy", "approval", "sleepy")) {
                val sprite = pack.sprites[mood]
                assertNotNull("Missing $id sprite state: $mood", sprite)
                val f = File(bakoDir, sprite!!)
                assertTrue("Missing $id file: ${f.name}", f.isFile && f.length() > 1024)
            }
        }
    }

    @Test
    fun communityAiGirlPacksHaveCompleteAttributionAndValidWebpAssets() {
        val commDir = File(repoRoot(), "app/src/community/assets/pets")
        val expectedIds = listOf(
            "gemini-chan", "deepseek-chan", "claude-chan", "gpt-chan",
            "kimi-chan", "glm-chan", "minimax-chan", "qwen-chan", "jev-chan"
        )
        for (id in expectedIds) {
            val dir = File(commDir, id)
            val jsonFile = File(dir, "pet.json")
            assertTrue("Missing pet.json for $id", jsonFile.isFile)
            val pack = PetPackParser.parseManifest(jsonFile.readText(), isAssetBacked = true, basePath = "pets/$id", fallbackId = id)
            assertNotNull("Failed to parse $id", pack)
            assertEquals("community", pack!!.packSource)
            assertTrue("$id must be marked nonCommercialOnly", pack.nonCommercialOnly)
            assertTrue("$id must carry artist credit", pack.artist.isNotBlank())
            assertTrue("$id portrait missing", File(dir, pack.portraitFile).isFile)
            assertTrue("$id idle sprite missing", File(dir, pack.sprites["idle"]!!).isFile)
            if (id == "deepseek-chan") {
                assertTrue(pack.artist.contains("上善无形"))
                assertTrue(pack.license.contains("CC BY-NC-SA 4.0"))
            }
        }
    }

    @Test
    fun zipImporterLoadsValidPackAndBlocksZipSlipTraversal() {
        val tmpRoot = Files.createTempDirectory("bako-pet-zip-test").toFile()
        try {
            // 1. Valid user zip without pet.json (auto-synthesizes manifest)
            val goodZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("my_pet/portrait.png"))
                    zos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("my_pet/idle.png"))
                    zos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                    zos.closeEntry()
                }
            }.toByteArray()

            val imported = PetPackParser.extractZipPack(
                ByteArrayInputStream(goodZip),
                tmpRoot,
                "My Custom Cat.zip"
            ).getOrThrow()
            assertEquals("My Custom Cat", imported.name)
            assertEquals("imported", imported.packSource)
            assertTrue(File(imported.basePath, "portrait.png").isFile)
            assertTrue(File(imported.basePath, "pet.json").isFile)

            // 2. Malicious Zip-Slip entry must be rejected
            val badZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("../evil.png"))
                    zos.write(byteArrayOf(1, 2, 3))
                    zos.closeEntry()
                }
            }.toByteArray()
            val badRes = PetPackParser.extractZipPack(ByteArrayInputStream(badZip), tmpRoot, "evil.zip")
            assertTrue("Zip-Slip traversal must fail", badRes.isFailure)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun petSettingsClampScaleAndHorizontalBias() {
        val parsed = PetSettings.fromJson("""{"scale":9.9,"horizontalBias":-2.0,"quietMode":true}""")
        assertEquals(PetSettings.MAX_SCALE, parsed.scale, 0.001f)
        assertEquals(0.02f, parsed.horizontalBias, 0.001f)
        assertTrue(parsed.quietMode)
        assertEquals("bako-christmas-santa", PetSettings().activePetId)
        assertEquals("bako-christmas-santa", PetSettings.fromJson("{}").activePetId)
        assertEquals("bako-chan", PetSettings.fromJson("""{"activePetId":"bako-chan"}""").activePetId)
        assertEquals(1.6f, PetSettings.DEFAULT_SCALE, 0.001f)
        assertEquals(PetSettings.DEFAULT_SCALE, PetSettings().scale, 0.001f)
        assertEquals(PetSettings.DEFAULT_SCALE, PetSettings.fromJson("{}").scale, 0.001f)
        assertEquals(PetSettings.DEFAULT_SCALE, PetSettings.fromJson("""{"scale":null}""").scale, 0.001f)
        assertEquals(1.0f, PetSettings.fromJson("""{"scale":1.0}""").scale, 0.001f)
        assertEquals(2.2f, PetSettings.fromJson(PetSettings(scale = 2.2f).toJson().toString()).scale, 0.001f)
    }
}
