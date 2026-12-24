package com.tiggy.bako.engine

import android.os.Build
import java.io.File
import java.util.Locale

data class ArmCpuFeatureReport(
    val isArm64: Boolean,
    val hasDotprod: Boolean,
    val hasFp16: Boolean,
    val featuresKnown: Boolean
) {
    val supportsArmv82Dotprod: Boolean
        get() = !isArm64 || !featuresKnown || hasDotprod

    val supportsArmv82DotprodFp16: Boolean
        get() = !isArm64 || !featuresKnown || (hasDotprod && hasFp16)
}

/**
 * Pure-Kotlin pre-flight ARM CPU extension detector guarding native libraries compiled with
 * `armv8.2-a+dotprod` (`libyue2_jni.so`) or `armv8.2-a+dotprod+fp16` (`libomni_decision.so`,
 * `libsd_jni.so`). Prevents hard SIGILL crash loops on older ARMv8.0 SoCs (e.g. Snapdragon 665/680).
 */
object ArmCpuCapabilities {
    private val FEATURES_LINE_REGEX = Regex("""^\s*Features\s*:\s*(.*)$""", RegexOption.IGNORE_CASE)

    private val cachedReport: ArmCpuFeatureReport by lazy {
        val isArm64 = runCatching {
            Build.SUPPORTED_ABIS?.firstOrNull().equals("arm64-v8a", ignoreCase = true)
        }.getOrDefault(false)
        if (!isArm64) {
            return@lazy ArmCpuFeatureReport(isArm64 = false, hasDotprod = true, hasFp16 = true, featuresKnown = false)
        }
        val cpuInfo = runCatching { File("/proc/cpuinfo").readText() }.getOrNull().orEmpty()
        parseCpuInfoFeatures(cpuInfo, isArm64 = true)
    }

    fun parseCpuInfoFeatures(cpuInfoText: String, isArm64: Boolean = true): ArmCpuFeatureReport {
        if (!isArm64) {
            return ArmCpuFeatureReport(isArm64 = false, hasDotprod = true, hasFp16 = true, featuresKnown = false)
        }
        val perCoreFeatureSets = mutableListOf<Set<String>>()
        cpuInfoText.lineSequence().forEach { line ->
            val match = FEATURES_LINE_REGEX.matchEntire(line) ?: return@forEach
            val tokens = match.groupValues[1]
                .trim()
                .lowercase(Locale.ROOT)
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .toSet()
            if (tokens.isNotEmpty()) {
                perCoreFeatureSets += tokens
            }
        }
        if (perCoreFeatureSets.isEmpty()) {
            return ArmCpuFeatureReport(isArm64 = true, hasDotprod = true, hasFp16 = true, featuresKnown = false)
        }
        val common = perCoreFeatureSets.reduce { acc, next -> acc intersect next }
        val hasDotprod = "asimddp" in common
        val hasFp16 = "fphp" in common || "asimdhp" in common
        return ArmCpuFeatureReport(
            isArm64 = true,
            hasDotprod = hasDotprod,
            hasFp16 = hasFp16,
            featuresKnown = true
        )
    }

    fun current(): ArmCpuFeatureReport = cachedReport

    fun unsupportedMessage(featureScope: String = "GGUF / 图像 / 音频"): String =
        "当前设备处理器缺少 $featureScope 引擎所需的 ARMv8.2 指令集扩展（dotprod/fp16），暂无法直接运行该本地推理库。对话场景建议改用 MNN 模型或云端模型，后续版本将持续评估旧版 ARM 架构兼容构建。"

    fun requireArmv82DotprodFp16(featureScope: String = "GGUF / 图像 / 视频") {
        if (!current().supportsArmv82DotprodFp16) {
            throw IllegalStateException(unsupportedMessage(featureScope))
        }
    }

    fun requireArmv82Dotprod(featureScope: String = "语音 / 音乐") {
        if (!current().supportsArmv82Dotprod) {
            throw IllegalStateException(unsupportedMessage(featureScope))
        }
    }
}
