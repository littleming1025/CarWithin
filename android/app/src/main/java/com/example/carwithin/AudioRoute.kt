package com.example.carwithin

/**
 * 模拟车机端（第 ② 层）自己的喇叭出口。
 *
 * 声音链路是三段：
 * ```
 *   ① 手机本机音频（原生） → ② 手机模拟的 CarWith 车机端 → ③ 车机仪表
 * ```
 *
 * 本应用就是第 ② 层。「投送音频」（[ProjectionService.selectForwardAudio]）决定 ①→② 这一段
 * 有没有声音：关掉时 ②③ 全都没声，手机恢复本机原生发声；打开时 ② 把收到的音频当作
 * 「车机自己的声音」放出来。
 *
 * 车机长在手机上，所以它的喇叭物理上就是手机的扬声器或已连接的蓝牙设备——由这里选。
 *
 * **这里没有「仪表」档。** 仪表属于第 ③ 层（把 ② 的画面和声音再投一次），不是车机的喇叭。
 * 仪表连上后会作为蓝牙音频设备出现，选「跟随系统」或「蓝牙设备」自然就落到它上面。
 *
 * 每个档位在目标设备不在时一律回退手机扬声器，绝不静音。
 */
internal enum class AudioRoute(val key: String, val title: String, val summary: String) {
    SYSTEM("system", "跟随系统", "车机喇叭跟随手机：有蓝牙音频就走蓝牙，否则手机外放"),
    PHONE("phone", "手机外放", "车机声音固定从手机扬声器播出"),
    BLUETOOTH("bluetooth", "蓝牙设备", "优先走已连接的蓝牙音频设备（仪表连上后就是仪表喇叭）"),
    ;

    companion object {
        /**
         * 旧版本把「仪表」当成第 ② 层的出口存过（`instrument`），那是把第 ③ 层混了进来；
         * 现在统一按「跟随系统」读，真仪表连上后自然走它的蓝牙音频。
         */
        fun of(key: String?): AudioRoute = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}
