package com.tiggy.bako.pets.overlay

import android.Manifest
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.tiggy.bako.MainActivity
import com.tiggy.bako.engine.AudioRecorderHelper
import com.tiggy.bako.engine.InferenceKeepAliveManager
import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.pets.PetBitmapCache
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.PetPack
import com.tiggy.bako.pets.PetRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Clean-room Android system overlay (`TYPE_APPLICATION_OVERLAY`) floating companion pet.
 *
 * Capabilities:
 * - Edge-snapping drag with position persistence (left/right edge + vertical fraction)
 * - Auto-hides while Bako is in foreground; supports "When Active" vs "Always" display modes
 * - Real-time observation of Wan2.2 video, YuE2 music, Agent & pending high-risk tool approvals
 * - Single tap: playful reaction / live progress bubble
 * - Double tap: jump directly into Bako (prioritizing pending tool approval or latest reply)
 * - Long press: half-wheel radial menu (auto-mirrored left/right, small-screen vertical list fallback)
 * - Inline tool-approval Allow/Deny buttons right inside the floating bubble
 * - Floating Quick-Ask bar with offline SenseVoice voice dictation & local/remote chat inference
 */
class FloatingPetService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var audioRecorder: AudioRecorderHelper

    private var petRoot: FrameLayout? = null
    private var petImageView: ImageView? = null
    private var petParams: WindowManager.LayoutParams? = null

    private var bubbleRoot: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleDismissRunnable: Runnable? = null

    private var radialRoot: FrameLayout? = null
    private var radialParams: WindowManager.LayoutParams? = null

    private var askRoot: LinearLayout? = null
    private var askParams: WindowManager.LayoutParams? = null
    private var askInput: EditText? = null
    private var askMicBtn: TextView? = null
    private var askStatusText: TextView? = null

    private var activeQuickAskJob: Job? = null
    private var isVoiceRecording = false
    private var voiceTempFile: File? = null
    private var lastLoadedKey: String = ""
    private var lastMood: PetMood = PetMood.Idle
    private var recentlyCompletedUntilMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        audioRecorder = AudioRecorderHelper(serviceScope)
        PetRepository.ensureInitialized(this)
        FloatingPetController.ensureInitialized(this)
        ComputeTargetManager.ensureInitialized(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!OemBackgroundGuide.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensurePetWindowAttached()
        startObservingState()
        return START_STICKY
    }

    override fun onDestroy() {
        dismissAskBar()
        dismissRadialMenu()
        dismissBubble()
        removePetWindow()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startObservingState() {
        serviceScope.launch {
            combine(
                FloatingPetController.config,
                FloatingPetController.appInForeground,
                PetRepository.state,
                InferenceKeepAliveManager.state
            ) { cfg, inFg, petState, bgTask ->
                QuadState(cfg, inFg, petState, bgTask)
            }.collect { (cfg, inFg, petState, bgTask) ->
                if (!cfg.enabled || !OemBackgroundGuide.canDrawOverlays(this@FloatingPetService)) {
                    stopSelf()
                    return@collect
                }
                val live = petState.liveStatus
                val effectiveMood = when {
                    live.hasPendingApproval -> PetMood.Approval
                    bgTask != null -> PetMood.Working
                    live.mood == PetMood.Error -> PetMood.Error
                    live.mood == PetMood.Thinking || live.mood == PetMood.Working -> live.mood
                    System.currentTimeMillis() < recentlyCompletedUntilMs -> PetMood.Happy
                    else -> PetMood.Idle
                }
                if ((lastMood == PetMood.Thinking || lastMood == PetMood.Working) && effectiveMood == PetMood.Idle) {
                    recentlyCompletedUntilMs = System.currentTimeMillis() + 8_000L
                }
                lastMood = effectiveMood

                val hasActiveOrAlert = live.hasPendingApproval ||
                    bgTask != null ||
                    effectiveMood == PetMood.Thinking ||
                    effectiveMood == PetMood.Working ||
                    effectiveMood == PetMood.Error ||
                    System.currentTimeMillis() < recentlyCompletedUntilMs

                val shouldShow = FloatingPetGeometry.shouldShowFloatingPet(
                    config = cfg,
                    hasOverlayPermission = OemBackgroundGuide.canDrawOverlays(this@FloatingPetService),
                    appInForeground = inFg,
                    hasActiveWorkOrAlert = hasActiveOrAlert
                )

                val root = petRoot ?: return@collect
                if (!shouldShow) {
                    root.visibility = View.GONE
                    dismissRadialMenu()
                    dismissAskBar()
                    dismissBubble()
                    return@collect
                }

                root.visibility = View.VISIBLE
                val pack = petState.activePet
                if (pack != null) {
                    val baseDp = (64f * petState.settings.scale.coerceIn(0.6f, 1.8f)).roundToInt()
                    val sizePx = dp(baseDp)
                    petParams?.let { lp ->
                        if (lp.width != sizePx || lp.height != sizePx) {
                            lp.width = sizePx
                            lp.height = sizePx
                            runCatching { windowManager.updateViewLayout(root, lp) }
                        }
                    }
                    updatePetSprite(pack, effectiveMood)
                }

                // Automatically surface approval or background-task alerts in floating bubble
                if (live.hasPendingApproval) {
                    showApprovalBubble(
                        toolName = live.pendingApprovalTool ?: "工具调用",
                        summary = live.pendingApprovalSummary.orEmpty()
                    )
                } else if (bgTask != null && !petState.settings.quietMode) {
                    val pctText = bgTask.fraction?.let { " ${(it * 100f).roundToInt()}%" }.orEmpty()
                    showStatusBubble("${bgTask.title}$pctText\n${bgTask.detail}", autoDismissMs = 0L)
                }
            }
        }
    }

    private fun updatePetSprite(pack: PetPack, mood: PetMood) {
        val ref = pack.resolveSpriteRef(mood)
        val key = "${pack.id}:$ref"
        if (key == lastLoadedKey) return
        lastLoadedKey = key
        serviceScope.launch(Dispatchers.IO) {
            val bmp = PetBitmapCache.loadBitmapSync(this@FloatingPetService, pack, ref, maxSidePx = 320)
            withContext(Dispatchers.Main) {
                if (bmp != null) petImageView?.setImageBitmap(bmp)
            }
        }
    }

    private fun ensurePetWindowAttached() {
        if (petRoot != null) return
        val metrics = resources.displayMetrics
        val cfg = FloatingPetController.config.value
        val petSizePx = dp(64)
        val snap = FloatingPetGeometry.snapToEdge(
            currentXPx = if (cfg.edgeSide == FloatingEdgeSide.Left) 0 else metrics.widthPixels,
            currentYPx = (metrics.heightPixels * cfg.yFraction).roundToInt(),
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels,
            petSizePx = petSizePx,
            edgeMarginPx = dp(6)
        )

        val container = FrameLayout(this)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Bako Companion"
        }
        container.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val params = WindowManager.LayoutParams(
            petSizePx,
            petSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = snap.snappedXPx
            y = snap.snappedYPx
        }

        attachTouchController(container, params)
        runCatching {
            windowManager.addView(container, params)
            petRoot = container
            petImageView = img
            petParams = params
        }
    }

    private fun attachTouchController(view: View, params: WindowManager.LayoutParams) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong().coerceIn(380L, 650L)
        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong().coerceIn(220L, 360L)

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressed = false
        var lastTapTimeMs = 0L
        var singleTapRunnable: Runnable? = null

        val longPressRunnable = Runnable {
            if (!dragging) {
                longPressed = true
                dismissBubble()
                toggleRadialMenu()
            }
        }

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        dismissRadialMenu()
                        dismissBubble()
                    }
                    if (dragging) {
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        snapViewToEdge(v, params)
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTimeMs <= doubleTapTimeout) {
                            singleTapRunnable?.let(mainHandler::removeCallbacks)
                            lastTapTimeMs = 0L
                            onPetDoubleTap()
                        } else {
                            lastTapTimeMs = now
                            val r = Runnable { onPetSingleTap(v) }
                            singleTapRunnable = r
                            mainHandler.postDelayed(r, doubleTapTimeout)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapViewToEdge(view: View, params: WindowManager.LayoutParams) {
        val metrics = resources.displayMetrics
        val target = FloatingPetGeometry.snapToEdge(
            currentXPx = params.x,
            currentYPx = params.y,
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels,
            petSizePx = params.width,
            edgeMarginPx = dp(6)
        )
        val fromX = params.x
        val fromY = params.y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                params.x = (fromX + (target.snappedXPx - fromX) * f).roundToInt()
                params.y = (fromY + (target.snappedYPx - fromY) * f).roundToInt()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            start()
        }
        FloatingPetController.saveAnchor(this, target.side, target.yFraction)
    }

    private fun onPetSingleTap(view: View) {
        dismissRadialMenu()
        view.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80L).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
        }.start()

        val petState = PetRepository.state.value
        val live = petState.liveStatus
        val bg = InferenceKeepAliveManager.state.value
        if (live.hasPendingApproval) {
            showApprovalBubble(live.pendingApprovalTool ?: "高危操作", live.pendingApprovalSummary.orEmpty())
            return
        }
        val text = when {
            bg != null -> {
                val pct = bg.fraction?.let { " ${(it * 100f).roundToInt()}%" }.orEmpty()
                "${bg.title}$pct\n${bg.detail}"
            }
            !live.bubbleText.isNullOrBlank() -> live.bubbleText
            else -> {
                val pet = petState.activePet
                (pet?.quotes?.tapHead.orEmpty() + pet?.quotes?.idle.orEmpty()).randomOrNull()
                    ?: "双击打开对话，长按展开快捷菜单。"
            }
        }
        showStatusBubble(text, autoDismissMs = 3_600L)
    }

    private fun onPetDoubleTap() {
        dismissRadialMenu()
        dismissBubble()
        dismissAskBar()
        openBakoChat(focusUrgent = true)
    }

    private fun openBakoChat(focusUrgent: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra(MainActivity.EXTRA_OPEN_DOMAIN, "Conversation")
            putExtra(MainActivity.EXTRA_FOCUS_URGENT, focusUrgent)
        }
        runCatching { startActivity(intent) }
    }

    // -------------------------------------------------------------------------
    // Floating Status & Inline Tool-Approval Bubble
    // -------------------------------------------------------------------------

    private fun showStatusBubble(message: String, autoDismissMs: Long) {
        val lpPet = petParams ?: return
        dismissBubble()
        val bubble = createQuietCardContainer()
        val tv = TextView(this).apply {
            text = message
            setTextColor(0xFF1A1D24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        bubble.addView(tv)
        bubble.setOnClickListener {
            dismissBubble()
            openBakoChat(focusUrgent = true)
        }
        attachBubbleNearPet(bubble, lpPet)
        if (autoDismissMs > 0L) {
            val r = Runnable { dismissBubble() }
            bubbleDismissRunnable = r
            mainHandler.postDelayed(r, autoDismissMs)
        }
    }

    private fun showApprovalBubble(toolName: String, summary: String) {
        val lpPet = petParams ?: return
        dismissBubble()
        val card = createQuietCardContainer()
        val title = TextView(this).apply {
            text = "等待确认：$toolName"
            setTextColor(0xFF1A1D24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        card.addView(title)
        if (summary.isNotBlank()) {
            val sub = TextView(this).apply {
                text = summary.take(80)
                setTextColor(0xFF5D6575.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, dp(6))
            }
            card.addView(sub)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val denyBtn = makePillButton("拒绝", bgColor = 0xFFF2F3F7.toInt(), textColor = 0xFFD9383A.toInt()) {
            PetRepository.resolvePendingApproval(false)
            dismissBubble()
        }
        val allowBtn = makePillButton("允许执行", bgColor = 0xFF3A6FE0.toInt(), textColor = Color.WHITE) {
            PetRepository.resolvePendingApproval(true)
            dismissBubble()
        }
        btnRow.addView(denyBtn)
        btnRow.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        btnRow.addView(allowBtn)
        card.addView(btnRow)
        attachBubbleNearPet(card, lpPet)
    }

    private fun attachBubbleNearPet(bubble: LinearLayout, lpPet: WindowManager.LayoutParams) {
        val metrics = resources.displayMetrics
        val bubbleWidth = dp(224)
        val dockedLeft = FloatingPetController.config.value.edgeSide == FloatingEdgeSide.Left
        val bx = if (dockedLeft) {
            (lpPet.x + lpPet.width + dp(8)).coerceAtMost(metrics.widthPixels - bubbleWidth - dp(8))
        } else {
            (lpPet.x - bubbleWidth - dp(8)).coerceAtLeast(dp(8))
        }
        val by = (lpPet.y - dp(8)).coerceIn(dp(32), metrics.heightPixels - dp(140))
        val params = WindowManager.LayoutParams(
            bubbleWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bx
            y = by
        }
        runCatching {
            windowManager.addView(bubble, params)
            bubbleRoot = bubble
            bubbleParams = params
        }
    }

    private fun dismissBubble() {
        bubbleDismissRunnable?.let(mainHandler::removeCallbacks)
        bubbleDismissRunnable = null
        bubbleRoot?.let { runCatching { windowManager.removeView(it) } }
        bubbleRoot = null
        bubbleParams = null
    }

    // -------------------------------------------------------------------------
    // Half-Wheel Radial Menu (auto-mirrored left/right + small-screen fallback)
    // -------------------------------------------------------------------------

    private fun toggleRadialMenu() {
        if (radialRoot != null) {
            dismissRadialMenu()
            return
        }
        val lpPet = petParams ?: return
        val metrics = resources.displayMetrics
        val screenWDp = metrics.widthPixels / metrics.density
        val screenHDp = metrics.heightPixels / metrics.density
        val side = FloatingPetController.config.value.edgeSide

        val actions = listOf(
            "问一句" to {
                dismissRadialMenu()
                showAskBar(autoStartVoice = false)
            },
            "语音提问" to {
                dismissRadialMenu()
                showAskBar(autoStartVoice = true)
            },
            "打开对话" to {
                dismissRadialMenu()
                openBakoChat(focusUrgent = true)
            },
            "今天隐藏" to {
                dismissRadialMenu()
                FloatingPetController.hideForToday(this)
            }
        )

        val layout = FloatingPetGeometry.computeRadialMenuLayout(
            dockedSide = side,
            screenWidthDp = screenWDp,
            screenHeightDp = screenHDp,
            itemCount = actions.size,
            radiusPx = dp(96)
        )

        val overlay = FrameLayout(this).apply {
            setOnClickListener { dismissRadialMenu() }
        }

        if (layout.useCompactListFallback) {
            val listCard = createQuietCardContainer()
            actions.forEachIndexed { idx, (label, action) ->
                val row = makePillButton(label, bgColor = 0xFFF5F6FA.toInt(), textColor = 0xFF1A1D24.toInt(), onClick = action)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                if (idx > 0) lp.topMargin = dp(6)
                listCard.addView(row, lp)
            }
            val listW = dp(132)
            val lx = if (layout.opensTowardRight) (lpPet.x + lpPet.width + dp(8)) else (lpPet.x - listW - dp(8))
            val ly = (lpPet.y - dp(40)).coerceIn(dp(40), metrics.heightPixels - dp(220))
            val flp = FrameLayout.LayoutParams(listW, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = lx.coerceIn(dp(8), metrics.widthPixels - listW - dp(8))
                topMargin = ly
            }
            overlay.addView(listCard, flp)
        } else {
            val centerX = lpPet.x + lpPet.width / 2
            val centerY = lpPet.y + lpPet.height / 2
            val pillW = dp(82)
            val pillH = dp(34)
            actions.forEachIndexed { i, (label, action) ->
                val slot = layout.slots[i]
                val btn = makePillButton(label, bgColor = 0xF5FFFFFF.toInt(), textColor = 0xFF1A1D24.toInt(), onClick = action)
                val flp = FrameLayout.LayoutParams(pillW, pillH).apply {
                    leftMargin = (centerX + slot.dxPx - pillW / 2).coerceIn(dp(8), metrics.widthPixels - pillW - dp(8))
                    topMargin = (centerY + slot.dyPx - pillH / 2).coerceIn(dp(36), metrics.heightPixels - pillH - dp(36))
                }
                overlay.addView(btn, flp)
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        runCatching {
            windowManager.addView(overlay, params)
            radialRoot = overlay
            radialParams = params
        }
    }

    private fun dismissRadialMenu() {
        radialRoot?.let { runCatching { windowManager.removeView(it) } }
        radialRoot = null
        radialParams = null
    }

    // -------------------------------------------------------------------------
    // Floating Quick-Ask Bar + Offline SenseVoice Voice Dictation
    // -------------------------------------------------------------------------

    private fun showAskBar(autoStartVoice: Boolean) {
        dismissAskBar()
        dismissBubble()
        val card = createQuietCardContainer()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val petName = PetRepository.state.value.activePet?.name ?: "Bako 娘"
        val titleView = TextView(this).apply {
            text = "向 $petName 问一句"
            setTextColor(0xFF1A1D24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makePillButton("关闭", bgColor = 0xFFF2F3F7.toInt(), textColor = 0xFF5D6575.toInt()) {
            dismissAskBar()
        }
        header.addView(titleView)
        header.addView(closeBtn)
        card.addView(header)

        val statusTv = TextView(this).apply {
            text = ""
            setTextColor(0xFF5D6575.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(4))
        }
        askStatusText = statusTv
        card.addView(statusTv)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val edit = EditText(this).apply {
            hint = "输入问题，或点击语音离线转写…"
            setHintTextColor(0xFF8C94A4.toInt())
            setTextColor(0xFF1A1D24.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = GradientDrawable().apply {
                setColor(0xFFF5F6FA.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(1, 0xFFDCE1EC.toInt())
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitQuickAsk()
                    true
                } else false
            }
        }
        askInput = edit

        val micBtn = makePillButton("语音", bgColor = 0xFFF2F3F7.toInt(), textColor = 0xFF1A1D24.toInt()) {
            toggleQuickAskVoice()
        }
        askMicBtn = micBtn

        val sendBtn = makePillButton("发送", bgColor = 0xFF3A6FE0.toInt(), textColor = Color.WHITE) {
            submitQuickAsk()
        }

        inputRow.addView(edit)
        inputRow.addView(View(this), LinearLayout.LayoutParams(dp(6), 1))
        inputRow.addView(micBtn)
        inputRow.addView(View(this), LinearLayout.LayoutParams(dp(6), 1))
        inputRow.addView(sendBtn)
        card.addView(inputRow)

        val metrics = resources.displayMetrics
        val barWidth = (metrics.widthPixels - dp(24)).coerceAtMost(dp(380))
        val params = WindowManager.LayoutParams(
            barWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(76)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        runCatching {
            windowManager.addView(card, params)
            askRoot = card
            askParams = params
            edit.requestFocus()
        }
        if (autoStartVoice) {
            toggleQuickAskVoice()
        }
    }

    private fun toggleQuickAskVoice() {
        if (isVoiceRecording) {
            isVoiceRecording = false
            askMicBtn?.text = "转写中"
            askStatusText?.apply {
                text = "正在用本地 SenseVoice 识别语音…"
                visibility = View.VISIBLE
            }
            serviceScope.launch {
                val stopped = audioRecorder.stop()
                val wav = stopped?.first ?: voiceTempFile
                if (wav == null || !wav.isFile) {
                    askMicBtn?.text = "语音"
                    askStatusText?.text = "录音过短，请重试"
                    return@launch
                }
                val res = runCatching {
                    withContext(Dispatchers.IO) {
                        ComputeTargetManager.backendFor(this@FloatingPetService).transcribeAudio(wav, language = "auto").text
                    }
                }
                wav.delete()
                askMicBtn?.text = "语音"
                res.onSuccess { text ->
                    val clean = text.trim()
                    if (clean.isNotEmpty()) {
                        askInput?.setText(clean)
                        askInput?.setSelection(clean.length)
                        askStatusText?.text = "已转写，点击发送即可提问"
                    } else {
                        askStatusText?.text = "未识别到清晰语音"
                    }
                }.onFailure { err ->
                    askStatusText?.text = err.message ?: "请先下载 SenseVoice 模型或连接远端 Bako"
                }
            }
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Toast.makeText(this, "请先在 Bako 内授予麦克风权限", Toast.LENGTH_SHORT).show()
            return
        }
        val outFile = File(cacheDir, "floating_ask_${System.currentTimeMillis()}.wav")
        voiceTempFile = outFile
        val startRes = audioRecorder.start(outFile)
        if (startRes.isSuccess) {
            isVoiceRecording = true
            askMicBtn?.text = "停止"
            askStatusText?.apply {
                text = "正在录音… 再次点击「停止」离线转写"
                visibility = View.VISIBLE
            }
        } else {
            askStatusText?.apply {
                text = startRes.exceptionOrNull()?.message ?: "无法启动麦克风"
                visibility = View.VISIBLE
            }
        }
    }

    private fun submitQuickAsk() {
        val question = askInput?.text?.toString()?.trim().orEmpty()
        if (question.isEmpty()) return
        dismissAskBar()
        showStatusBubble("思考中…", autoDismissMs = 0L)
        activeQuickAskJob?.cancel()
        activeQuickAskJob = serviceScope.launch {
            val sys = "你是简洁可靠的桌面助手。请用 1–3 句简明回答。${PetRepository.effectiveSystemPromptSuffix()}"
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    val backend = ComputeTargetManager.backendFor(this@FloatingPetService)
                    val chatModel = backend.listReadyModels().firstOrNull { it.modality == "chat" }?.id.orEmpty()
                    backend.chatCompletion(
                        requestedModelId = chatModel,
                        messages = listOf("system" to sys, "user" to question),
                        maxTokens = 256
                    ).text.trim()
                }
            }
            res.onSuccess { reply ->
                val clean = reply.ifBlank { "已完成，点我查看详情。" }
                PetRepository.publishLiveStatus { it.copy(mood = PetMood.Happy, lastAssistantSnippet = clean.take(96)) }
                showStatusBubble(clean.take(180), autoDismissMs = 9_000L)
            }.onFailure { err ->
                showStatusBubble(err.message ?: "请先准备本地对话模型或连接远端 Bako", autoDismissMs = 5_000L)
            }
        }
    }

    private fun dismissAskBar() {
        if (isVoiceRecording) {
            isVoiceRecording = false
            serviceScope.launch { audioRecorder.cancel() }
        }
        askRoot?.let { runCatching { windowManager.removeView(it) } }
        askRoot = null
        askParams = null
        askInput = null
        askMicBtn = null
        askStatusText = null
    }

    private fun removePetWindow() {
        petRoot?.let { runCatching { windowManager.removeView(it) } }
        petRoot = null
        petImageView = null
        petParams = null
    }

    private fun createQuietCardContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(0xF7FFFFFF.toInt())
            cornerRadius = dp(14).toFloat()
            setStroke(1, 0xFFD8DEE9.toInt())
        }
        elevation = dp(6).toFloat()
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun makePillButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(999).toFloat()
            setStroke(1, 0x22000000)
        }
        elevation = dp(3).toFloat()
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private data class QuadState(
        val config: FloatingPetConfig,
        val inForeground: Boolean,
        val petState: com.tiggy.bako.pets.PetManagerState,
        val bgTask: com.tiggy.bako.engine.ActiveInferenceNotification?
    )
}
