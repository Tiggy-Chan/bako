package com.tiggy.bako.engine

import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin accelerator health tracker & fallback policy for isolated `:engine` workers
 * (diffusion image, video, and music). Remembers crashed/failed GPU/NPU backends for the lifetime
 * of the process so users never hit repeated SIGABRT loops on buggy Mali OpenCL, low-VTCM Hexagon,
 * or Adreno Vulkan drivers.
 */
object SdAccelFallbackGuard {
    const val BACKEND_SD_HEXAGON = "sd_hexagon"
    const val BACKEND_SD_OPENCL = "sd_opencl"
    const val BACKEND_MUSIC_VULKAN = "music_vulkan"
    const val BACKEND_TTS_VULKAN = "tts_vulkan"

    private val failedBackends: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    fun recordFailure(backendKey: String) {
        if (backendKey.isNotBlank()) failedBackends.add(backendKey)
    }

    fun hasFailed(backendKey: String): Boolean = backendKey in failedBackends

    /** Exposed for unit tests only. */
    internal fun resetForTest() {
        failedBackends.clear()
    }

    fun isVulkanDeviceLostError(detail: String): Boolean {
        val lower = detail.lowercase(Locale.ROOT)
        return lower.contains("errordevicelost") ||
            lower.contains("device lost") ||
            lower.contains("vk::error") ||
            lower.contains("vk_error_") ||
            lower.contains("vk::queue::submit") ||
            lower.contains("vulkan error")
    }

    fun isAcceleratorFailureDetail(detail: String, workerCrashed: Boolean): Boolean {
        if (workerCrashed) return true
        val lower = detail.lowercase(Locale.ROOT)
        if (isVulkanDeviceLostError(detail)) return true
        // Explicit model-corruption / bad-argument / OOM messages should NOT blacklist GPU/NPU backends.
        val isModelOrOom = lower.contains("not in model metadata") ||
            lower.contains("model metadata validation failed") ||
            lower.contains("unknown model architecture") ||
            lower.contains("invalid gguf") ||
            lower.contains("no such file") ||
            lower.contains("failed to open") ||
            lower.contains("failed to load") ||
            lower.contains("out of memory") ||
            lower.contains("bad_alloc")
        if (isModelOrOom) return false
        val hasOpenClContext = lower.contains("opencl") || lower.contains("kernel") ||
            lower.contains("build program") || lower.contains("cl_build")
        val hasFaultWord = lower.contains("error") || lower.contains("fail") ||
            lower.contains("invalid") || lower.contains("fault") ||
            lower.contains("compile") || lower.contains("abort") ||
            lower.contains("err=-")
        return lower.contains("cl_invalid") ||
            lower.contains("cl_out_of_") ||
            lower.contains("cl_build_program") ||
            lower.contains("cl_mem_object") ||
            lower.contains("opencl error") ||
            lower.contains("opencl fault") ||
            ((lower.contains("ggml-opencl") || lower.contains("ggml_opencl")) && hasFaultWord) ||
            (lower.contains("kernel compile error") && hasOpenClContext) ||
            lower.contains("invalid in opencl") ||
            lower.contains("sub_group_shuffle") ||
            (lower.contains("err=-11") && hasOpenClContext) ||
            lower.contains("vtcm-too-small") ||
            lower.contains("fastrpc_mmap") ||
            lower.contains("fastrpc error") ||
            lower.contains("ggml-hex: htp") ||
            lower.contains("ggml-hex: failed") ||
            lower.contains("htp0 synchronize failed") ||
            lower.contains("dsp-error")
    }

    fun shouldFallbackToCpu(
        usedAccelerator: Boolean,
        isCancelled: Boolean,
        workerCrashed: Boolean,
        exitCode: Int,
        outputValid: Boolean,
        outputTail: String = ""
    ): Boolean {
        if (!usedAccelerator || isCancelled) return false
        if (outputValid && exitCode == 0 && !workerCrashed) return false
        if (exitCode == 137 || exitCode == -9) return false
        return isAcceleratorFailureDetail(outputTail, workerCrashed)
    }
}
