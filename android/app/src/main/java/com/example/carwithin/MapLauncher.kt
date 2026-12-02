package com.example.carwithin

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 把百度地图拉到前台，供 [AutoMap] 使用。
 *
 * 目标始终是「百度地图手机版」（com.baidu.BaiduMap），不是 CarWith 的百度 HiCar 车机地图。
 * 这里**完全不需要 root**：
 *  - 手机端这档就是普通 startActivity；
 *  - 车机全屏这档给 LSPosed 模块发一条广播，由模块在 CarWith 进程里找到那块虚拟屏，
 *    再把百度地图手机版 launch intent 起在仪表上。
 */
internal object MapLauncher {
    private const val TAG = "CarWithin"
    private const val BAIDU = "com.baidu.BaiduMap"

    /** LSPosed 模块：模块内部会接这条广播，并在车机屏打开大地图。 */
    internal const val MODULE_PACKAGE = "com.xmz28.carwithin.xposed"
    internal const val ACTION_OPEN_CAR_MAP = "com.xmz28.carwithin.action.OPEN_CAR_MAP"
    private const val CARWITH = "com.miui.carlink"

    /** 在手机上打开百度地图（全屏前台）。 */
    fun launchPhone(context: Context): String {
        val intent = context.packageManager.getLaunchIntentForPackage(BAIDU)
            ?: return "自动打开地图：没找到百度地图，跳过"
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        return try {
            context.startActivity(intent)
            "自动打开地图：已在手机端打开百度地图手机版"
        } catch (error: Exception) {
            Log.w(TAG, "launch baidu map failed", error)
            "自动打开地图：手机端启动失败 · ${error.message}"
        }
    }

    /** 模块装没装（装与启用是两件事，这里只能看包在不在）。 */
    fun moduleInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(MODULE_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /**
     * 在仪表上全屏打开百度地图手机版：请 LSPosed 模块代劳。
     * 模块没装时如实说明——不回落手机端，那条路会被 CarWith 拦，反而把车机画面停掉。
     */
    fun launchCar(context: Context): String {
        if (!moduleInstalled(context)) {
            return "自动打开地图：没装 CarWithin 骑行模块（LSPosed），车机全屏这一档用不了"
        }
        val intent = Intent(ACTION_OPEN_CAR_MAP).apply {
            setPackage(CARWITH)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        return try {
            context.sendBroadcast(intent)
            Log.i(TAG, "request module open baidu map mobile on car display")
            "自动打开地图：已请模块在车机屏打开百度地图手机版（3 秒内没反应就是模块没启用）"
        } catch (error: Exception) {
            Log.w(TAG, "send open-car-map failed", error)
            "自动打开地图：请求模块失败 · ${error.message}"
        }
    }
}
