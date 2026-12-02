package com.example.carwithin

import android.content.Context
import android.content.Intent

/**
 * 「投送音频」开关的另一半：告诉 CarWith 关掉/打开它自己的音频通道。
 *
 * 为什么只靠本应用「不放声音」做不到「手机原生发声」——CarWith 一开投屏就用 AudioPolicy 的
 * loopback 把手机所有媒体声音抓进 remote-submix（`dumpsys media.audio_flinger` 里那条
 * `AUDIO_DEVICE_IN_REMOTE_SUBMIX`），被抓住的声音在手机上已经是静音的。本应用不播放，就只有
 * 静音，不会回到喇叭。
 *
 * 所以开关关掉时必须让 CarWith 自己别再抓：它有一个 `close_carwith_audio_channel`
 * 开关（`audio_video_connect_setting` 这个 SP），为 true 时 `l1.d.M()` 一个录音器都不建，
 * 音频改由系统按正常路由（蓝牙 / 外放）播放——这才是真正的“手机原生发声”。
 * App 没有权限写别的应用的 SP，这件事交给 LSPosed 模块（[ACTION_AUDIO_NATIVE]）。
 */
internal object CarAudioMode {

    const val ACTION_AUDIO_NATIVE = "com.xmz28.carwithin.action.AUDIO_NATIVE"

    /** 模块所在进程（CarWith 车机端）。 */
    private const val CARLINK_PACKAGE = "com.miui.carlink"

    /**
     * @param native true = 声音留在手机上（关掉投送音频）；false = 交给 CarWith 的音频通道。
     *
     * 和导航桥一样是显式广播（带包名），模块在 CarWith 进程里注册的是 exported 接收器。
     */
    fun request(context: Context, native: Boolean) {
        runCatching {
            val intent = Intent(ACTION_AUDIO_NATIVE).apply {
                setPackage(CARLINK_PACKAGE)
                putExtra("native", native)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            }
            context.sendBroadcast(intent)
        }
    }
}
