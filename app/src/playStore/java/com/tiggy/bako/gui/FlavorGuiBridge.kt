package com.tiggy.bako.gui

import android.content.Context

/**
 * Play Store compliant stub: zero AccessibilityService declarations or permissions.
 */
object FlavorGuiBridge : DeviceGuiController {
    override val isSupported: Boolean = false
    override fun isServiceEnabled(context: Context): Boolean = false
    override fun openAccessibilitySettings(context: Context) = Unit
    override fun captureScreen(maxNodes: Int): Result<UiScreenSnapshot> =
        Result.failure(UnsupportedOperationException("Play Store 版不含跨应用 GUI 无障碍操作功能，请在社区侧载版使用。"))
    override suspend fun performAction(context: Context, action: GuiAction): Result<String> =
        Result.failure(UnsupportedOperationException("Play Store 版不含跨应用 GUI 无障碍操作功能，请在社区侧载版使用。"))
    override fun emergencyStop() = Unit
    override fun isEmergencyStopped(): Boolean = true
    override fun resumeAutomation(): Boolean = false
}
