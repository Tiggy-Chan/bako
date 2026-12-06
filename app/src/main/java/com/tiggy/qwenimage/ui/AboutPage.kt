package com.tiggy.qwenimage.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.qwenimage.R
import com.tiggy.qwenimage.data.AppUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val AUTHOR_NAME = "Tiggy-Chan"
private const val AUTHOR_GITHUB_URL = "https://github.com/Tiggy-Chan"
private const val OMNI_REPO_URL = "https://github.com/Tiggy-Chan/omni-pocket"
private const val POLYFORM_NC_URL = "https://polyformproject.org/licenses/noncommercial/1.0.0"
private const val REQUIRED_NOTICE_LINE = "Required Notice: Copyright 2026 Tiggy-Chan (https://github.com/Tiggy-Chan/omni-pocket)"

private data class ThirdPartyNoticeEntry(
    val name: String,
    val license: String,
    val copyright: String,
    val role: String,
    val assetPath: String? = null,
    val url: String? = null
)

private data class LicenseDocumentPreview(
    val title: String,
    val subtitle: String,
    val assetPath: String,
    val externalUrl: String? = null,
    val requiredNotice: String? = null
)

private val THIRD_PARTY_CREDITS = listOf(
    ThirdPartyNoticeEntry(
        name = "scsonic/libQwenImage21",
        license = "Apache-2.0",
        copyright = "Copyright 2026 scsonic",
        role = "Qwen-Image 2.1 Android library & conversion base",
        assetPath = "llm_runtime_license.txt",
        url = "https://github.com/scsonic/libQwenImage21"
    ),
    ThirdPartyNoticeEntry(
        name = "Alibaba MNN",
        license = "Apache-2.0",
        copyright = "Copyright 2018 Alibaba Group Holding Limited",
        role = "On-device LLM & Qwen-Image diffusion runtime",
        assetPath = "llm_runtime_license.txt",
        url = "https://github.com/alibaba/MNN"
    ),
    ThirdPartyNoticeEntry(
        name = "llama.cpp & ggml",
        license = "MIT",
        copyright = "Copyright (c) 2023-2026 The ggml authors",
        role = "GGUF Chat, Decision, Embedding, mtmd Vision/OCR (+ nlohmann/json, stb, miniaudio)",
        assetPath = "llama_runtime_license.txt",
        url = "https://github.com/ggml-org/llama.cpp"
    ),
    ThirdPartyNoticeEntry(
        name = "stable-diffusion.cpp",
        license = "MIT",
        copyright = "Copyright (c) 2023 leejet",
        role = "Wan2.2 / MiniMax-H3 video & MOSS/SD image engine (+ libwebm/libwebp BSD-3, pi-Flow Apache-2.0, darts_clone, miniz)",
        assetPath = "licenses/stable-diffusion.cpp.txt",
        url = "https://github.com/leejet/stable-diffusion.cpp"
    ),
    ThirdPartyNoticeEntry(
        name = "audio.cpp",
        license = "Apache-2.0",
        copyright = "Copyright 2026 ShugoAI LLC",
        role = "Music, TTS, ASR & S2S runtime (+ sentencepiece Apache-2.0, cJSON/libyaml/cpp-httplib/earshot_vad MIT, miniaudio)",
        assetPath = "licenses/audio.cpp.txt",
        url = "https://github.com/0xShug0/audio.cpp"
    ),
    ThirdPartyNoticeEntry(
        name = "oniguruma",
        license = "BSD-2-Clause",
        copyright = "Copyright (c) 2002-2021 K.Kosako",
        role = "Regular expression engine for tokenizers",
        assetPath = "licenses/oniguruma.txt"
    ),
    ThirdPartyNoticeEntry(
        name = "utf8proc",
        license = "MIT + Unicode",
        copyright = "Julia / Public Software Group",
        role = "UTF-8 Unicode normalization",
        assetPath = "licenses/utf8proc.txt"
    ),
    ThirdPartyNoticeEntry(
        name = "Arm KleidiAI",
        license = "Apache-2.0",
        copyright = "Arm Limited",
        role = "ARMv8.2+ dotprod / i8mm / SVE / SME2 CPU micro-kernels",
        url = "https://github.com/ARM-software/kleidiai"
    ),
    ThirdPartyNoticeEntry(
        name = "Khronos OpenCL / Vulkan / SPIR-V",
        license = "Apache-2.0 / MIT",
        copyright = "The Khronos Group Inc.",
        role = "GPU headers & OpenCL ICD loader"
    ),
    ThirdPartyNoticeEntry(
        name = "ONNX Runtime Android",
        license = "MIT",
        copyright = "Microsoft Corporation",
        role = "BiRefNet-lite matting & Real-ESRGAN super-resolution",
        url = "https://github.com/microsoft/onnxruntime"
    ),
    ThirdPartyNoticeEntry(
        name = "Haze",
        license = "Apache-2.0",
        copyright = "Chris Banes",
        role = "Translucent backdrop blur surfaces",
        url = "https://github.com/chrisbanes/haze"
    ),
    ThirdPartyNoticeEntry(
        name = "AndroidX, Jetpack Compose & Kotlin",
        license = "Apache-2.0",
        copyright = "Google / JetBrains",
        role = "Android UI, lifecycle & coroutines runtime"
    )
)

