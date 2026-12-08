package com.tiggy.bako.oem

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OemBackgroundGuideTest {

    @Test
    fun detectOemFamily_classifiesAllMajorVendorsAndSubBrands() {
        assertEquals(OemFamily.Xiaomi, OemBackgroundGuide.detectOemFamily("Xiaomi", "Xiaomi"))
        assertEquals(OemFamily.Xiaomi, OemBackgroundGuide.detectOemFamily("Xiaomi", "Redmi"))
        assertEquals(OemFamily.Xiaomi, OemBackgroundGuide.detectOemFamily("Xiaomi", "POCO"))
        assertEquals(OemFamily.Vivo, OemBackgroundGuide.detectOemFamily("vivo", "vivo"))
        assertEquals(OemFamily.Vivo, OemBackgroundGuide.detectOemFamily("vivo", "iQOO"))
        assertEquals(OemFamily.OppoOnePlus, OemBackgroundGuide.detectOemFamily("OPPO", "OPPO"))
        assertEquals(OemFamily.OppoOnePlus, OemBackgroundGuide.detectOemFamily("OnePlus", "OnePlus"))
        assertEquals(OemFamily.OppoOnePlus, OemBackgroundGuide.detectOemFamily("realme", "realme"))
        assertEquals(OemFamily.Huawei, OemBackgroundGuide.detectOemFamily("HUAWEI", "HUAWEI"))
        assertEquals(OemFamily.Honor, OemBackgroundGuide.detectOemFamily("HONOR", "HONOR"))
        // Legacy Honor devices reporting manufacturer=HUAWEI, brand=HONOR must resolve to Honor.
        assertEquals(OemFamily.Honor, OemBackgroundGuide.detectOemFamily("HUAWEI", "HONOR"))
        assertEquals(OemFamily.Samsung, OemBackgroundGuide.detectOemFamily("samsung", "samsung"))
        assertEquals(OemFamily.Generic, OemBackgroundGuide.detectOemFamily("Google", "google"))
        assertEquals(OemFamily.Generic, OemBackgroundGuide.detectOemFamily(null, null))
    }

    @Test
    fun candidateSettingsTargetsAndGuidance_coverEveryOemFamily() {
        for (family in OemFamily.entries) {
            val targets = OemBackgroundGuide.candidateSettingsTargets(family)
            if (family == OemFamily.Generic) {
                assertTrue(targets.isEmpty())
            } else {
                assertTrue("Expected non-empty candidate settings for $family", targets.isNotEmpty())
                assertTrue(targets.all { it.packageName.isNotBlank() && it.activityClassName.isNotBlank() })
            }
            val guidance = OemBackgroundGuide.guidanceFor(family)
            assertTrue(guidance.title(isZh = true).isNotBlank())
            assertTrue(guidance.title(isZh = false).isNotBlank())
            assertTrue(guidance.steps(isZh = true).isNotEmpty())
            assertTrue(guidance.steps(isZh = false).isNotEmpty())
        }
    }

    @Test
    fun xiaomiFocusHelper_brandAndHyperOsVersionDetection() {
        assertTrue(XiaomiFocusHelper.isXiaomiBrand("Xiaomi", "Redmi"))
        assertTrue(XiaomiFocusHelper.isXiaomiBrand("Xiaomi", "POCO"))
        assertFalse(XiaomiFocusHelper.isXiaomiBrand("Google", "google"))
        assertFalse(XiaomiFocusHelper.isXiaomiBrand("samsung", "samsung"))

        assertTrue(XiaomiFocusHelper.isHyperOsVersion("OS1.0", "V816"))
        assertTrue(XiaomiFocusHelper.isHyperOsVersion("OS2.0.100", ""))
        assertTrue(XiaomiFocusHelper.isHyperOsVersion("", "V816"))
        assertFalse(XiaomiFocusHelper.isHyperOsVersion("", "V140"))
        assertFalse(XiaomiFocusHelper.isHyperOsVersion("", ""))
    }

    @Test
    fun xiaomiFocusHelper_buildFocusParamJson_structureAndProgressClamping() {
        val determinateJson = XiaomiFocusHelper.buildFocusParamJson(
            title = "视频生成中",
            content = "第 2 / 4 步 · Wan2.2",
            ticker = "Bako 推理中",
            business = "bako_video",
            progressPercent = 64,
            islandText = null,
            enableFloat = false,
            updatable = true
        )
        val root = JSONObject(determinateJson)
        assertTrue(root.has("param_v2"))
        val p2 = root.getJSONObject("param_v2")
        assertEquals(1, p2.getInt("protocol"))
        assertEquals("bako_video", p2.getString("business"))
        assertEquals("Bako 推理中", p2.getString("ticker"))
        assertFalse(p2.getBoolean("enableFloat"))
        assertTrue(p2.getBoolean("updatable"))

        val baseInfo = p2.getJSONObject("baseInfo")
        assertEquals(1, baseInfo.getInt("type"))
        assertEquals("视频生成中", baseInfo.getString("title"))
        assertEquals("第 2 / 4 步 · Wan2.2", baseInfo.getString("content"))

        val island = p2.getJSONObject("island")
        assertEquals("64%", island.getString("text"))
        assertEquals(64, island.getInt("progress"))
        assertEquals(64, p2.getJSONObject("progressInfo").getInt("progress"))

        // Out-of-range clamping: negative -> 0, >100 -> 100.
        val clampedLow = JSONObject(
            XiaomiFocusHelper.buildFocusParamJson(title = "Task", content = "Start", progressPercent = -25)
        ).getJSONObject("param_v2")
        assertEquals(0, clampedLow.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("0%", clampedLow.getJSONObject("island").getString("text"))

        val clampedHigh = JSONObject(
            XiaomiFocusHelper.buildFocusParamJson(title = "Task", content = "Done", progressPercent = 180)
        ).getJSONObject("param_v2")
        assertEquals(100, clampedHigh.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("100%", clampedHigh.getJSONObject("island").getString("text"))

        // Indeterminate progress omits progressInfo and uses custom island text.
        val indeterminate = JSONObject(
            XiaomiFocusHelper.buildFocusParamJson(
                title = "加载模型",
                content = "正在初始化推理引擎",
                progressPercent = null,
                islandText = "加载中"
            )
        ).getJSONObject("param_v2")
        assertFalse(indeterminate.has("progressInfo"))
        assertEquals("加载中", indeterminate.getJSONObject("island").getString("text"))
        assertFalse(indeterminate.getJSONObject("island").has("progress"))
    }
}
