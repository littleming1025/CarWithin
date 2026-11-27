package com.example.carwithin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.carwithin.vendor.carlife.CarLifeProfile

/**
 * Discovers the phone-side CarLife host and opens its public connection entry.
 *
 * The loopback ports are the same for every vendor; the host/entry is not.
 * Xiaomi CarWith is a shell around Baidu CarLife and exposes a public activity
 * that starts the local CarLife sender without root or ADB.
 */
internal object CarLifeHosts {
    private const val XIAOMI_HOST = "com.miui.carlink"
    private const val XIAOMI_ENGINE = "com.baidu.carlife.xiaomi"
    private const val OPPO_HOST = "com.oplus.ocar"
    private const val OPPO_ENGINE = "com.baidu.carlife.oppo"

    private data class Host(
        val packageName: String,
        val enginePackage: String,
        val profile: CarLifeProfile,
        val label: String,
        val activities: List<String>,
    )

    private val hosts = listOf(
        Host(
            packageName = XIAOMI_HOST,
            enginePackage = XIAOMI_ENGINE,
            profile = CarLifeProfile.XIAOMI,
            label = "小米 CarWith",
            activities = listOf(
                "com.miui.carlink.castfwk.usb.CarlifeAdbActivity",
                "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity",
                "com.carwith.launcher.settings.phone.UCarConnectInfoActivity",
            ),
        ),
        Host(
            packageName = OPPO_HOST,
            enginePackage = OPPO_ENGINE,
            profile = CarLifeProfile.OPPO,
            label = "OPPO Car+",
            activities = listOf(
                "com.oplus.ocar.CarlifeActivity",
                "com.oplus.ocar.settings.connect.ConnectTypeRouteActivity",
                "com.oplus.ocar.carmode.CarModeActivity",
            ),
        ),
        Host(
            packageName = "com.coloros.ocar",
            enginePackage = OPPO_ENGINE,
            profile = CarLifeProfile.OPPO,
            label = "OPPO Car+",
            activities = listOf("com.oplus.ocar.CarlifeActivity"),
        ),
    )

    /**
     * 设备上实际装了什么只用于提示；握手用哪一套由用户在「本机互联」里选择，
     * 所以 [launch] 直接接收所选类型，不再按机型猜测。
     */
    fun detect(context: Context): CarLifeProfile {
        val manufacturer = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val xiaomiDevice = "xiaomi" in manufacturer || "redmi" in manufacturer || "poco" in manufacturer
        val installed = hosts.filter { isInstalled(context, it.packageName) || isInstalled(context, it.enginePackage) }
        if (installed.isEmpty()) return CarLifeProfile.GENERIC
        if (xiaomiDevice && installed.any { it.profile == CarLifeProfile.XIAOMI }) {
            return CarLifeProfile.XIAOMI
        }
        return installed.first().profile
    }

    /** Launch from a visible Activity; Android blocks background starts from a Service. */
    fun launch(context: Context, kind: LinkKind = LinkKind.OPPO, log: (String) -> Unit): Boolean {
        val profile = kind.profile
        for (host in orderedFor(profile)) {
            if (!isInstalled(context, host.packageName) && !isInstalled(context, host.enginePackage)) continue
            log("已检测到车联组件：${host.label}（${host.packageName}）")
            for (activity in host.activities) {
                if (tryStart(context, host.packageName, activity)) {
                    log("已打开车联入口：$activity")
                    if (kind == LinkKind.XIAOMI) {
                        log("请在 CarWith 中选择「百度 CarLife 无线连接 / 手机互联」并保持连接页开启")
                    }
                    return true
                }
            }
            val menu = try {
                context.packageManager.getLaunchIntentForPackage(host.packageName)
            } catch (_: Exception) {
                null
            }
            if (menu != null) {
                menu.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                if (runCatching { context.startActivity(menu) }.isSuccess) {
                    log("已打开车联应用主页，请手动进入 CarLife 连接页")
                    return true
                }
            }
            log("无法自动打开 ${host.label}，请从系统车联界面手动进入 CarLife")
        }
        log("未检测到 ${kind.short} 组件；若本机装的是另一套车联，请在设置 → 本机互联里切换类型")
        return false
    }

    /**
     * 只返回与所选互联类型一致的入口。跨类型回退会打开另一套车联，然后用错误的握手去连，
     * 现象是「一直等待手机端监听」，所以这里宁可不打开并让用户切换类型。
     */
    private fun orderedFor(profile: CarLifeProfile): List<Host> =
        if (profile == CarLifeProfile.GENERIC) hosts else hosts.filter { it.profile == profile }

    private fun tryStart(context: Context, packageName: String, activity: String): Boolean {
        val intent = Intent().apply {
            component = ComponentName(packageName, activity)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    private fun isInstalled(context: Context, packageName: String): Boolean =
        try {
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
            true
        } catch (_: Exception) {
            false
        }
}
