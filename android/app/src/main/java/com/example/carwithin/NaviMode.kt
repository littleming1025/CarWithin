package com.example.carwithin

/**
 * CarWith / CarLife 车机端（本应用）向手机声明的「车型」，决定 CarWith 车机界面里的导航方式。
 *
 * CarWith 8.8.x（`com.baidu.carlife.xiaomi`）在功能表同步阶段解析两个键：
 *
 *  - `NAVI_TYPE`：0 = 乘用车，1 = 电动车（骑行），2 = 摩托车；
 *  - `BIKE_NAVI`：值为 1 时置 `isBikeNavi` 并切到骑行（`NaviTypeLogicManager.updateNaviType(Bike)`）。
 *
 * 两者都会让 CarWith 自己把地图切到对应模式，画面仍是 CarWith 的车机界面，
 * 不需要手机镜像投屏。切换要重新握手，所以改完必须重开一次投屏。
 */
enum class NaviMode(val key: String, val title: String, val summary: String, val naviType: Int) {
    DRIVE("drive", "驾车（乘用车）", "CarWith 默认行为", 0),
    RIDE("ride", "骑行（电动两轮车）", "按骑行路线规划，仍走 CarWith 界面", 1),
    MOTO("moto", "摩托车", "按摩托车路线规划", 2),
    ;

    /** CarWith 的 `BIKE_NAVI` 只在骑行时需要显式置 1。 */
    val bikeNavi: Boolean get() = this == RIDE

    companion object {
        fun of(key: String?): NaviMode = entries.find { it.key == key } ?: DRIVE
    }
}
