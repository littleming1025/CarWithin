package com.xmz28.carwithin.xposed;

import de.robv.android.xposed.XposedBridge;

/** 统一出口：既写 logcat（adb logcat -s CWXposed），也写进 LSPosed 日志。 */
final class Logs {
    static final String TAG = "CWXposed";

    static void i(String message) {
        android.util.Log.i(TAG, message);
        try {
            XposedBridge.log("[CarWithin] " + message);
        } catch (Throwable ignored) {
            // 没有框架时（比如在 IDE 里跑）忽略
        }
    }

    static void e(String message, Throwable error) {
        android.util.Log.e(TAG, message, error);
        try {
            XposedBridge.log("[CarWithin] " + message + " :: " + error);
        } catch (Throwable ignored) {
        }
    }
}
