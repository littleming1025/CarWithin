package com.example.carwithin

/**
 * 连上 CarWith 之后要不要顺手把百度地图打开。
 *
 * 用户确认的目标状态是「界面仍然是 CarWith，只是导航方式切到骑行」，所以不再提供
 * 在车机屏上盖一层地图的档位——那会把 CarWith 桌面整个遮住，而且手机版地图在
 * 1024×484 的虚拟屏上会被拉伸。只保留手机上打开这一可选档位。
 */
enum class AutoMap(val key: String, val title: String, val summary: String) {
    OFF("off", "关闭", "保持 CarWith 界面，不额外打开地图"),
    PHONE("phone", "手机端打开", "在手机上全屏打开百度地图（会弹是否断开车机端）"),
    ;

    companion object {
        fun of(key: String?): AutoMap = entries.find { it.key == key } ?: OFF
    }
}
