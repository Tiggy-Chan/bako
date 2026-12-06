package com.tiggy.bako.oem

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.util.Locale

enum class OemFamily {
    Xiaomi,
    Vivo,
    OppoOnePlus,
    Huawei,
    Honor,
    Samsung,
    Generic
}

/** Pure-JVM descriptor of an OEM background/autostart settings Activity. */
data class OemSettingsTarget(
    val packageName: String,
    val activityClassName: String,
    val description: String
)

/** Localized step-by-step user guidance for keeping local inference alive in the background. */
data class OemGuidance(
    val family: OemFamily,
    val displayName: String,
    val titleZh: String,
    val titleEn: String,
    val stepsZh: List<String>,
    val stepsEn: List<String>
) {
    fun title(isZh: Boolean): String = if (isZh) titleZh else titleEn
    fun steps(isZh: Boolean): List<String> = if (isZh) stepsZh else stepsEn
}

/**
 * OEM background-execution & battery-unrestricted whitelist helper for Android devices.
 *
 * Identifies the device OEM family, constructs ordered candidate settings intents across major
 * Android vendors (Xiaomi/HyperOS, vivo/iQOO, OPPO/OnePlus/realme, Huawei, Honor, Samsung),
 * safely resolves exported Activities via [PackageManager], and degrades cleanly to standard
 * Android battery and app-details settings.
 */
object OemBackgroundGuide {

    /** Pure-JVM OEM family classifier based on `(manufacturer, brand)`. */
    fun detectOemFamily(manufacturer: String?, brand: String?): OemFamily {
        val m = manufacturer?.trim()?.lowercase(Locale.US).orEmpty()
        val b = brand?.trim()?.lowercase(Locale.US).orEmpty()
        val combined = "$m $b"
        return when {
            // Check Honor before Huawei because older Honor models report manufacturer=HUAWEI.
            combined.contains("honor") -> OemFamily.Honor
            combined.contains("huawei") -> OemFamily.Huawei
            combined.contains("xiaomi") ||
                combined.contains("redmi") ||
                combined.contains("poco") ||
                combined.contains("blackshark") -> OemFamily.Xiaomi
            combined.contains("vivo") || combined.contains("iqoo") -> OemFamily.Vivo
            combined.contains("oppo") ||
                combined.contains("oneplus") ||
                combined.contains("realme") ||
                combined.contains("oplus") -> OemFamily.OppoOnePlus
            combined.contains("samsung") -> OemFamily.Samsung
            else -> OemFamily.Generic
        }
    }

    fun detectCurrentOem(): OemFamily = detectOemFamily(Build.MANUFACTURER, Build.BRAND)

