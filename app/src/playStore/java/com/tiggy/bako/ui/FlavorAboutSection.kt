package com.tiggy.bako.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tiggy.bako.billing.BillingRegistry

/**
 * Play Store flavor About section: removes external WeChat/Alipay donation QR codes and third-party
 * APK self-updaters, using only pure open-source Vulkan/OpenCL/CPU backends and reserving a clean
 * Google Play Billing contract.
 */
@Composable
fun FlavorAboutSection() {
    val billingSnapshot = remember { BillingRegistry.active.currentSnapshot() }

    SectionLabel("Google Play 分发版")
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Bako · Store Edition (${billingSnapshot.channel})",
                color = OmniColors.Ink,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "此构建仅包含纯开源本地推理后端（Vulkan / OpenCL / CPU），由应用商店统一管理更新与订阅权益。",
                color = OmniColors.Muted,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}
