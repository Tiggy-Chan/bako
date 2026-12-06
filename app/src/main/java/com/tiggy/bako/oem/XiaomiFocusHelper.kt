package com.tiggy.bako.oem

import android.app.Notification
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Xiaomi / Redmi / POCO HyperOS Focus Notification (`miui.focus.param` v2) helper.
 *
 * Non-destructively appends HyperOS status-bar island & progress metadata onto a standard
 * [Notification.Builder] so ongoing inference and downloads surface cleanly on HyperOS while
 * leaving stock Android and Android 16 [com.tiggy.bako.data.LiveUpdateNotificationHelper] untouched.
 */
object XiaomiFocusHelper {
    const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    const val EXTRA_FOCUS_TICKER = "miui.focus.ticker"
    const val DEFAULT_BUSINESS = "bako_inference"
    private const val PROTOCOL_VERSION = 1
    private const val BASE_INFO_TYPE_STANDARD = 1

    /** Pure-JVM brand detector covering Xiaomi, Redmi, POCO, and Black Shark devices. */
    fun isXiaomiBrand(manufacturer: String?, brand: String?): Boolean {
        val combined = "${manufacturer.orEmpty()} ${brand.orEmpty()}".lowercase(Locale.US)
        return combined.contains("xiaomi") ||
            combined.contains("redmi") ||
            combined.contains("poco") ||
            combined.contains("blackshark")
    }

    /**
     * Pure-JVM HyperOS version check from system properties:
     * - `ro.mi.os.version.name` (e.g. `OS1.0`, `OS2.0`, `OS3.0`)
     * - `ro.miui.ui.version.name` (e.g. `V816` for HyperOS 1.0+ or `OS...`)
     */
    fun isHyperOsVersion(miOsVersion: String?, miuiVersion: String?): Boolean {
        val osName = miOsVersion?.trim().orEmpty()
        if (osName.isNotEmpty() && (osName.startsWith("OS", ignoreCase = true) || osName.any(Char::isDigit))) {
            return true
        }
        val miui = miuiVersion?.trim().orEmpty()
        if (miui.startsWith("OS", ignoreCase = true)) return true
        if (miui.startsWith("V", ignoreCase = true)) {
            val numeric = miui.drop(1).takeWhile(Char::isDigit).toIntOrNull()
            if (numeric != null && numeric >= 816) return true
        }
        return false
    }

    /** Detects whether the current Android device runs Xiaomi HyperOS. */
    fun isHyperOsDevice(): Boolean {
        if (!isXiaomiBrand(Build.MANUFACTURER, Build.BRAND)) return false
        val miOs = readSystemProperty("ro.mi.os.version.name")
        val miui = readSystemProperty("ro.miui.ui.version.name")
        return isHyperOsVersion(miOs, miui)
    }

    /**
     * Builds the `miui.focus.param` JSON string following the HyperOS `param_v2` protocol.
     * Pure-JVM testable without Android framework dependencies.
     */
    fun buildFocusParamJson(
        title: String,
        content: String,
        ticker: String = title,
        business: String = DEFAULT_BUSINESS,
        progressPercent: Int? = null,
        islandText: String? = null,
        enableFloat: Boolean = false,
        updatable: Boolean = true
    ): String {
        val cleanTitle = title.trim().ifBlank { "Bako" }.take(64)
        val cleanContent = content.trim().take(120)
        val cleanTicker = ticker.trim().ifBlank { cleanTitle }.take(48)
        val cleanBusiness = business.trim().ifBlank { DEFAULT_BUSINESS }.take(40)
        val clampedProgress = progressPercent?.coerceIn(0, 100)

        val resolvedIslandText = islandText
            ?.trim()
            ?.take(16)
            ?.takeIf { it.isNotEmpty() }
            ?: clampedProgress?.let { "$it%" }
            ?: cleanTitle.take(12)

        val baseInfo = JSONObject().apply {
            put("type", BASE_INFO_TYPE_STANDARD)
            put("title", cleanTitle)
            put("content", cleanContent)
        }

        val island = JSONObject().apply {
            put("text", resolvedIslandText)
            if (clampedProgress != null) {
                put("progress", clampedProgress)
            }
        }

        val paramV2 = JSONObject().apply {
            put("protocol", PROTOCOL_VERSION)
            put("business", cleanBusiness)
            put("ticker", cleanTicker)
            put("enableFloat", enableFloat)
            put("updatable", updatable)
            put("baseInfo", baseInfo)
            put("island", island)
            if (clampedProgress != null) {
                put("progressInfo", JSONObject().put("progress", clampedProgress))
            }
        }

        return JSONObject().put("param_v2", paramV2).toString()
    }

    /**
     * Attaches `miui.focus.param` and `miui.focus.ticker` extras onto [builder] when running on
     * Xiaomi HyperOS (or when [forceApply] is true). Leaves existing extras intact.
     */
    fun applyToBuilder(
        builder: Notification.Builder,
        title: String,
        content: String,
        fraction: Float? = null,
        shortChipText: String? = null,
        business: String = DEFAULT_BUSINESS,
        enableFloat: Boolean = false,
        forceApply: Boolean = false
    ): Boolean {
        if (!forceApply && !isHyperOsDevice()) return false
        return runCatching {
            val pct = fraction?.takeIf { it.isFinite() }?.let { (it * 100f).roundToInt().coerceIn(0, 100) }
            val ticker = shortChipText?.trim()?.take(48)?.takeIf { it.isNotEmpty() }
                ?: title.trim().ifBlank { "Bako" }.take(48)
            val focusJson = buildFocusParamJson(
                title = title,
                content = content,
                ticker = ticker,
                business = business,
                progressPercent = pct,
                islandText = shortChipText,
                enableFloat = enableFloat,
                updatable = true
            )
            builder.addExtras(
                Bundle(2).apply {
                    putString(EXTRA_FOCUS_PARAM, focusJson)
                    putString(EXTRA_FOCUS_TICKER, ticker)
                }
            )
            true
        }.getOrDefault(false)
    }

    private fun readSystemProperty(key: String): String = runCatching {
        val sysProps = Class.forName("android.os.SystemProperties")
        val getMethod = sysProps.getMethod("get", String::class.java, String::class.java)
        (getMethod.invoke(null, key, "") as? String).orEmpty()
    }.getOrDefault("")
}
