package com.example.carwithin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.util.Locale

/**
 * 把「手机上正在进行的这次导航」接到车机上。
 *
 * 起因：CarWith 连上后只给百度地图发一条 `hicarmap/cruiserPage`（进巡航），手机端那个导航
 * 会话不会被迁移到车机上；CarWith 自己那套「手机导航中 → 切车机」只适配了高德
 * （`MapOnPhoneNavStatus` 里写死 com.autonavi.minimap），百度这条路没人接。
 *
 * 做法：
 *  1. LSPosed 模块在百度地图进程里记下用户的目的地（算路/导航意图两处都能拿到）；
 *  2. 模块把目的地用广播发给本应用（百度地图连车时会被系统重启，内存里的记录会丢）；
 *  3. 投屏连上后，本应用补一条 `baidumap://map/navi` 指令，百度地图会把它转给 CarWith，
 *     车机就从巡航切进导航（实测有效）。
 */
internal object NaviHandoff {

    private const val TAG = "CarWithin"

    /** 模块（百度地图进程）发过来的目的地。 */
    const val ACTION_DEST = "com.xmz28.carwithin.action.DEST"
    /** 模块确认车机已经进了导航，收到就别再补发了。 */
    const val ACTION_CAR_NAVI_ON = "com.xmz28.carwithin.action.CAR_NAVI_ON"
    /** 请车机端（模块在 CarWith 进程里）代发导航指令。 */
    const val ACTION_RESUME_NAV = "com.xmz28.carwithin.action.RESUME_NAV"
    private const val CARWITH = "com.miui.carlink"
    private const val PREFS = "navi_handoff"
    private const val KEY_NAME = "dest_name"
    private const val KEY_LAT = "dest_lat"
    private const val KEY_LNG = "dest_lng"
    private const val KEY_TIME = "dest_time"
    /** 界面上的「连上后接着导航」开关。 */
    private const val KEY_ENABLED = "auto_nav"

    /** 超过这个时间的旧目的地不再自动接续，免得几天前的目的地突然跳出来。 */
    private const val MAX_AGE_MS = 2 * 60 * 60 * 1000L

    private const val BAIDU = "com.baidu.BaiduMap"

    /** 车机上一次确认进入导航的时间，用来停掉重复补发。 */
    @Volatile
    private var carNaviAt: Long = 0

    fun onCarNaviStarted(reason: String?) {
        carNaviAt = System.currentTimeMillis()
        Log.i(TAG, "车机已进入导航（${reason ?: "未知来源"}），后续补发取消")
    }

    /**
     * 车机是不是已经因为我们的补发挥了导航。
     *
     * <p>补发要重试几次：CarWith 一连接，百度地图会被系统重启，它的 CarLife 会话
     * 要几十秒才重新就绪，早发的导航指令会被直接丢掉。
     * 但重试不能瞎发——导航一旦跑起来，再补一条 navi 指令百度会把这次导航退掉重算，
     * 车机直接从导航退回巡航。所以车机一确认进导航就停，判据是「导航页真的起来了」
     * （模块会广播），不是「指令发到了」。
     */
    fun carAlreadyNavigating(since: Long): Boolean =
        carNaviAt > since && System.currentTimeMillis() - carNaviAt < 120_000

    /** 模块发来目的地时落盘。 */
    fun save(context: Context, name: String?, lat: Double, lng: Double) {        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_NAME, name ?: "")
            .putFloat(KEY_LAT, lat.toFloat())
            .putFloat(KEY_LNG, lng.toFloat())
            .putLong(KEY_TIME, System.currentTimeMillis())
            .apply()
        Log.i(TAG, "记下导航目的地：name=$name lat=$lat lng=$lng")
    }

    /** 「连上后接着导航」是否开着（默认开）。 */
    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, enabled).apply()
        Log.i(TAG, "「连上后接着导航」-> $enabled")
    }

    /** 投屏连上后调用：有新鲜目的地就补一条导航指令。 */
    fun resume(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, true)) return "自动接续导航：开关关着，跳过"
        val time = prefs.getLong(KEY_TIME, 0)
        if (time == 0L) return "自动接续导航：没有记到目的地，跳过"
        if (System.currentTimeMillis() - time > MAX_AGE_MS) {
            return "自动接续导航：目的地太旧了（超过 2 小时），跳过"
        }
        val name = prefs.getString(KEY_NAME, "").orEmpty()
        val lat = prefs.getFloat(KEY_LAT, 0f).toDouble()
        val lng = prefs.getFloat(KEY_LNG, 0f).toDouble()
        val uri = buildUri(name, lat, lng) ?: return "自动接续导航：目的地数据不完整，跳过"
        // 必须让 CarWith 自己发：本应用直接 startActivity(baidumap://...) 会被 CarWith 的
        // HomeActivity 当「第三方开地图」拦掉（系统日志 result code=102），车机毫无反应。
        val request = Intent(NaviHandoff.ACTION_RESUME_NAV).apply {
            setPackage(CARWITH)
            putExtra("uri", uri)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        }
        return try {
            context.sendBroadcast(request)
            "自动接续导航：已请车机接着走「${name.ifEmpty { "这次导航的目的地" }}」"
        } catch (error: Exception) {
            Log.w(TAG, "request car navi failed", error)
            "自动接续导航：请求失败 · ${error.message}"
        }
    }

    /** 车机侧导航 Uri：CarWith 点「家/公司」卡片时用的就是这一个入口。 */
    private fun buildUri(name: String, lat: Double, lng: Double): String? {
        val hasPoint = lat != 0.0 && lng != 0.0
        return when {
            hasPoint -> String.format(
                Locale.US,
                "baidumap://map/navi?location=%.6f,%.6f&coord_type=gcj02&src=com.xiaomi.carlink",
                lat, lng,
            )
            name.isNotEmpty() ->
                "baidumap://map/navi?query=${Uri.encode(name)}" +
                    "&coord_type=gcj02&src=com.xiaomi.carlink"
            else -> null
        }
    }
}

/** 接模块（百度地图进程）发来的目的地与车机导航状态。 */
class NaviDestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            NaviHandoff.ACTION_CAR_NAVI_ON ->
                NaviHandoff.onCarNaviStarted(intent.getStringExtra("reason"))
            NaviHandoff.ACTION_DEST -> {
                val lat = intent.getDoubleExtra("lat", 0.0)
                val lng = intent.getDoubleExtra("lng", 0.0)
                val name = intent.getStringExtra("name")
                if (lat == 0.0 && lng == 0.0 && name.isNullOrEmpty()) return
                NaviHandoff.save(context, name, lat, lng)
            }
        }
    }
}
