package com.example.carwithin.vendor.media;

/** H.264 encoder profiles mirrored from MediaCodecInfo.CodecProfileLevel. */
public final class AvcProfile {
    private AvcProfile() {}
    public static final int BASELINE = 1;
    public static final int MAIN = 2;

    public static String label(int profile) {
        return profile == MAIN ? "Main（更清晰）" : "Baseline（兼容）";
    }
}
