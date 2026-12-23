package com.tiggy.bako.pets.stage3d

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GlbVrmLoaderTest {
    private fun builtInBako3dGlb(): File {
        val candidates = listOf(
            File("src/main/assets/pets/bako-chan/bako_chan_3d.glb"),
            File("app/src/main/assets/pets/bako-chan/bako_chan_3d.glb")
        )
        return candidates.first { it.isFile }
    }

    @Test
    fun loadsBuiltInBakoChan3dGlbWithArticulatedNodes() {
        val file = builtInBako3dGlb()
        val scene = GlbVrmLoader.loadFromFile(file).getOrThrow()
        assertEquals(8, scene.nodes.size)
        assertTrue("Expected >10000 triangles, got ${scene.triangleCount}", scene.triangleCount > 10_000)
        assertTrue(scene.normalizeScale > 0.1f && scene.normalizeScale < 5f)
        val roles = scene.nodes.map { it.role }.toSet()
        assertTrue(AvatarNodeRole.Body in roles)
        assertTrue(AvatarNodeRole.Head in roles)
        assertTrue(AvatarNodeRole.LeftEye in roles)
        assertTrue(AvatarNodeRole.RightEye in roles)
        assertTrue(AvatarNodeRole.Mouth in roles)
        assertTrue(AvatarNodeRole.LeftArm in roles)
        assertTrue(AvatarNodeRole.RightArm in roles)
        assertTrue(AvatarNodeRole.CoreOrb in roles)
        assertFalse(scene.isVrm)
    }

    @Test
    fun rejectsMalformedOrTruncatedGlbSafely() {
        assertTrue(runCatching { GlbVrmLoader.parseBytes(ByteArray(10)) }.isFailure)
        assertTrue(runCatching { GlbVrmLoader.parseBytes("not a glb file at all 1234567890".toByteArray()) }.isFailure)
    }

    @Test
    fun infersVrmAndGltfSemanticBoneRoles() {
        assertEquals(AvatarNodeRole.Head, GlbVrmLoader.inferRoleFromName("J_Bip_C_Head"))
        assertEquals(AvatarNodeRole.LeftEye, GlbVrmLoader.inferRoleFromName("J_Adj_L_FaceEye_L"))
        assertEquals(AvatarNodeRole.LeftArm, GlbVrmLoader.inferRoleFromName("LeftUpperArm"))
        assertEquals(AvatarNodeRole.CoreOrb, GlbVrmLoader.inferRoleFromName("CoreOrb"))
    }
}