    /** Returns ordered OEM-specific background/autostart Activity targets for [family]. */
    fun candidateSettingsTargets(family: OemFamily): List<OemSettingsTarget> = when (family) {
        OemFamily.Xiaomi -> listOf(
            OemSettingsTarget(
                packageName = "com.miui.powerkeeper",
                activityClassName = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                description = "HyperOS / MIUI per-app battery saver"
            ),
            OemSettingsTarget(
                packageName = "com.miui.securitycenter",
                activityClassName = "com.miui.permcenter.autostart.AutoStartManagementActivity",
                description = "HyperOS / MIUI autostart management"
            ),
            OemSettingsTarget(
                packageName = "com.miui.securitycenter",
                activityClassName = "com.miui.securitycenter.AutoStartManagementActivity",
                description = "MIUI legacy autostart management"
            ),
            OemSettingsTarget(
                packageName = "com.miui.securitycenter",
                activityClassName = "com.miui.powercenter.PowerHideModeActivity",
                description = "MIUI background hide mode"
            ),
            OemSettingsTarget(
                packageName = "com.miui.powerkeeper",
                activityClassName = "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity",
                description = "HyperOS battery optimization list"
            )
        )
        OemFamily.OppoOnePlus -> listOf(
            OemSettingsTarget(
                packageName = "com.oplus.battery",
                activityClassName = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
                description = "ColorOS / OxygenOS battery management"
            ),
            OemSettingsTarget(
                packageName = "com.coloros.safecenter",
                activityClassName = "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                description = "ColorOS startup app list"
            ),
            OemSettingsTarget(
                packageName = "com.coloros.safecenter",
                activityClassName = "com.coloros.safecenter.startupapp.StartupAppListActivity",
                description = "ColorOS legacy startup app list"
            ),
            OemSettingsTarget(
                packageName = "com.coloros.oppoguardelf",
                activityClassName = "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
                description = "ColorOS guard power usage"
            ),
            OemSettingsTarget(
                packageName = "com.oppo.safe",
                activityClassName = "com.oppo.safe.permission.startup.StartupAppListActivity",
                description = "OPPO startup manager"
            )
        )
        OemFamily.Vivo -> listOf(
            OemSettingsTarget(
                packageName = "com.iqoo.secure",
                activityClassName = "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                description = "OriginOS / FuntouchOS background startup manager"
            ),
            OemSettingsTarget(
                packageName = "com.vivo.permissionmanager",
                activityClassName = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                description = "vivo permission background startup"
            ),
            OemSettingsTarget(
                packageName = "com.iqoo.secure",
                activityClassName = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                description = "vivo background acceleration whitelist"
            ),
            OemSettingsTarget(
                packageName = "com.vivo.abe",
                activityClassName = "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                description = "OriginOS high background power allowance"
            )
        )
        OemFamily.Huawei -> listOf(
            OemSettingsTarget(
                packageName = "com.huawei.systemmanager",
                activityClassName = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                description = "EMUI / HarmonyOS app launch management"
            ),
            OemSettingsTarget(
                packageName = "com.huawei.systemmanager",
                activityClassName = "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                description = "Huawei startup app control"
            ),
            OemSettingsTarget(
                packageName = "com.huawei.systemmanager",
                activityClassName = "com.huawei.systemmanager.optimize.process.ProtectActivity",
                description = "Huawei protected apps"
            )
        )
        OemFamily.Honor -> listOf(
            OemSettingsTarget(
                packageName = "com.hihonor.systemmanager",
                activityClassName = "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                description = "MagicOS app launch management"
            ),
            OemSettingsTarget(
                packageName = "com.hihonor.systemmanager",
                activityClassName = "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity",
                description = "MagicOS startup app control"
            ),
            OemSettingsTarget(
                packageName = "com.huawei.systemmanager",
                activityClassName = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                description = "Legacy Honor startup management"
            )
        )
        OemFamily.Samsung -> listOf(
            OemSettingsTarget(
                packageName = "com.samsung.android.lool",
                activityClassName = "com.samsung.android.sm.battery.ui.BatteryActivity",
                description = "One UI Device Care battery settings"
            ),
            OemSettingsTarget(
                packageName = "com.samsung.android.sm_cn",
                activityClassName = "com.samsung.android.sm.battery.ui.BatteryActivity",
                description = "One UI CN battery settings"
            ),
            OemSettingsTarget(
                packageName = "com.samsung.android.lool",
                activityClassName = "com.samsung.android.sm.ui.battery.BatteryActivity",
                description = "One UI legacy battery settings"
            )
        )
        OemFamily.Generic -> emptyList()
    }

    /** Returns ordered candidate [Intent]s for opening background/battery whitelist settings. */
    fun buildCandidateIntents(
        context: Context,
        family: OemFamily = detectCurrentOem()
    ): List<Intent> {
        val pkg = context.packageName
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(context.packageManager)?.toString()
        }.getOrNull().orEmpty().ifBlank { "Bako" }
        val intents = mutableListOf<Intent>()

        for (target in candidateSettingsTargets(family)) {
            intents += Intent().apply {
                component = ComponentName(target.packageName, target.activityClassName)
                putExtra("package_name", pkg)
                putExtra("package_label", appLabel)
                putExtra("extra_pkgname", pkg)
            }
        }

