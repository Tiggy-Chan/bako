package com.tiggy.bako.ui

import android.content.ContentValues
import android.content.Context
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tiggy.bako.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AboutQrAsset(@DrawableRes val qrRes: Int, val fileName: String) {
    WeChat(R.drawable.donate_wechat, "bako-wechat-pay.png"),
    Alipay(R.drawable.donate_alipay, "bako-alipay.jpg")
}

private enum class SponsorChannel(val asset: AboutQrAsset) {
    WeChat(AboutQrAsset.WeChat),
    Alipay(AboutQrAsset.Alipay)
}

/**
 * Community (GitHub direct-APK) flavor About section showing optional WeChat/Alipay sponsor QR codes.
 */
@Composable
fun FlavorAboutSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sponsorChannel by rememberSaveable { mutableStateOf(SponsorChannel.WeChat) }
    var zoomedQr by remember { mutableStateOf<AboutQrAsset?>(null) }
    var sponsorFeedback by remember { mutableStateOf<String?>(null) }

    val wechatLabel = tr(R.string.about_wechat_pay)
    val alipayLabel = tr(R.string.about_alipay)
    val sponsorSavedMsg = tr(R.string.about_qr_saved)
    val saveFailedMsg = tr(R.string.about_qr_save_failed)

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
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Bako")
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
