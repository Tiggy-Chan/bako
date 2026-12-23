package com.tiggy.bako.gui

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Community-flavor-only opt-in AccessibilityService allowing Bako's Agent to read structured
 * screen UI trees (with strict password redaction & sensitive-screen flagging) and perform
 * user-approved taps, text entry, scrolling, and navigation.
 *
 * Strictly excluded from the `playStore` product flavor.
 */
class BakoGuiAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instanceRef?.get() === this) instanceRef = null
        cachedNodeBounds.clear()
        super.onDestroy()
    }

    fun captureCurrentTree(maxNodes: Int): Result<UiScreenSnapshot> = runCatching {
        val root = rootInActiveWindow ?: error("无法读取当前窗口，请确认系统无障碍服务已开启")
        val pkg = root.packageName?.toString().orEmpty()
        cachedNodeBounds.clear()
        val nodes = mutableListOf<UiNodeSnapshot>()
        val visibleTexts = mutableListOf<String>()
        var hasPassword = false
        var nextId = 1

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28 || nodes.size >= maxNodes) return
            val isPwd = node.isPassword
            if (isPwd) hasPassword = true
            val text = GuiSafetyPolicy.redactNodeText(node.text?.toString(), isPwd)
            val desc = GuiSafetyPolicy.redactNodeText(node.contentDescription?.toString(), isPwd)
            val clickable = node.isClickable
            val editable = node.isEditable
            val viewId = node.viewIdResourceName.orEmpty()
            val cls = node.className?.toString().orEmpty()
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() > 0 && rect.height() > 0

            if (validBounds && (text.isNotBlank() || desc.isNotBlank() || clickable || editable)) {
                val id = nextId++
                cachedNodeBounds[id] = Rect(rect)
                if (text.isNotBlank() && !isPwd) visibleTexts += text
                if (desc.isNotBlank() && !isPwd) visibleTexts += desc
                nodes += UiNodeSnapshot(
                    nodeId = id,
                    text = text,
                    contentDesc = desc,
                    className = cls,
                    viewId = viewId,
                    bounds = "[${rect.left},${rect.top}][${rect.right},${rect.bottom}]",
                    centerX = rect.centerX(),
                    centerY = rect.centerY(),
                    clickable = clickable,
                    editable = editable,
                    isPassword = isPwd
                )
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }

        visit(root, 0)
        @Suppress("DEPRECATION")
        runCatching { root.recycle() }
        val warning = GuiSafetyPolicy.detectSensitiveScreen(pkg, visibleTexts, hasPassword)
        UiScreenSnapshot(packageName = pkg, nodes = nodes, sensitiveWarning = warning)
    }

    suspend fun dispatchTap(x: Int, y: Int): Boolean = suspendCancellableCoroutine { cont ->
        if (emergencyStopped.get()) { cont.resume(false); return@suspendCancellableCoroutine }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean = suspendCancellableCoroutine { cont ->
        if (emergencyStopped.get()) { cont.resume(false); return@suspendCancellableCoroutine }
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(false)
    }

    fun setTextOnFocusedOrNode(nodeId: Int?, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val targetRect = nodeId?.let { cachedNodeBounds[it] }
        fun findTarget(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 28) return null
            if (targetRect != null) {
                val r = Rect(); node.getBoundsInScreen(r)
                if (r == targetRect && node.isEditable) return node
            } else if (node.isFocused && node.isEditable) {
                return node
            }
            for (i in 0 until node.childCount) {
                val found = findTarget(node.getChild(i), depth + 1)
                if (found != null) return found
            }
            return null
        }
        val target = findTarget(root, 0) ?: return false
        if (target.isPassword) return false // Never inject or read password fields programmatically
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    companion object {
        @Volatile var instanceRef: WeakReference<BakoGuiAccessibilityService>? = null
        val cachedNodeBounds = ConcurrentHashMap<Int, Rect>()
        val emergencyStopped = AtomicBoolean(false)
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
        BakoGuiAccessibilityService.emergencyStopped.set(false)
        return svc.captureCurrentTree(maxNodes.coerceIn(10, 120))
    }

    override suspend fun performAction(context: Context, action: GuiAction): Result<String> = runCatching {
        BakoGuiAccessibilityService.emergencyStopped.set(false)
        if (action is GuiAction.LaunchApp) {
            val pm = context.packageManager
            val query = action.appQuery.trim()
            val exactIntent = pm.getLaunchIntentForPackage(query)
            val chosen = exactIntent ?: run {
                val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val match = pm.queryIntentActivities(mainIntent, 0).firstOrNull { info ->
                    val label = info.loadLabel(pm)?.toString().orEmpty()
                    val pkg = info.activityInfo?.packageName.orEmpty()
                    label.contains(query, ignoreCase = true) || pkg.contains(query, ignoreCase = true)
                }
                match?.activityInfo?.packageName?.let { pm.getLaunchIntentForPackage(it) }
            } ?: error("未找到可启动的应用：$query")
            chosen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chosen)
            return@runCatching "已启动应用：$query"
        }
        val svc = BakoGuiAccessibilityService.instanceRef?.get()
            ?: error("手机 GUI 无障碍服务未开启，请先在系统「无障碍 → Bako GUI 助手」中授权启用。")
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(720f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(1280f)
        when (action) {
            is GuiAction.TapPoint -> {
                check(svc.dispatchTap(action.x, action.y)) { "点击坐标 (${action.x}, ${action.y}) 失败或被取消" }
                "已点击坐标 (${action.x}, ${action.y})"
            }
            is GuiAction.ClickNode -> {
                val rect = BakoGuiAccessibilityService.cachedNodeBounds[action.nodeId]
                    ?: error("未找到节点 #${action.nodeId}，请先调用 gui_inspect_screen 刷新界面")
                check(svc.dispatchTap(rect.centerX(), rect.centerY())) { "点击节点 #${action.nodeId} 失败" }
                "已点击节点 #${action.nodeId} (${rect.centerX()}, ${rect.centerY()})"
            }
            is GuiAction.InputText -> {
                check(svc.setTextOnFocusedOrNode(action.nodeId, action.text)) { "未能向目标输入框写入文本（可能未聚焦、不可编辑或为密码框）" }
                "已写入文本（${action.text.length} 字）"
            }
            is GuiAction.Scroll -> {
                val dir = action.direction.lowercase(Locale.ROOT)
                val ok = when (dir) {
                    "down", "scroll_down" -> svc.dispatchSwipe(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f)
                    "up", "scroll_up" -> svc.dispatchSwipe(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.72f)
                    "left", "scroll_left" -> svc.dispatchSwipe(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
                    "right", "scroll_right" -> svc.dispatchSwipe(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
                    else -> error("不支持的滑动方向：$dir")
                }
                check(ok) { "滑动 $dir 失败" }
                "已向 $dir 滑动屏幕"
            }
            is GuiAction.GlobalNav -> {
                val code = when (action.command.lowercase(Locale.ROOT)) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> error("不支持的系统导航命令：${action.command}")
                }
                check(svc.performGlobalAction(code)) { "执行系统导航 ${action.command} 失败" }
                "已执行系统导航：${action.command}"
            }
            is GuiAction.LaunchApp -> "" // handled above
        }
    }

    override fun emergencyStop() {
        BakoGuiAccessibilityService.emergencyStopped.set(true)
    }
}
