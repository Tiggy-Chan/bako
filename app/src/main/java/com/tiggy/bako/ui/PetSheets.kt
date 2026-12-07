package com.tiggy.bako.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.BuildConfig
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.data.SpeechFamily
import com.tiggy.bako.data.SpeechSettings
import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.pets.PetBitmapCache
import com.tiggy.bako.pets.PetCustomization
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.PetPack
import com.tiggy.bako.pets.PetRepository
import com.tiggy.bako.pets.PetSettings
import com.tiggy.bako.pets.overlay.FloatingPetController
import com.tiggy.bako.pets.overlay.FloatingVisibilityMode
import kotlin.math.roundToInt

/**
 * Character picker modal sheet showing official Bako-chan, community AI-girls (community flavor only),
 * user-imported `.zip` packs, and a 1-tap local MOSS + BiRefNet DIY companion creator.
 */
@Composable
fun PetPickerSheet(
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val petState by PetRepository.state.collectAsStateWithLifecycle()
    var showDiyDialog by remember { mutableStateOf(false) }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            PetRepository.importZipPack(context, uri) { res ->
                res.onSuccess { pack ->
                    Toast.makeText(context, "已导入角色：${pack.name}", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "导入失败", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    OmniSheet(onDismiss = onDismiss, title = tr(R.string.pet_picker_title)) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    onClick = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    enabled = !petState.importing && !petState.diyRunning,
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Outlined.FolderZip, null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr(R.string.pet_import_zip), color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium)
                    }
                }
                Surface(
                    onClick = { showDiyDialog = true },
                    enabled = !petState.importing && !petState.diyRunning,
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Outlined.AutoFixHigh, null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr(R.string.pet_diy_create), color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            if (petState.importing || petState.diyRunning) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                        Text(
                            if (petState.diyRunning) petState.diyStage.ifBlank { "正在自制桌宠…" } else "正在导入角色包…",
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            petState.error?.let { err ->
                Text(err, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
            }

            petState.packs.forEach { pack ->
                val selected = pack.id == petState.settings.activePetId
                PetPackRow(
                    pack = pack,
                    selected = selected,
                    onSelect = {
                        PetRepository.selectPet(context, pack.id)
                        onDismiss()
                    },
                    onDelete = if (pack.isRemovable) ({ PetRepository.deleteCustomPet(context, pack.id) }) else null
                )
            }

            if (!BuildConfig.ENABLE_COMMUNITY_PETS) {
                Text(
                    tr(R.string.pet_playstore_pack_hint),
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall
                )
            } else {
                Text(
                    tr(R.string.pet_community_attribution_note),
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = {
                    onDismiss()
                    onOpenSettings()
                }) {
                    Text(tr(R.string.pet_menu_settings))
                }
            }
        }
    }

    if (showDiyDialog) {
        PetDiyCreatorDialog(
            onDismiss = { showDiyDialog = false },
            onCreate = { name, visual, persona ->
                showDiyDialog = false
                PetRepository.createDiyPet(context, name, visual, persona) { res ->
                    res.onSuccess { pack ->
                        Toast.makeText(context, "已生成并切换为「${pack.name}」", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
}

@Composable
private fun PetPackRow(
    pack: PetPack,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val context = LocalContext.current
    var thumb by remember(pack.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(pack.id) {
        thumb = PetBitmapCache.loadSpriteImage(context, pack, PetMood.Idle, maxSidePx = 192)
    }

    Surface(
        onClick = onSelect,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) OmniColors.Selected else OmniColors.Surface,
        border = BorderStroke(0.5.dp, if (selected) OmniColors.Accent else OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb!!,
                        contentDescription = pack.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(52.dp)
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        pack.name,
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val tag = when (pack.packSource) {
                        "official" -> "官方"
                        "community" -> "社区非商用"
                        "diy" -> "本地自制"
                        else -> "已导入"
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line)
                    ) {
                        Text(
                            tag,
                            color = OmniColors.Dim,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                if (pack.subtitle.isNotBlank()) {
                    Text(
                        pack.subtitle,
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    "画师：${pack.artist}",
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Dim, modifier = Modifier.size(16.dp))
                }
            }
            if (selected) {
                Icon(Icons.Outlined.Check, null, tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * Full companion & pet settings sheet: In-App visibility, 50%–300% size slider, quiet mode,
 * editable per-character persona System Prompt, and Ming-3.0-tts voice / emotion / cloned voice binding.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PetSettingsSheet(
    speechViewModel: SpeechViewModel? = null,
    onDismiss: () -> Unit,
    onOpenPicker: () -> Unit
) {
    val context = LocalContext.current
    val petState by PetRepository.state.collectAsStateWithLifecycle()
    val floatingConfig by FloatingPetController.config.collectAsStateWithLifecycle()
    val speechState = speechViewModel?.state?.collectAsStateWithLifecycle()?.value
    val settings = petState.settings
    val activePet = petState.activePet
    var hasOverlayPermission by remember { mutableStateOf(OemBackgroundGuide.canDrawOverlays(context)) }
    var showRestrictedSteps by remember { mutableStateOf(false) }
    val oemFamily = remember { OemBackgroundGuide.detectCurrentOem() }
    val overlayOemGuidance = remember(oemFamily) { OemBackgroundGuide.overlayRestrictedGuidanceFor(oemFamily) }

    var personaDraft by remember(activePet?.id, petState.customizations[activePet?.id]) {
        mutableStateOf(petState.effectivePersonaPrompt(activePet))
    }
    val voiceBinding = petState.effectiveVoiceBinding(activePet)

    OmniSheet(onDismiss = onDismiss, title = tr(R.string.pet_settings_title)) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingRow(
                title = tr(R.string.pet_enable_in_app),
                detail = tr(R.string.pet_enable_in_app_desc),
                trailing = {
                    Switch(
                        checked = settings.enabledInApp,
                        onCheckedChange = { enabled ->
                            PetRepository.updateSettings(context) { it.copy(enabledInApp = enabled, snoozeUntilMs = 0L) }
                        }
                    )
                }
            )
            if (settings.isSnoozed()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.pet_snoozed_notice), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { PetRepository.clearSnooze(context) }) {
                        Text(tr(R.string.pet_wake_now))
                    }
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

            // Active character quick row
            SettingRow(
                title = tr(R.string.pet_active_character),
                detail = activePet?.let { "${it.name} · ${it.artist}" } ?: "Bako 娘",
                onClick = {
                    onDismiss()
                    onOpenPicker()
                },
                trailing = {
                    TextButton(onClick = {
                        onDismiss()
                        onOpenPicker()
                    }) {
                        Text(tr(R.string.pet_menu_switch))
                    }
                }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

            // 50%–300% Scale Slider
            val scalePct = (settings.scale * 100f).roundToInt()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.pet_scale_label), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium)
                    Text("$scalePct%", color = OmniColors.Accent, style = MaterialTheme.typography.labelMedium)
                }
                Slider(
                    value = settings.scale,
                    onValueChange = { v -> PetRepository.updateSettings(context) { it.copy(scale = v) } },
                    valueRange = PetSettings.MIN_SCALE..PetSettings.MAX_SCALE,
                    steps = 24
                )
            }

            SettingRow(
                title = tr(R.string.pet_quiet_mode),
                detail = tr(R.string.pet_quiet_mode_desc),
                trailing = {
                    Switch(
                        checked = settings.quietMode,
                        onCheckedChange = { q -> PetRepository.updateSettings(context) { it.copy(quietMode = q) } }
                    )
                }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

            // Opt-in System Overlay Floating Pet (default OFF)
            SectionLabel(tr(R.string.pet_overlay_section))
            SettingRow(
                title = tr(R.string.pet_overlay_enable),
                detail = tr(R.string.pet_overlay_enable_desc),
                trailing = {
                    Switch(
                        checked = floatingConfig.enabled && hasOverlayPermission,
                        onCheckedChange = { wantEnable ->
                            hasOverlayPermission = OemBackgroundGuide.canDrawOverlays(context)
                            if (wantEnable && !hasOverlayPermission) {
                                showRestrictedSteps = true
                                OemBackgroundGuide.openOverlayPermission(context)
                            } else {
                                FloatingPetController.setEnabled(context, wantEnable)
                            }
                        }
                    )
                }
            )
            if (!hasOverlayPermission) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            overlayOemGuidance.title(isZh = true),
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                OemBackgroundGuide.openOverlayPermission(context)
                                hasOverlayPermission = OemBackgroundGuide.canDrawOverlays(context)
                            }) {
                                Text(tr(R.string.pet_overlay_grant_btn))
                            }
                            TextButton(onClick = { OemBackgroundGuide.openAppDetails(context) }) {
                                Text(tr(R.string.pet_overlay_app_info_btn))
                            }
                            TextButton(onClick = { showRestrictedSteps = !showRestrictedSteps }) {
                                Text(if (showRestrictedSteps) "收起步骤" else "受限设置指引")
                            }
                        }
                        if (showRestrictedSteps) {
                            overlayOemGuidance.steps(isZh = true).forEachIndexed { idx, step ->
                                Text("${idx + 1}. $step", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            if (floatingConfig.enabled && hasOverlayPermission) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ComposerChip(
                        label = tr(R.string.pet_overlay_mode_active),
                        selected = floatingConfig.visibilityMode == FloatingVisibilityMode.WhenActive,
                        onClick = { FloatingPetController.setVisibilityMode(context, FloatingVisibilityMode.WhenActive) }
                    )
                    ComposerChip(
                        label = tr(R.string.pet_overlay_mode_always),
                        selected = floatingConfig.visibilityMode == FloatingVisibilityMode.Always,
                        onClick = { FloatingPetController.setVisibilityMode(context, FloatingVisibilityMode.Always) }
                    )
                }
                if (floatingConfig.isHiddenToday()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.pet_overlay_hidden_today), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { FloatingPetController.clearHideToday(context) }) {
                            Text(tr(R.string.pet_wake_now))
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

            // Persona System Prompt toggle & editor
            SettingRow(
                title = tr(R.string.pet_persona_enable),
                detail = tr(R.string.pet_persona_enable_desc),
                trailing = {
                    Switch(
                        checked = settings.personaPromptEnabled,
                        onCheckedChange = { on -> PetRepository.updateSettings(context) { it.copy(personaPromptEnabled = on) } }
                    )
                }
            )
            if (activePet != null) {
                OmniTextField(
                    value = personaDraft,
                    onValueChange = { personaDraft = it.take(1200) },
                    label = tr(R.string.pet_persona_prompt_label, activePet.name),
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = {
                        personaDraft = activePet.defaultPersonaPrompt
                        val prev = petState.customizationFor(activePet.id)
                        PetRepository.updateCustomization(context, activePet.id, prev.copy(personaPromptOverride = null))
                    }) {
                        Text(tr(R.string.pet_reset_default))
                    }
                    TextButton(onClick = {
                        val prev = petState.customizationFor(activePet.id)
                        PetRepository.updateCustomization(context, activePet.id, prev.copy(personaPromptOverride = personaDraft.trim()))
                        Toast.makeText(context, "已保存角色人设", Toast.LENGTH_SHORT).show()
                    }) {
                        Text(tr(R.string.common_apply))
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                SectionLabel(tr(R.string.pet_voice_binding_title))

                // Built-in Ming-3.0-tts voices
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpeechFamily.Ming3Tts.builtInVoices.forEach { voice ->
                        val selected = voiceBinding.voiceProfileId.isBlank() && voiceBinding.voiceId == voice
                        ComposerChip(
                            label = voice,
                            selected = selected,
                            onClick = {
                                val prev = petState.customizationFor(activePet.id)
                                PetRepository.updateCustomization(
                                    context,
                                    activePet.id,
                                    prev.copy(voiceIdOverride = voice, voiceProfileId = "")
                                )
                            }
                        )
                    }
                    speechState?.savedProfiles?.forEach { profile ->
                        val selected = voiceBinding.voiceProfileId == profile.id
                        ComposerChip(
                            label = "克隆 · ${profile.name}",
                            selected = selected,
                            onClick = {
                                val prev = petState.customizationFor(activePet.id)
                                PetRepository.updateCustomization(
                                    context,
                                    activePet.id,
                                    prev.copy(voiceProfileId = profile.id)
                                )
                            }
                        )
                    }
                }

                // Emotion presets
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SpeechSettings.MING_EMOTION_PRESETS.forEach { emo ->
                        ComposerChip(
                            label = emo,
                            selected = voiceBinding.emotion == emo,
                            onClick = {
                                val prev = petState.customizationFor(activePet.id)
                                PetRepository.updateCustomization(context, activePet.id, prev.copy(emotionOverride = emo))
                            }
                        )
                    }
                }

                if (speechViewModel != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = {
                            val sample = activePet.quotes.idle.firstOrNull() ?: "你好，我是 ${activePet.name}。"
                            speechViewModel.speakWithPetVoice(
                                messageId = "pet-preview-${activePet.id}",
                                markdownContent = sample,
                                voiceId = voiceBinding.voiceId,
                                emotion = voiceBinding.emotion,
                                voiceProfileId = voiceBinding.voiceProfileId,
                                onNotReady = {
                                    Toast.makeText(context, "请先在「模型」页下载 Ming-3.0-tts 语音模型，或连接远端 Bako 设备", Toast.LENGTH_LONG).show()
                                }
                            )
                        }) {
                            Icon(Icons.AutoMirrored.Outlined.VolumeUp, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(tr(R.string.pet_voice_test))
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun PetDiyCreatorDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, visualPrompt: String, personaPrompt: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var visualPrompt by remember { mutableStateOf("") }
    var personaPrompt by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OmniColors.Raised,
        title = { Text(tr(R.string.pet_diy_dialog_title), color = OmniColors.Ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    tr(R.string.pet_diy_dialog_desc),
                    color = OmniColors.Muted,
                    style = MaterialTheme.typography.bodySmall
                )
                OmniTextField(
                    value = name,
                    onValueChange = { name = it.take(24) },
                    label = tr(R.string.pet_diy_name_label),
                    placeholder = "例如：小橘猫娘",
                    modifier = Modifier.fillMaxWidth()
                )
                OmniTextField(
                    value = visualPrompt,
                    onValueChange = { visualPrompt = it.take(400) },
                    label = tr(R.string.pet_diy_visual_label),
                    placeholder = "银色短发、蓝瞳、浅灰卫衣、怀抱小笔记本",
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                OmniTextField(
                    value = personaPrompt,
                    onValueChange = { personaPrompt = it.take(600) },
                    label = tr(R.string.pet_diy_persona_label),
                    placeholder = "留空将自动生成温和克制的伙伴人设",
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(name, visualPrompt, personaPrompt) },
                enabled = visualPrompt.isNotBlank()
            ) {
                Text(tr(R.string.pet_diy_start), color = OmniColors.Accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr(R.string.common_cancel), color = OmniColors.Muted)
            }
        }
    )
}
