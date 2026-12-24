package com.tiggy.bako.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArmCpuCapabilitiesTest {
    @Test
    fun snapdragon665And680Armv80AreRejected() {
        val sd665CpuInfo = """
            processor	: 0
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32
            processor	: 4
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32
        """.trimIndent()
        val report = ArmCpuCapabilities.parseCpuInfoFeatures(sd665CpuInfo, isArm64 = true)
        assertTrue(report.featuresKnown)
        assertFalse(report.hasDotprod)
        assertFalse(report.hasFp16)
        assertFalse(report.supportsArmv82Dotprod)
        assertFalse(report.supportsArmv82DotprodFp16)
    }

    @Test
    fun armv82WithDotprodAndFp16OrAsimdhpPasses() {
        val withFphp = """
            processor	: 0
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdrdm asimddp
        """.trimIndent()
        val reportFphp = ArmCpuCapabilities.parseCpuInfoFeatures(withFphp, isArm64 = true)
        assertTrue(reportFphp.featuresKnown)
        assertTrue(reportFphp.hasDotprod)
        assertTrue(reportFphp.hasFp16)
        assertTrue(reportFphp.supportsArmv82Dotprod)
        assertTrue(reportFphp.supportsArmv82DotprodFp16)

        val withAsimdhp = """
            processor	: 0
            Features	: fp asimd asimdhp asimddp
        """.trimIndent()
        val reportAsimdhp = ArmCpuCapabilities.parseCpuInfoFeatures(withAsimdhp, isArm64 = true)
        assertTrue(reportAsimdhp.supportsArmv82DotprodFp16)
    }

    @Test
    fun heterogeneousCoresUseIntersection() {
        val mixed = """
            processor	: 0
            Features	: fp asimd fphp asimddp
            processor	: 7
            Features	: fp asimd fphp
        """.trimIndent()
        val report = ArmCpuCapabilities.parseCpuInfoFeatures(mixed, isArm64 = true)
        assertTrue(report.featuresKnown)
        assertTrue(report.hasFp16)
        assertFalse(report.hasDotprod)
        assertFalse(report.supportsArmv82Dotprod)
        assertFalse(report.supportsArmv82DotprodFp16)
    }

    @Test
    fun missingFeaturesOrNonArm64FailOpen() {
        val emptyReport = ArmCpuCapabilities.parseCpuInfoFeatures("", isArm64 = true)
        assertFalse(emptyReport.featuresKnown)
        assertTrue(emptyReport.supportsArmv82Dotprod)
        assertTrue(emptyReport.supportsArmv82DotprodFp16)

        val nonArm64 = ArmCpuCapabilities.parseCpuInfoFeatures("Features: fp asimd", isArm64 = false)
        assertFalse(nonArm64.featuresKnown)
        assertTrue(nonArm64.supportsArmv82DotprodFp16)
    }

    @Test
    fun dotprodOnlySupportsYue2ButNotFp16Engines() {
        val dotprodOnly = """
            processor	: 0
            FEATURES	:  fp   ASIMD   asimddp
        """.trimIndent()
        val report = ArmCpuCapabilities.parseCpuInfoFeatures(dotprodOnly, isArm64 = true)
        assertTrue(report.featuresKnown)
        assertTrue(report.hasDotprod)
        assertFalse(report.hasFp16)
        assertTrue(report.supportsArmv82Dotprod)
        assertFalse(report.supportsArmv82DotprodFp16)
    }
}
