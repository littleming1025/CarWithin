package com.example.carwithin.vendor.carlife;

/** Phone-side CarLife host profile. All profiles share the same seven loopback channels. */
public enum CarLifeProfile {
    /** Unknown host: keep the legacy OPPO-compatible handshake. */
    GENERIC,
    /** OPPO Car+ / CarLife+ (legacy 4.0 flow). */
    OPPO,
    /** Xiaomi CarWith + com.baidu.carlife.xiaomi (4.1 authenticated flow). */
    XIAOMI
}