        // Standard Android direct ignore-battery-optimizations request (when permitted).
        if (!isIgnoringBatteryOptimizations(context)) {
            intents += Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$pkg")
            }
        }

        // Standard Android battery optimization list (requires zero special permissions).
        intents += Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

        // Universal fallback: App Info details page.
        intents += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", pkg, null)
        }
        return intents
    }

    /**
     * Checks whether the system currently excludes this app from Doze / App Standby throttling.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    /**
     * Resolves and launches the first available OEM battery/autostart settings page, gracefully
     * falling back to standard Android battery optimization or App Details settings.
     */
    fun openBatteryWhitelist(
        context: Context,
        family: OemFamily = detectCurrentOem()
    ): Boolean {
        val pm = context.packageManager
        val needsNewTask = context !is Activity

        for (candidate in buildCandidateIntents(context, family)) {
            if (needsNewTask) {
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = resolveExportedActivity(pm, candidate) ?: continue
            if (resolved) {
                val started = runCatching {
                    context.startActivity(candidate)
                    true
                }.getOrDefault(false)
                if (started) return true
            }
        }
        return false
    }

    /** Returns concise, calm localized steps tailored to [family]. */
    fun guidanceFor(family: OemFamily = detectCurrentOem()): OemGuidance = when (family) {
        OemFamily.Xiaomi -> OemGuidance(
            family = family,
            displayName = "Xiaomi / HyperOS",
            titleZh = "小米 / HyperOS 后台运行设置",
            titleEn = "Xiaomi / HyperOS Background Setup",
            stepsZh = listOf(
                "在「省电策略」中选择「无限制」，避免长时间生图、视频或本地 API 被系统冻结。",
                "在「应用设置 → 自启动」中允许 Bako 后台自启动。",
                "在多任务视图中长按 Bako 卡片并点击锁形图标锁定后台。"
            ),
            stepsEn = listOf(
                "Set Battery Saver policy to No Restrictions so long image/video jobs and Local API stay active.",
                "Allow Autostart for Bako in App Settings.",
                "Lock Bako in the recent-apps switcher to prevent background reclamation."
            )
        )
        OemFamily.Vivo -> OemGuidance(
            family = family,
            displayName = "vivo / iQOO",
            titleZh = "vivo / OriginOS 后台运行设置",
            titleEn = "vivo / OriginOS Background Setup",
            stepsZh = listOf(
                "在「电池 → 后台耗电管理」中将 Bako 设为「允许后台高耗电」。",
                "在「权限管理 → 自启动」中开启 Bako。",
                "在最近任务界面下滑或点击右上角锁定 Bako。"
            ),
            stepsEn = listOf(
                "Allow High Background Power Usage for Bako under Battery settings.",
                "Enable Autostart for Bako in Permission Manager.",
                "Lock Bako in the recent-apps view while running offline inference."
            )
        )
        OemFamily.OppoOnePlus -> OemGuidance(
            family = family,
            displayName = "OPPO / OnePlus / realme",
            titleZh = "OPPO / 一加后台运行设置",
            titleEn = "OPPO / OnePlus Background Setup",
            stepsZh = listOf(
                "在「耗电管理」中开启「允许完全后台行为」与「允许应用自启动」。",
                "关闭针对 Bako 的「后台冻结」或「智能休眠」。",
                "在多任务卡片右上角菜单中选择「锁定」。"
            ),
            stepsEn = listOf(
                "Enable Allow Background Activity and Allow Auto-launch in Battery Usage settings.",
                "Disable background freeze or deep sleep for Bako.",
                "Lock Bako from the recent-apps card menu."
            )
        )
        OemFamily.Huawei -> OemGuidance(
            family = family,
            displayName = "Huawei",
            titleZh = "华为后台运行设置",
            titleEn = "Huawei Background Setup",
            stepsZh = listOf(
                "在「应用启动管理」中找到 Bako，关闭「自动管理」。",
                "手动开启「允许自启动」「允许关联启动」与「允许后台活动」。",
                "在「电池优化」中将 Bako 设为「不允许优化」。"
            ),
            stepsEn = listOf(
                "In App Launch settings, switch Bako from Automatic to Manual management.",
                "Enable Auto-launch, Secondary launch, and Run in background.",
                "Set Battery Optimization for Bako to Don't allow."
            )
        )
        OemFamily.Honor -> OemGuidance(
            family = family,
            displayName = "Honor / MagicOS",
            titleZh = "荣耀 / MagicOS 后台运行设置",
            titleEn = "Honor / MagicOS Background Setup",
            stepsZh = listOf(
                "在「应用启动管理」中将 Bako 切换为「手动管理」。",
                "勾选「允许自启动」与「允许后台活动」。",
                "在电池优化设置中对 Bako 选择「不允许」。"
            ),
            stepsEn = listOf(
                "Switch Bako to Manual management in App Launch settings.",
                "Allow Auto-launch and Run in background.",
                "Exclude Bako from Battery Optimization."
            )
        )
        OemFamily.Samsung -> OemGuidance(
            family = family,
            displayName = "Samsung / One UI",
            titleZh = "三星 / One UI 后台运行设置",
            titleEn = "Samsung / One UI Background Setup",
            stepsZh = listOf(
                "在「应用信息 → 电池」中选择「不受限制」。",
                "在「设备维护 → 电池 → 后台使用限制」中确保 Bako 未被加入休眠列表。"
            ),
            stepsEn = listOf(
                "Open App Info → Battery and select Unrestricted.",
                "Ensure Bako is not listed under Sleeping or Deep Sleeping apps in Device Care."
            )
        )
        OemFamily.Generic -> OemGuidance(
            family = family,
            displayName = "Android",
            titleZh = "Android 后台电池设置",
            titleEn = "Android Background Battery Setup",
            stepsZh = listOf(
                "在「应用信息 → 电池」中选择「不受限制」，防止系统在锁屏后中断本地推理或本地 API 服务。"
            ),
            stepsEn = listOf(
                "Set App Info → Battery to Unrestricted so Android does not suspend long local inference or the Local API server."
            )
        )
    }

    /** Checks whether Android's system overlay (`SYSTEM_ALERT_WINDOW`) permission is granted. */
    fun canDrawOverlays(context: Context): Boolean = runCatching {
        Settings.canDrawOverlays(context.applicationContext)
    }.getOrDefault(false)

    /** Opens the system overlay permission page for Bako, with Xiaomi/MIUI fallback. */
    fun openOverlayPermission(context: Context): Boolean {
        val pkg = context.packageName
        val standard = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(standard) }.isSuccess) return true
        return openAppDetails(context)
    }

    /** Opens Android App Info so users on Android 13+ sideloaded installs can tap ⋮ → Allow restricted settings. */
    fun openAppDetails(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /**
     * Brand-specific Android 13+ "Allow restricted settings" + overlay permission guidance for Chinese OEM ROMs
     * where sideloaded APKs show a greyed-out overlay switch until restricted settings are unlocked.
     */
    fun overlayRestrictedGuidanceFor(family: OemFamily): OemGuidance = when (family) {
        OemFamily.Xiaomi -> OemGuidance(
            family = family,
            displayName = "Xiaomi / HyperOS",
            titleZh = "小米 / HyperOS 悬浮窗与受限设置授权",
            titleEn = "Xiaomi / HyperOS Overlay & Restricted Settings",
            stepsZh = listOf(
                "若「显示在其他应用上层」开关为灰色，先点击下方「打开应用信息」。",
                "在应用信息页滑到底部或点右上角「⋮」，点击「允许受限制的设置」并验证锁屏密码。",
                "返回并开启「权限管理 → 显示悬浮窗」，同时建议开启「后台弹出界面」。"
            ),
            stepsEn = listOf(
                "If the Display over other apps toggle is greyed out, open App Info below first.",
                "Tap the top-right ⋮ menu (or scroll to bottom) and select Allow restricted settings.",
                "Return to Permissions and enable Display pop-up windows / Draw over other apps."
            )
        )
        OemFamily.OppoOnePlus -> OemGuidance(
            family = family,
            displayName = "OPPO / OnePlus / ColorOS",
            titleZh = "OPPO / 一加 / ColorOS 悬浮窗与受限设置授权",
            titleEn = "OPPO / OnePlus / ColorOS Overlay & Restricted Settings",
            stepsZh = listOf(
                "若侧载安装后悬浮窗开关无法打开，先点击「打开应用信息」。",
                "点击右上角「⋮」→「允许受限制的设置」并完成身份验证。",
                "回到「显示在其他应用上层」开启 Bako 的悬浮窗权限。"
            ),
            stepsEn = listOf(
                "If the overlay switch is blocked after sideloading, open App Info first.",
                "Tap top-right ⋮ → Allow restricted settings and authenticate.",
                "Return and enable Display over other apps for Bako."
            )
        )
        OemFamily.Vivo -> OemGuidance(
            family = family,
            displayName = "vivo / OriginOS",
            titleZh = "vivo / iQOO / OriginOS 悬浮窗授权",
            titleEn = "vivo / OriginOS Overlay Setup",
            stepsZh = listOf(
                "若系统提示受限设置，先打开「应用信息」点右上角「⋮」允许受限制的设置。",
                "前往「i管家 → 应用管理 → 权限管理 → 悬浮窗」，开启 Bako 的悬浮窗开关。"
            ),
            stepsEn = listOf(
                "If restricted settings block the toggle, open App Info → ⋮ → Allow restricted settings.",
                "Open iManager → Permissions → Floating Window and allow Bako."
            )
        )
        OemFamily.Huawei, OemFamily.Honor -> OemGuidance(
            family = family,
            displayName = "${family.name} / HarmonyOS & MagicOS",
            titleZh = "华为 / 荣耀 悬浮窗授权",
            titleEn = "Huawei / Honor Overlay Setup",
            stepsZh = listOf(
                "打开「设置 → 应用和服务 → 权限管理 → 悬浮窗」，找到 Bako 并开启。",
                "如遇系统限制提示，请在「应用信息」右上角菜单中放行受限设置。"
            ),
            stepsEn = listOf(
                "Go to Settings → Apps → Permissions → Dropzone / Draw over other apps and enable Bako.",
                "If blocked by restricted settings, unlock it from App Info top-right menu."
            )
        )
        OemFamily.Samsung -> OemGuidance(
            family = family,
            displayName = "Samsung / One UI",
            titleZh = "三星 / One UI 悬浮窗与受限设置授权",
            titleEn = "Samsung / One UI Overlay Setup",
            stepsZh = listOf(
                "若开关灰显，先打开「应用信息」点右上角「⋮」→「允许受限制的设置」。",
                "再回到「出现在顶部」开启 Bako。"
            ),
            stepsEn = listOf(
                "If greyed out, open App Info → ⋮ → Allow restricted settings.",
                "Return and enable Appear on top for Bako."
            )
        )
        OemFamily.Generic -> OemGuidance(
            family = family,
            displayName = "Android 13+",
            titleZh = "Android 13+ 悬浮窗与受限设置授权",
            titleEn = "Android 13+ Overlay & Restricted Settings",
            stepsZh = listOf(
                "点击「授予悬浮窗权限」开启「显示在其他应用上层」。",
                "若直接安装的 APK 导致开关灰显，请先点「打开应用信息」→ 右上角「⋮」→「允许受限制的设置」后再返回开启。"
            ),
            stepsEn = listOf(
                "Tap Grant Overlay Permission to enable Display over other apps.",
                "On Android 13+ sideloaded APKs, open App Info → ⋮ → Allow restricted settings first."
            )
        )
    }

    private fun resolveExportedActivity(pm: PackageManager, intent: Intent): Boolean? = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val actInfo = info?.activityInfo ?: return null
        actInfo.exported
    }.getOrNull()
}
