package com.example.carwithin

import com.example.carwithin.vendor.carlife.CarLifeProfile

/**
 * 手机侧互联实现。它只决定「CarLife 用哪套握手、打开哪个车联入口」，
 * 与仪表侧实现（[InstrumentModel]）完全独立：两者分别由各自的开关选择。
 *
 * 原仓库只有 OPPO Car+ 那套流程，所以默认值是 [OPPO]——不切换时应用行为与原版一致；
 * 选 [XIAOMI] 才启用 CarWith 4.1 的统计包/准入/功能表/RSA+AES 流程。
 */
internal enum class LinkKind(
    val title: String,
    val short: String,
    val profile: CarLifeProfile,
    val handshake: String,
    val entry: String,
) {
    OPPO(
        title = "OPPO Car+（原版流程）",
        short = "OPPO Car+",
        profile = CarLifeProfile.OPPO,
        handshake = "0x18027 会话 UUID + 标准 4.0 认证",
        entry = "com.oplus.ocar",
    ),
    XIAOMI(
        title = "小米 CarWith 4.1",
        short = "小米 CarWith",
        profile = CarLifeProfile.XIAOMI,
        handshake = "0x18027 统计包 + 0x1804C 准入 + 0x18051 功能表 + RSA/AES",
        entry = "com.miui.carlink",
    );

    companion object {
        fun of(name: String?): LinkKind = entries.firstOrNull { it.name == name } ?: OPPO
    }
}
