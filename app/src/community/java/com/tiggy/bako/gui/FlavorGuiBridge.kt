package com.tiggy.bako.gui

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Community-flavor-only opt-in AccessibilityService allowing Bako's Agent to read structured
 * screen UI trees (blocking sensitive screens entirely) and perform
 * user-approved taps, text entry, scrolling, and navigation.
 *
 * Strictly excluded from the `playStore` product flavor.
 */
class BakoGuiAccessibilityService : AccessibilityService() {
    internal data class VerifiedTree(val screen: UiScreenSnapshot, val windowId: Int, val bounds: Rect, val epoch: Long)
    @Volatile internal var lastInspectedTree: VerifiedTree? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        gate.stop()
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() { gate.stop(); lastInspectedTree = null }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            gate.stop()
            instanceRef = null
        }
        lastInspectedTree = null
        super.onDestroy()
    }

    private fun checkActive(epoch: Long) = check(gate.isAllowed(epoch)) { GuiSafetyPolicy.AUTOMATION_PAUSED }
    internal fun clearInspectedTree() { lastInspectedTree = null }

    // Check every traversable node independently of the requested output limit; fail closed
    // rather than publishing a partial tree that has not been fully classified.
    internal fun verifyCurrentTree(maxNodes: Int, epoch: Long): VerifiedTree {
        checkActive(epoch)
        check(getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true) { GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED }
        val root = rootInActiveWindow ?: error(GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED)
        try {
            val pkg = root.packageName?.toString().orEmpty()
            val windowId = root.windowId
            val windowBounds = Rect().also { root.getBoundsInScreen(it) }
            check(pkg.isNotBlank() && windowBounds.width() > 0 && windowBounds.height() > 0) { GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED }
            check(GuiSafetyPolicy.detectSensitiveScreen(pkg, emptyList(), false) == null) { GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED }
            val nodes = mutableListOf<UiNodeSnapshot>()
            var visited = 0

            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                checkActive(epoch)
                check(depth <= 64 && ++visited <= 4096) { GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED }
                val isPwd = node.isPassword
                val rawText = node.text?.toString()
                val rawDesc = node.contentDescription?.toString()
                val cls = node.className?.toString().orEmpty()
                val viewId = node.viewIdResourceName.orEmpty()
                val blocked = GuiSafetyPolicy.detectSensitiveScreen(
                    node.packageName?.toString() ?: pkg,
                    listOfNotNull(rawText, rawDesc, node.hintText?.toString(), cls, viewId),
                    isPwd || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
                )
                check(blocked == null) { GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED }
                val text = GuiSafetyPolicy.redactNodeText(rawText, isPwd)
                val desc = GuiSafetyPolicy.redactNodeText(rawDesc, isPwd)
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val clickable = node.isClickable
                val editable = node.isEditable
                if (nodes.size < maxNodes && node.isVisibleToUser && rect.width() > 0 && rect.height() > 0 &&
                    (text.isNotBlank() || desc.isNotBlank() || clickable || editable)) {
                    nodes += UiNodeSnapshot(
                        nodeId = nodes.size + 1, text = text, contentDesc = desc, className = cls, viewId = viewId,
                        bounds = rectKey(rect), centerX = rect.centerX(), centerY = rect.centerY(),
                        clickable = clickable, editable = editable, isPassword = false
                    )
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: error(GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED)
                    try { visit(child, depth + 1) } finally {
                        @Suppress("DEPRECATION")
                        runCatching { child.recycle() }
                    }
                }
            }
            visit(root, 0)
            check(nodes.isNotEmpty()) { GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED }
            val tree = VerifiedTree(UiScreenSnapshot(packageName = pkg, nodes = nodes), windowId, windowBounds, epoch)
            check(windowStillMatches(tree)) { GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED }
            return tree
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    private fun rectKey(rect: Rect) =
        "[" + rect.left + "," + rect.top + "][" + rect.right + "," + rect.bottom + "]"

    private fun windowStillMatches(tree: VerifiedTree): Boolean {
        if (!gate.isAllowed(tree.epoch) || getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) return false
        val root = rootInActiveWindow ?: return false
        return try {
            root.windowId == tree.windowId && root.packageName?.toString() == tree.screen.packageName
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    fun captureCurrentTree(maxNodes: Int): Result<UiScreenSnapshot> = runCatching {
        lastInspectedTree = null
        val epoch = gate.activeEpoch() ?: error(GuiSafetyPolicy.AUTOMATION_PAUSED)
        val tree = verifyCurrentTree(maxNodes, epoch)
        checkActive(epoch)
        lastInspectedTree = tree
        tree.screen
    }

    internal fun verifiedNodeForAction(id: Int, fresh: VerifiedTree, prior: VerifiedTree): UiNodeSnapshot {
        val expected = prior.screen.nodes.firstOrNull { it.nodeId == id } ?: error("节点已失效，请重新读取屏幕。")
        val actual = fresh.screen.nodes.firstOrNull { it.nodeId == id }
        check(expected == actual) { "节点已改变，请重新读取屏幕。" }
        return expected
    }

    internal suspend fun dispatchTap(tree: VerifiedTree, x: Int, y: Int): Boolean {
        if (!tree.bounds.contains(x, y)) return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatchVerifiedGesture(tree, path, 60L)
    }

    internal suspend fun dispatchSwipe(tree: VerifiedTree, x1: Float, y1: Float, x2: Float, y2: Float,
                                       durationMs: Long = 320L): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatchVerifiedGesture(tree, path, durationMs)
    }

    private suspend fun dispatchVerifiedGesture(tree: VerifiedTree, path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val ok = gate.dispatchIfAllowed(tree.epoch) {
                if (!cont.isActive || !windowStillMatches(tree)) false else dispatchGesture(
                    GestureDescription.Builder().addStroke(stroke).build(),
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                        override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
                    }, null
                )
            }
            if (!ok && cont.isActive) cont.resume(false)
        }

    internal fun performVerifiedNavigation(tree: VerifiedTree, code: Int): Boolean =
        gate.dispatchIfAllowed(tree.epoch) { windowStillMatches(tree) && performGlobalAction(code) }

    internal fun launchVerifiedApp(context: Context, tree: VerifiedTree, intent: Intent): Boolean =
        gate.dispatchIfAllowed(tree.epoch) {
            if (!windowStillMatches(tree)) false else {
                context.startActivity(intent)
                true
            }
        }

    internal fun setTextOnFocusedOrNode(tree: VerifiedTree, verifiedNode: UiNodeSnapshot?, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            if (root.windowId != tree.windowId || root.packageName?.toString() != tree.screen.packageName) return false
            var visited = 0
            fun findAndSet(node: AccessibilityNodeInfo, depth: Int): Boolean? {
                if (depth > 64 || ++visited > 4096 || !gate.isAllowed(tree.epoch)) return false
                val rect = Rect().also { node.getBoundsInScreen(it) }
                val matches = if (verifiedNode != null) {
                    node.isEditable && verifiedNode.editable && rectKey(rect) == verifiedNode.bounds &&
                        node.viewIdResourceName.orEmpty() == verifiedNode.viewId
                } else node.isFocused && node.isEditable
                if (matches) {
                    val blocked = GuiSafetyPolicy.detectSensitiveScreen(
                        node.packageName?.toString().orEmpty(),
                        listOfNotNull(node.text?.toString(), node.contentDescription?.toString(),
                            node.hintText?.toString(), node.viewIdResourceName),
                        node.isPassword || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
                    )
                    if (blocked != null) return false
                    val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                    return gate.dispatchIfAllowed(tree.epoch) { windowStillMatches(tree) && node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: return false
                    val found = try { findAndSet(child, depth + 1) } finally {
                        @Suppress("DEPRECATION")
                        runCatching { child.recycle() }
                    }
                    if (found != null) return found
                }
                return null
            }
            return findAndSet(root, 0) ?: false
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    companion object {
        @Volatile var instanceRef: WeakReference<BakoGuiAccessibilityService>? = null
        internal val gate = GuiAutomationGate()
    }
}

object FlavorGuiBridge : DeviceGuiController {
    override val isSupported: Boolean = true

    override fun isServiceEnabled(context: Context): Boolean = BakoGuiAccessibilityService.instanceRef?.get() != null

    override fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    override fun captureScreen(maxNodes: Int): Result<UiScreenSnapshot> {
        val svc = BakoGuiAccessibilityService.instanceRef?.get()
            ?: return Result.failure(IllegalStateException("手机 GUI 无障碍服务未开启，请先在系统「无障碍 → Bako GUI 助手」中授权启用。"))
        return svc.captureCurrentTree(maxNodes.coerceIn(10, 120))
    }

    override suspend fun performAction(context: Context, action: GuiAction): Result<String> = runCatching {
        val svc = BakoGuiAccessibilityService.instanceRef?.get()
            ?: error("手机 GUI 无障碍服务未开启，请先在系统「无障碍 → Bako GUI 助手」中授权启用。")
        val prior = svc.lastInspectedTree
        svc.clearInspectedTree() // Every action consumes the prior snapshot, even on failure.
        val epoch = BakoGuiAccessibilityService.gate.activeEpoch() ?: error(GuiSafetyPolicy.AUTOMATION_PAUSED)
        val fresh = svc.verifyCurrentTree(120, epoch)
        require(prior != null && prior.epoch == fresh.epoch && prior.windowId == fresh.windowId &&
            prior.screen.packageName == fresh.screen.packageName && prior.bounds == fresh.bounds &&
            prior.screen.nodes == fresh.screen.nodes.take(prior.screen.nodes.size)) { "界面已变化，请重新读取并获得用户确认。" }

        if (action is GuiAction.LaunchApp) {
            val pm = context.packageManager
            val query = action.appQuery.trim()
            require(query.isNotBlank()) { "应用名称为空" }
            val exactIntent = pm.getLaunchIntentForPackage(query)
            val chosen = exactIntent ?: run {
                val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val match = pm.queryIntentActivities(mainIntent, 0).firstOrNull { info ->
                    val label = info.loadLabel(pm)?.toString().orEmpty()
                    val pkg = info.activityInfo?.packageName.orEmpty()
                    label.contains(query, ignoreCase = true) || pkg.contains(query, ignoreCase = true)
                }
                match?.activityInfo?.packageName?.let { pm.getLaunchIntentForPackage(it) }
            } ?: error("未找到可启动的应用")
            val targetPackage = chosen.component?.packageName.orEmpty()
            check(targetPackage.isNotBlank()) { GuiSafetyPolicy.UNVERIFIED_SCREEN_BLOCKED }
            check(GuiSafetyPolicy.detectSensitiveScreen(targetPackage, listOf(query), false) == null) { GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED }
            chosen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            check(svc.launchVerifiedApp(context, fresh, chosen)) { "应用启动被取消或界面已变化" }
            return@runCatching "已启动应用：$query"
        }

        val r = fresh.bounds
        fun x(f: Float) = r.left + r.width() * f
        fun y(f: Float) = r.top + r.height() * f
        when (action) {
            is GuiAction.TapPoint -> {
                check(svc.dispatchTap(fresh, action.x, action.y)) { "点击失败或被取消" }
                "已点击坐标 (" + action.x + ", " + action.y + ")"
            }
            is GuiAction.ClickNode -> {
                val node = svc.verifiedNodeForAction(action.nodeId, fresh, prior)
                check(svc.dispatchTap(fresh, node.centerX, node.centerY)) { "点击节点失败或被取消" }
                "已点击节点 #" + action.nodeId
            }
            is GuiAction.InputText -> {
                val node = action.nodeId?.let { svc.verifiedNodeForAction(it, fresh, prior) }
                check(svc.setTextOnFocusedOrNode(fresh, node, action.text)) { "未能向目标输入框写入文本" }
                "已写入文本（" + action.text.length + " 字）"
            }
            is GuiAction.Scroll -> {
                val dir = action.direction.lowercase(Locale.ROOT)
                val ok = when (dir) {
                    "down", "scroll_down" -> svc.dispatchSwipe(fresh, x(0.5f), y(0.72f), x(0.5f), y(0.28f))
                    "up", "scroll_up" -> svc.dispatchSwipe(fresh, x(0.5f), y(0.28f), x(0.5f), y(0.72f))
                    "left", "scroll_left" -> svc.dispatchSwipe(fresh, x(0.80f), y(0.5f), x(0.20f), y(0.5f))
                    "right", "scroll_right" -> svc.dispatchSwipe(fresh, x(0.20f), y(0.5f), x(0.80f), y(0.5f))
                    else -> error("不支持的滑动方向")
                }
                check(ok) { "滑动失败或被取消" }
                "已向 $dir 滑动屏幕"
            }
            is GuiAction.GlobalNav -> {
                val code = when (action.command.lowercase(Locale.ROOT)) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> error("不支持的系统导航命令")
                }
                check(svc.performVerifiedNavigation(fresh, code)) { "系统导航失败或被取消" }
                "已执行系统导航：" + action.command
            }
            is GuiAction.LaunchApp -> "" // handled above
        }
    }

    override fun emergencyStop() {
        BakoGuiAccessibilityService.gate.stop()
        BakoGuiAccessibilityService.instanceRef?.get()?.clearInspectedTree()
    }

    override fun isEmergencyStopped(): Boolean = BakoGuiAccessibilityService.gate.isPaused()

    override fun resumeAutomation(): Boolean {
        val svc = BakoGuiAccessibilityService.instanceRef?.get() ?: return false
        svc.clearInspectedTree()
        BakoGuiAccessibilityService.gate.resume()
        return true
    }
}
