package com.tiggy.bako.ui

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmUiState
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.data.LlmMessageStatus
import com.tiggy.bako.engine.InferenceKeepAliveManager
import com.tiggy.bako.pets.PetBitmapCache
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.PetRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Clean-room, quiet iOS-style In-App Pet perched above the chat composer.
 * Reflects real Bako inference/agent/approval state, supports horizontal drag positioning,
 * tap quotes, long-press quick menu, 50%–300% scaling, and quiet mode.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun InAppPetBar(
    llmState: LlmUiState,
    speechViewModel: SpeechViewModel? = null,
    onOpenPicker: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val petState by PetRepository.state.collectAsStateWithLifecycle()
    val bgTask by InferenceKeepAliveManager.state.collectAsStateWithLifecycle()
    val settings = petState.settings
    val pet = petState.activePet

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(settings.snoozeUntilMs) {
        if (settings.snoozeUntilMs > System.currentTimeMillis()) {
            delay((settings.snoozeUntilMs - System.currentTimeMillis()).coerceAtMost(60_000L) + 100L)
            nowMs = System.currentTimeMillis()
        }
    }

    if (!settings.enabledInApp || pet == null || settings.isSnoozed(nowMs)) return

    // Derive real companion mood + truthful status text from live Bako engine state
    val lastMsg = llmState.conversation?.messages?.lastOrNull()
    var recentlyCompletedUntilMs by remember { mutableLongStateOf(0L) }
    var prevPhase by remember { mutableStateOf(llmState.phase) }
    LaunchedEffect(llmState.phase, lastMsg?.status) {
        if (prevPhase != LlmPhase.Idle && llmState.phase == LlmPhase.Idle && lastMsg?.status == LlmMessageStatus.Complete) {
            recentlyCompletedUntilMs = System.currentTimeMillis() + 6_000L
            delay(6_100L)
            nowMs = System.currentTimeMillis()
        }
        prevPhase = llmState.phase
    }

    val activeMood = remember(
        llmState.phase,
        llmState.pendingApproval,
        llmState.error,
        lastMsg?.reasoning,
        lastMsg?.toolTraces,
        bgTask,
        recentlyCompletedUntilMs,
        nowMs
    ) {
        when {
            llmState.pendingApproval != null -> PetMood.Approval
            !llmState.error.isNullOrBlank() -> PetMood.Error
            llmState.phase == LlmPhase.Loading || llmState.phase == LlmPhase.Generating -> {
                when {
                    !lastMsg?.toolTraces.isNullOrEmpty() -> PetMood.Working
                    !lastMsg?.reasoning.isNullOrBlank() && lastMsg?.content.isNullOrBlank() -> PetMood.Thinking
                    llmState.agentModeEnabled -> PetMood.Working
                    else -> PetMood.Thinking
                }
            }
            bgTask != null -> PetMood.Working
            recentlyCompletedUntilMs > nowMs -> PetMood.Happy
            else -> PetMood.Idle
        }
    }

    val statusBubbleText = remember(activeMood, llmState.pendingApproval, llmState.error, bgTask, pet.id) {
        when (activeMood) {
            PetMood.Approval -> trStaticApproval(llmState.pendingApproval?.toolName)
            PetMood.Error -> "刚刚出错了，看看详情吧"
            PetMood.Thinking -> pet.quotes.pick(pet.quotes.thinking, "思考中…")
            PetMood.Working -> bgTask?.detail?.takeIf { it.isNotBlank() }?.take(24)
                ?: pet.quotes.pick(pet.quotes.working, "运行工具中…")
            PetMood.Happy -> pet.quotes.pick(pet.quotes.happy, "完成啦！")
            PetMood.Sleepy, PetMood.Idle -> null
        }
    }

    var tapBubble by remember { mutableStateOf<String?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    val bounceScale = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()

    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    var spriteBitmap by remember(pet.id, activeMood) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(pet.id, activeMood) {
        spriteBitmap = PetBitmapCache.loadSpriteImage(context, pet, activeMood, maxSidePx = 384)
    }

    // Quiet mode hides ambient/tap bubbles but preserves critical tool-approval cues
    val visibleBubble = when {
        activeMood == PetMood.Approval -> statusBubbleText
        settings.quietMode -> null
        !tapBubble.isNullOrBlank() -> tapBubble
        else -> statusBubbleText
    }

    val petSizeDp = (58f * settings.scale.coerceIn(0.5f, 3.0f)).dp
    val density = LocalDensity.current
    var dragBias by remember(settings.horizontalBias) { mutableFloatStateOf(settings.horizontalBias) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
    ) {
        val maxWidthPx = with(density) { maxWidth.toPx() }
        val petWidthPx = with(density) { petSizeDp.toPx() }
        val travelPx = (maxWidthPx - petWidthPx).coerceAtLeast(1f)
        val xOffsetPx = (dragBias * travelPx).roundToInt().coerceIn(0, travelPx.roundToInt())

        Column(
            horizontalAlignment = if (dragBias > 0.55f) Alignment.End else Alignment.Start,
            modifier = Modifier.fillMaxWidth()
        ) {
            AnimatedVisibility(
                visible = !visibleBubble.isNullOrBlank(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                if (!visibleBubble.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = OmniColors.Raised,
                        border = BorderStroke(
                            0.5.dp,
                            if (activeMood == PetMood.Approval) OmniColors.Accent
                            else if (activeMood == PetMood.Error) OmniColors.Danger
                            else OmniColors.Line
                        ),
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .widthIn(max = 220.dp)
                    ) {
                        Text(
                            text = visibleBubble,
                            color = if (activeMood == PetMood.Error) OmniColors.Danger else OmniColors.Ink,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .offset { IntOffset(xOffsetPx, 0) }
                        .size(petSizeDp)
                        .graphicsLayer {
                            scaleX = bounceScale.value
                            scaleY = bounceScale.value
                        }
                        .pointerInput(travelPx) {
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    PetRepository.updateSettings(context) { it.copy(horizontalBias = dragBias) }
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    change.consume()
                                    dragBias = (dragBias + dragAmount / travelPx).coerceIn(0.02f, 0.98f)
                                }
                            )
                        }
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                scope.launch {
                                    if (!reducedMotion) {
                                        bounceScale.snapTo(0.88f)
                                        bounceScale.animateTo(
                                            1f,
                                            animationSpec = spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMedium
                                            )
                                        )
                                    }
                                    if (!settings.quietMode) {
                                        val pool = (pet.quotes.tapHead + pet.quotes.tapBody + pet.quotes.idle)
                                        tapBubble = pool.randomOrNull() ?: pet.name
                                        delay(3_200L)
                                        tapBubble = null
                                    }
                                }
                            },
                            onLongClick = { menuExpanded = true }
                        )
                ) {
                    val bmp = spriteBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = pet.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(petSizeDp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = OmniColors.Raised
                    ) {
                        DropdownMenuItem(
                            text = { Text(tr(R.string.pet_menu_switch), color = OmniColors.Ink) },
                            onClick = {
                                menuExpanded = false
                                onOpenPicker()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(tr(R.string.pet_menu_snooze_1h), color = OmniColors.Ink) },
                            onClick = {
                                menuExpanded = false
                                PetRepository.snoozeOneHour(context)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(tr(R.string.pet_menu_settings), color = OmniColors.Ink) },
                            onClick = {
                                menuExpanded = false
                                onOpenSettings()
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun trStaticApproval(toolName: String?): String =
    if (toolName.isNullOrBlank()) "等待你确认操作" else "需要确认：$toolName"