private enum class AboutQrAsset(@DrawableRes val qrRes: Int, val fileName: String) {
    WeChat(R.drawable.donate_wechat, "omni-pocket-wechat-pay.png"),
    Alipay(R.drawable.donate_alipay, "omni-pocket-alipay.jpg")
}

private enum class SponsorChannel(val asset: AboutQrAsset) {
    WeChat(AboutQrAsset.WeChat),
    Alipay(AboutQrAsset.Alipay)
}

@Composable
fun AboutPage(onMenu: (() -> Unit)?) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val updateState by AppUpdateManager.state.collectAsStateWithLifecycle()

    var sponsorChannel by rememberSaveable { mutableStateOf(SponsorChannel.WeChat) }
    var zoomedQr by remember { mutableStateOf<AboutQrAsset?>(null) }
    var sponsorFeedback by remember { mutableStateOf<String?>(null) }
    var copiedRepo by remember { mutableStateOf(false) }
    var showThirdPartySheet by remember { mutableStateOf(false) }
    var activeLicenseDoc by remember { mutableStateOf<LicenseDocumentPreview?>(null) }

    val version = remember(context) { AppUpdateManager.currentAppVersion(context) }

    val openUrl: (String) -> Unit = { url ->
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    val sponsorSavedMsg = tr(R.string.about_qr_saved)
    val saveFailedMsg = tr(R.string.about_qr_save_failed)

    WorkspaceScaffold(title = tr(R.string.nav_about), onMenu = onMenu) { padding ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = ContentMaxWidth).fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = padding.calculateTopPadding() + 12.dp,
                    bottom = padding.calculateBottomPadding() + 32.dp
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Brand Hero + Version & Self-Update entry
                item(key = "hero") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        OmniBrandMark(modifier = Modifier.size(68.dp), cornerRadius = 16.dp)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "Omni Pocket",
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        Surface(
                            onClick = {
                                if (updateState.hasUpdate) {
                                    AppUpdateManager.openUpdateDialog()
                                } else if (!updateState.checking) {
                                    AppUpdateManager.checkForUpdate(context, manual = true)
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = if (updateState.hasUpdate) OmniColors.AccentSoft else OmniColors.Field,
                            border = BorderStroke(0.5.dp, if (updateState.hasUpdate) OmniColors.Accent.copy(alpha = 0.35f) else OmniColors.Line)
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "${tr(R.string.about_version)} $version",
                                    color = if (updateState.hasUpdate) OmniColors.Accent else OmniColors.Muted,
                                    style = MaterialTheme.typography.labelMedium
                                )
                                if (updateState.checking) {
                                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp, color = OmniColors.Accent)
                                } else if (updateState.hasUpdate) {
                                    UpdateNewBadge()
                                }
                            }
                        }
                        if (updateState.upToDateNotice) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = tr(R.string.update_already_latest),
                                color = OmniColors.Success,
                                style = MaterialTheme.typography.labelSmall
                            )
                        } else if (!updateState.error.isNullOrBlank() && !updateState.showDialog) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = updateState.error.orEmpty(),
                                color = OmniColors.Danger,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = tr(R.string.about_tagline),
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // Author & Open Source Project
                item(key = "project") {
                    SectionLabel(tr(R.string.about_section_project))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = OmniColors.Surface,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            SettingRow(
                                title = tr(R.string.about_author),
                                detail = "$AUTHOR_NAME · github.com/$AUTHOR_NAME",
                                onClick = { openUrl(AUTHOR_GITHUB_URL) },
                                trailing = {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.OpenInNew,
                                        contentDescription = null,
                                        tint = OmniColors.Muted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            )
                            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

                            Column(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = tr(R.string.about_repo_title),
                                    color = OmniColors.Ink,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = tr(R.string.about_star_prompt),
                                    color = OmniColors.Muted,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = { openUrl(OMNI_REPO_URL) },
                                        shape = RoundedCornerShape(10.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = OmniColors.Accent,
                                            contentColor = OmniColors.OnAccent
                                        ),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        Icon(Icons.Outlined.StarBorder, null, modifier = Modifier.size(17.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(tr(R.string.about_star_button))
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(OMNI_REPO_URL))
                                            copiedRepo = true
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(0.5.dp, OmniColors.Line),
                                        modifier = Modifier.heightIn(min = 40.dp)
                                    ) {
                                        Icon(Icons.Outlined.ContentCopy, null, tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            if (copiedRepo) tr(R.string.common_copied) else tr(R.string.common_copy),
                                            color = OmniColors.Ink
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Licenses & Third-Party Notices
                item(key = "licenses") {
                    val appLicenseTitle = tr(R.string.about_app_license)
                    val appLicenseDetail = tr(R.string.about_app_license_detail)
                    SectionLabel(tr(R.string.about_section_licenses))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = OmniColors.Surface,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            SettingRow(
                                title = appLicenseTitle,
                                detail = appLicenseDetail,
                                onClick = {
                                    activeLicenseDoc = LicenseDocumentPreview(
                                        title = appLicenseTitle,
                                        subtitle = "PolyForm Noncommercial License 1.0.0",
                                        assetPath = "licenses/omni-pocket.txt",
                                        externalUrl = POLYFORM_NC_URL,
                                        requiredNotice = REQUIRED_NOTICE_LINE
                                    )
                                },
                                trailing = {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = OmniColors.Muted,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            )
                            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                            SettingRow(
                                title = tr(R.string.about_third_party_notices),
                                detail = tr(R.string.about_third_party_notices_detail),
                                onClick = { showThirdPartySheet = true },
                                trailing = {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = OmniColors.Muted,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            )
                            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                            Text(
                                text = REQUIRED_NOTICE_LINE,
                                color = OmniColors.Dim,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(vertical = 10.dp)
                            )
                        }
                    }
                }

                // Sponsor QR codes (WeChat Pay / Alipay)
                item(key = "sponsor") {
                    val wechatLabel = tr(R.string.about_wechat_pay)
                    val alipayLabel = tr(R.string.about_alipay)
                    SectionLabel(tr(R.string.about_section_sponsor))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = OmniColors.Surface,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = tr(R.string.about_sponsor_desc),
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OmniTabs(
                                items = SponsorChannel.entries,
                                selected = sponsorChannel,
                                label = {
                                    when (it) {
                                        SponsorChannel.WeChat -> wechatLabel
                                        SponsorChannel.Alipay -> alipayLabel
                                    }
                                },
                                onSelect = {
                                    sponsorChannel = it
                                    sponsorFeedback = null
                                }
                            )
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color.White,
                                border = BorderStroke(0.5.dp, OmniColors.Line),
                                modifier = Modifier
                                    .widthIn(max = 240.dp)
                                    .fillMaxWidth()
                                    .clickable { zoomedQr = sponsorChannel.asset }
                            ) {
                                Image(
                                    painter = painterResource(sponsorChannel.asset.qrRes),
                                    contentDescription = if (sponsorChannel == SponsorChannel.WeChat) wechatLabel else alipayLabel,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(0.82f).padding(8.dp)
                                )
                            }
                            Text(
                                text = tr(R.string.about_tap_zoom),
                                color = OmniColors.Dim,
                                style = MaterialTheme.typography.labelSmall
                            )
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val ok = saveQrToGallery(context, sponsorChannel.asset)
                                        sponsorFeedback = if (ok) sponsorSavedMsg else saveFailedMsg
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.5.dp, OmniColors.Line),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                            ) {
                                Icon(Icons.Outlined.Download, null, tint = OmniColors.Accent, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(tr(R.string.about_save_qr), color = OmniColors.Accent)
                            }
                            sponsorFeedback?.let { feedback ->
                                Text(
                                    text = feedback,
                                    color = if (feedback == sponsorSavedMsg) OmniColors.Success else OmniColors.Danger,
                                    style = MaterialTheme.typography.labelSmall,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }

                // Local-first privacy note
                item(key = "local-note") {
                    Text(
                        text = tr(R.string.about_local_note),
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }

    if (showThirdPartySheet) {
        val fullNoticeTitle = tr(R.string.about_third_party_notices)
        OmniSheet(
            title = fullNoticeTitle,
            onDismiss = { showThirdPartySheet = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        showThirdPartySheet = false
                        activeLicenseDoc = LicenseDocumentPreview(
                            title = fullNoticeTitle,
                            subtitle = "THIRD_PARTY_NOTICES.md",
                            assetPath = "licenses/third-party-notices.txt",
                            requiredNotice = REQUIRED_NOTICE_LINE
                        )
                    },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                ) {
                    Text(tr(R.string.about_license_full_notice), color = OmniColors.Accent)
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        THIRD_PARTY_CREDITS.forEachIndexed { idx, credit ->
                            val hasViewer = credit.assetPath != null || credit.url != null
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (hasViewer) Modifier.clickable {
                                            if (credit.assetPath != null) {
                                                showThirdPartySheet = false
                                                activeLicenseDoc = LicenseDocumentPreview(
                                                    title = credit.name,
                                                    subtitle = "${credit.license} · ${credit.copyright}",
                                                    assetPath = credit.assetPath,
                                                    externalUrl = credit.url
                                                )
                                            } else if (credit.url != null) {
                                                openUrl(credit.url)
                                            }
                                        } else Modifier
                                    )
                                    .padding(vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = credit.name,
                                        color = OmniColors.Ink,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = credit.license,
                                        color = OmniColors.Accent,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                                Text(
                                    text = "${credit.copyright} · ${credit.role}",
                                    color = OmniColors.Muted,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (credit.assetPath != null) {
                                    Text(
                                        text = tr(R.string.about_license_view_text),
                                        color = OmniColors.Dim,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                            if (idx < THIRD_PARTY_CREDITS.lastIndex) {
                                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                            }
                        }
                    }
                }

                Text(
                    text = tr(R.string.about_license_upstream_note),
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)
                )
            }
        }
    }

    activeLicenseDoc?.let { doc ->
        var licenseText by remember(doc.assetPath) { mutableStateOf<String?>(null) }
        LaunchedEffect(doc.assetPath) {
            licenseText = withContext(Dispatchers.IO) {
                runCatching {
                    context.assets.open(doc.assetPath).bufferedReader().use { it.readText() }
                }.getOrDefault("")
            }
        }
        OmniSheet(
            title = doc.title,
            onDismiss = { activeLicenseDoc = null }
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = doc.subtitle,
                        color = OmniColors.Muted,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f)
                    )
                    doc.externalUrl?.let { url ->
                        TextButton(onClick = { openUrl(url) }) {
                            Text(tr(R.string.about_license_open_url))
                        }
                    }
                }
                doc.requiredNotice?.let { notice ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        SelectionContainer {
                            Text(
                                text = notice,
                                color = OmniColors.Ink,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                ) {
                    val body = licenseText
                    if (body == null) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                        }
                    } else {
                        SelectionContainer {
                            Text(
                                text = body,
                                color = OmniColors.Ink,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    zoomedQr?.let { qr ->
        Dialog(
            onDismissRequest = { zoomedQr = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.92f))
                    .clickable { zoomedQr = null },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.White,
                        modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth()
                    ) {
                        Image(
                            painter = painterResource(qr.qrRes),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxWidth().padding(10.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = {
                            scope.launch {
                                val ok = saveQrToGallery(context, qr)
                                sponsorFeedback = if (ok) sponsorSavedMsg else saveFailedMsg
                            }
                        }) {
                            Text(tr(R.string.about_save_qr), color = Color.White)
                        }
                        IconButton(onClick = { zoomedQr = null }) {
                            Icon(Icons.Outlined.Close, tr(R.string.common_close_preview), tint = Color.White)
                        }
                    }
                }
            }
        }
    }
}

private suspend fun saveQrToGallery(context: Context, asset: AboutQrAsset): Boolean =
    withContext(Dispatchers.IO) {
        val bitmap = BitmapFactory.decodeResource(context.resources, asset.qrRes) ?: return@withContext false
        var insertedUri: Uri? = null
        try {
            val isPng = asset.fileName.endsWith(".png", ignoreCase = true)
            val mime = if (isPng) "image/png" else "image/jpeg"
            val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, asset.fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/OmniPocket")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
            insertedUri = uri
            resolver.openOutputStream(uri)?.use { out ->
                check(bitmap.compress(format, 96, out))
            } ?: error("Failed to open gallery output stream")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            insertedUri = null
            true
        } catch (_: Throwable) {
            insertedUri?.let { uri -> runCatching { context.contentResolver.delete(uri, null, null) } }
            false
        } finally {
            bitmap.recycle()
        }
    }
