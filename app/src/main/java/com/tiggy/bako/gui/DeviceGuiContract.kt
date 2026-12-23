package com.tiggy.bako.gui

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class UiNodeSnapshot(
    val nodeId: Int,
    val text: String,
    val contentDesc: String,
    val className: String,
    val viewId: String,
    val bounds: String,
    val centerX: Int,
    val centerY: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val isPassword: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", nodeId)
        if (text.isNotBlank()) put("text", text)
        if (contentDesc.isNotBlank()) put("desc", contentDesc)
        put("cls", className.substringAfterLast('.'))
        if (viewId.isNotBlank()) put("viewId", viewId.substringAfterLast('/'))
        put("bounds", bounds)
        put("cx", centerX); put("cy", centerY)
        if (clickable) put("clickable", true)
        if (editable) put("editable", true)
        if (isPassword) put("password", true)
    }
}

data class UiScreenSnapshot(
    val packageName: String,
    val nodes: List<UiNodeSnapshot>,
    val sensitiveWarning: String? = null
) {
    fun toCompactJson(): String = JSONObject().apply {
        put("package", packageName)
        if (!sensitiveWarning.isNullOrBlank()) put("sensitive_warning", sensitiveWarning)
        put("node_count", nodes.size)
        put("nodes", JSONArray().apply { nodes.forEach { put(it.toJson()) } })
    }.toString()
}

sealed interface GuiAction {
    data class TapPoint(val x: Int, val y: Int) : GuiAction
    data class ClickNode(val nodeId: Int) : GuiAction
    data class InputText(val nodeId: Int?, val text: String) : GuiAction
    data class Scroll(val direction: String) : GuiAction // up, down, left, right
    data class GlobalNav(val command: String) : GuiAction // back, home, recents
    data class LaunchApp(val appQuery: String) : GuiAction
}

/**
 * Pure-JVM safety guardrails for on-device GUI automation (community flavor only):
 * - Always redacts password field contents so credentials never enter LLM context.
 * - Flags payment, banking, biometric, lockscreen, and app-uninstall screens so the Agent
 *   requires explicit user confirmation before interacting.
 */
object GuiSafetyPolicy {
    private val SENSITIVE_PACKAGE_KEYWORDS = listOf(
        "alipay", "eg.android.alipaygphone", "tenpay", "wallet", "bank", "icbc", "cmb", "ccb",
        "paypal", "stripe", "keyguard", "biometric", "packageinstaller", "permissioncontroller",
        "credentialmanager", "authenticator", "bitwarden", "keepass", "1password"
    )
    private val SENSITIVE_TEXT_KEYWORDS = listOf(
        "确认支付", "立即付款", "输入支付密码", "转账", "指纹验证", "面容验证", "卸载此应用",
        "confirm payment", "pay now", "enter password", "uninstall", "transfer funds", "pin code"
    )

    fun redactNodeText(rawText: String?, isPassword: Boolean): String {
        if (isPassword) return "[PASSWORD]"
        return rawText?.trim()?.take(120).orEmpty()
    }

    fun detectSensitiveScreen(packageName: String, visibleTexts: List<String>, hasPasswordField: Boolean): String? {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        if (SENSITIVE_PACKAGE_KEYWORDS.any { pkgLower.contains(it) }) {
            return "当前处于敏感系统/支付/金融界面（$packageName），必须经用户明确确认后才可操作。"
        }
        val joined = visibleTexts.joinToString(" ").lowercase(Locale.ROOT)
        if (hasPasswordField || SENSITIVE_TEXT_KEYWORDS.any { joined.contains(it) }) {
            return "检测到密码输入或支付/卸载确认元素，已强制脱敏密码字段并要求人工确认。"
        }
        return null
    }
}

interface DeviceGuiController {
    val isSupported: Boolean
    fun isServiceEnabled(context: Context): Boolean
    fun openAccessibilitySettings(context: Context)
    fun captureScreen(maxNodes: Int = 70): Result<UiScreenSnapshot>
    suspend fun performAction(context: Context, action: GuiAction): Result<String>
    fun emergencyStop()
}
