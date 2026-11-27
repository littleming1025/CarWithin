package com.example.carwithin;

/** Name families suggest a protocol; the P2P controller still verifies the full selected identity. */
public final class DeviceCatalog {
    private DeviceCatalog() {}
    public static boolean ninebotCandidate(String name) {
        return name!=null && name.matches("DIRECT-9c4h[A-Za-z0-9]{4,16}");
    }
    public static boolean zeehoCandidate(String name) {
        return name!=null && name.matches("ZEEHO-[A-Fa-f0-9]{6}");
    }
    /** 2026 款 AE4i Pro/Pro+ 仪表自报 HUName=CFDL29-F200，P2P 名称不再是 ZEEHO- 前缀。 */
    public static boolean ae4iCandidate(String name) {
        return zeehoCandidate(name) || name!=null && name.matches("CFDL[0-9A-Za-z]+-[A-Za-z0-9]{2,16}");
    }
    public static boolean tailingCandidate(String name) {
        return name!=null && name.matches("TL-DASH-[A-Fa-f0-9]{6}");
    }
}
