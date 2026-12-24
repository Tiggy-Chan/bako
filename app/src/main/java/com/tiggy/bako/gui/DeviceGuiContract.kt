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
    fun toCompactJson(): String {
        val blocked = !sensitiveWarning.isNullOrBlank() || GuiSafetyPolicy.detectSensitiveScreen(
            packageName, nodes.flatMap { listOf(it.text, it.contentDesc, it.viewId) }, nodes.any { it.isPassword }
        ) != null
        return JSONObject().apply {
            if (blocked) {
                // Defense in depth: never serialize a sensitive package, tree, raw warning or coordinates.
                put("blocked", true)
                put("sensitive_warning", GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED)
                put("node_count", 0)
                put("nodes", JSONArray())
            } else {
                put("package", packageName)
                put("node_count", nodes.size)
                put("nodes", JSONArray().apply { nodes.forEach { put(it.toJson()) } })
            }
        }.toString()
    }
}

sealed interface GuiAction {
    data class TapPoint(val x: Int, val y: Int) : GuiAction
    data class ClickNode(val nodeId: Int) : GuiAction
    data class InputText(val nodeId: Int?, val text: String) : GuiAction
    data class Scroll(val direction: String) : GuiAction // up, down, left, right
    data class GlobalNav(val command: String) : GuiAction // back, home, recents
    data class LaunchApp(val appQuery: String) : GuiAction
}

/** Classify sensitive screens; even non-password labels and coordinates can reveal private data. */
object GuiSafetyPolicy {
    const val SENSITIVE_SCREEN_BLOCKED = "检测到敏感界面，已禁止读取与操作；请由用户自行处理。"
    const val UNVERIFIED_SCREEN_BLOCKED = "无法完整验证当前界面，已禁止读取与操作。"
    const val AUTOMATION_PAUSED = "手机 GUI 操控已暂停，请在设置中由用户明确恢复。"
    private val SENSITIVE_PACKAGE_KEYWORDS = listOf(
        "alipay", "tenpay", "wallet", "bank", "icbc", "cmb", "ccb",
        "paypal", "stripe", "keyguard", "biometric", "packageinstaller", "permissioncontroller",
        "credentialmanager", "authenticator", "bitwarden", "keepass", "1password", "lastpass", "dashlane"
    )
    private val SENSITIVE_TEXT_KEYWORDS = listOf(
        "确认支付", "立即付款", "输入支付密码", "支付密码", "转账", "指纹验证", "面容验证", "卸载此应用",
        "验证码", "动态口令", "一次性密码", "身份验证器", "密码管理器", "银行卡号", "信用卡号", "安全码",
        "输入密码", "登录密码", "解锁密码", "恢复密语", "助记词", "私钥", "api 密钥",
        "confirm payment", "pay now", "payment confirmation", "enter password", "password manager",
        "verification code", "one time password", "one time code", "2fa code", "otp code",
        "authenticator", "security code", "card number", "credit card number", "transfer funds",
        "pin code", "enter pin", "uninstall", "recovery phrase", "seed phrase", "private key", "api key"
    )

    fun redactNodeText(rawText: String?, isPassword: Boolean): String {
        if (isPassword) return "[PASSWORD]"
        return rawText?.trim()?.take(120).orEmpty()
    }

    fun detectSensitiveScreen(packageName: String, visibleTexts: List<String>, hasPasswordField: Boolean): String? {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        if (hasPasswordField || SENSITIVE_PACKAGE_KEYWORDS.any { pkgLower.contains(it) }) return SENSITIVE_SCREEN_BLOCKED
        if (visibleTexts.any { text ->
                val normalized = text.lowercase(Locale.ROOT).replace('_', ' ').replace('-', ' ')
                SENSITIVE_TEXT_KEYWORDS.any { normalized.contains(it) }
            }) return SENSITIVE_SCREEN_BLOCKED
        return null
    }
}

/** Paused by default (including after process death); only an explicit settings control resumes it. */
internal class GuiAutomationGate {
    private var paused = true
    private var epoch = 0L
    @Synchronized fun isPaused(): Boolean = paused
    @Synchronized fun activeEpoch(): Long? = if (paused) null else epoch
    @Synchronized fun isAllowed(expected: Long): Boolean = !paused && epoch == expected
    @Synchronized fun stop() { paused = true; epoch++ }
    @Synchronized fun resume() { paused = false; epoch++ }

    // A gesture already submitted to Android may finish; no new dispatch crosses a paused gate.
    @Synchronized fun dispatchIfAllowed(expected: Long, dispatch: () -> Boolean): Boolean =
        !paused && epoch == expected && dispatch()
}

interface DeviceGuiController {
    val isSupported: Boolean
    fun isServiceEnabled(context: Context): Boolean
    fun openAccessibilitySettings(context: Context)
    fun captureScreen(maxNodes: Int = 70): Result<UiScreenSnapshot>
    suspend fun performAction(context: Context, action: GuiAction): Result<String>
    fun emergencyStop()
    fun isEmergencyStopped(): Boolean
    fun resumeAutomation(): Boolean
}
