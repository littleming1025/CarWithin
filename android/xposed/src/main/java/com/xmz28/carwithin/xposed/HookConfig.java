package com.xmz28.carwithin.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XSharedPreferences;

/**
 * 模块配置：开关在模块界面上写，被 hook 的进程在运行时读。
 *
 * <p>读的顺序：
 * <ol>
 *   <li>{@link HookProvider}——模块导出的 ContentProvider，跨进程可靠，实测可用；</li>
 *   <li>{@link XSharedPreferences}——LSPosed 的 prefs 镜像，能读就用，读不到不影响。</li>
 * </ol>
 *
 * <p>另外模块界面保存后会发一条显式广播，进程内立即刷新内存值，不用等重启。
 */
final class HookConfig {

    static final String MODULE_PKG = "com.xmz28.carwithin.xposed";
    static final String PREFS = "carwithin_hook";
    static final String ACTION_CONFIG = "com.xmz28.carwithin.action.HOOK_CONFIG";

    /** 车机端地图卡走哪条路。 */
    static final String KEY_MAP_MODE = "map_mode";
    /** 强制骑行导航（两种模式都适用）。 */
    static final String KEY_FORCE_RIDE = "force_ride";
    /** 连上车机后，把手机上正在进行的导航补到车机上。 */
    static final String KEY_AUTO_NAV = "auto_nav";

    /**
     * 镜像跟随：CarWith 把手机百度地图按手机版跑在车机卡上，这里放行车机卡跟着百度的
     * Activity 跳转走，手机上开始导航，车机卡就跟着进导航页。
     */
    static final String MODE_MIRROR = "mirror";
    /**
     * 车机端原生导航：让 CarWith 认为不是手机版模式（isUcarMode），车机会调起自己的
     * HiCar 导航卡（实测能显示骑行导航）。
     */
    static final String MODE_NATIVE = "native";
    /** 不干预：两种 hook 都不装，恢复 CarWith 原生行为。 */
    static final String MODE_OFF = "off";

    private static volatile String mapMode = MODE_NATIVE;
    private static volatile boolean forceRide = true;
    private static volatile boolean autoNav = true;
    private static volatile boolean loaded = false;
    private static volatile Context appContext;

    private static final List<Context> registered = new ArrayList<>();

    private HookConfig() {
    }

    /**
     * 目标进程拿到 Context 时调用一次：读配置 + 注册广播。
     * 重复调用安全。
     */
    static void attach(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        appContext = app;
        if (!loaded) load(app);
        listen(context);
    }

    private static synchronized void load(Context context) {
        if (loaded) return;
        // 1) ContentProvider：跨进程最可靠的一条。
        try {
            Bundle result = context.getContentResolver()
                    .call(HookProvider.URI, HookProvider.METHOD, null, null);
            if (result != null) {
                mapMode = normalize(result.getString(KEY_MAP_MODE));
                forceRide = result.getBoolean(KEY_FORCE_RIDE, true);
                autoNav = result.getBoolean(KEY_AUTO_NAV, true);
                loaded = true;
                Logs.i("读取模块配置（provider）：地图模式=" + mapMode + "，强制骑行=" + forceRide);
                return;
            }
        } catch (Throwable error) {
            Logs.e("通过 provider 读模块配置失败，改读 XSharedPreferences", error);
        }
        // 2) LSPosed 的 prefs 镜像，作为兜底。
        try {
            XSharedPreferences prefs = new XSharedPreferences(MODULE_PKG, PREFS);
            prefs.reload();
            mapMode = normalize(prefs.getString(KEY_MAP_MODE, MODE_NATIVE));
            forceRide = prefs.getBoolean(KEY_FORCE_RIDE, true);
            autoNav = prefs.getBoolean(KEY_AUTO_NAV, true);
            Logs.i("读取模块配置（prefs）：地图模式=" + mapMode + "，强制骑行=" + forceRide);
        } catch (Throwable error) {
            Logs.e("读取模块配置失败，用默认值（车机端原生导航/强制骑行）", error);
        } finally {
            loaded = true;
        }
    }

    /** 没拿到 Context 时按默认值走，绝不因为读配置失败卡住投屏。 */
    static String mapMode() {
        return mapMode;
    }

    /** 目标进程的 Application Context，供写 provider 用；没拿到为 null。 */
    static Context appContext() {
        return appContext;
    }

    static boolean forceRide() {
        return forceRide;
    }

    /** 连上车机后是否把手机上的导航补过去。 */
    static boolean autoResumeNav() {
        return autoNav;
    }

    static boolean isMirror() {
        return MODE_MIRROR.equals(mapMode);
    }

    static boolean isNative() {
        return MODE_NATIVE.equals(mapMode);
    }

    static boolean isMirrorOrNative() {
        return MODE_MIRROR.equals(mapMode) || MODE_NATIVE.equals(mapMode);
    }

    /** 目标进程里注册配置广播，切换开关后不用重启进程。 */
    static void listen(final Context context) {
        if (context == null) return;
        synchronized (registered) {
            if (registered.contains(context)) return;
            registered.add(context);
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_CONFIG);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    reload(intent);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            Logs.i("配置广播接收器已注册");
        } catch (Throwable error) {
            Logs.e("注册配置广播失败", error);
        }
    }

    private static void reload(Intent intent) {
        if (intent == null) return;
        String mode = intent.getStringExtra(KEY_MAP_MODE);
        if (mode != null) {
            mapMode = normalize(mode);
            Logs.i("配置广播：地图模式 -> " + mapMode);
        }
        if (intent.hasExtra(KEY_FORCE_RIDE)) {
            forceRide = intent.getBooleanExtra(KEY_FORCE_RIDE, true);
            Logs.i("配置广播：强制骑行 -> " + forceRide);
        }
        if (intent.hasExtra(KEY_AUTO_NAV)) {
            autoNav = intent.getBooleanExtra(KEY_AUTO_NAV, true);
            Logs.i("配置广播：连上接着导航 -> " + autoNav);
        }
        loaded = true;
    }

    /** 读界面写下的值，非法值一律回落到默认。 */
    static String readMode(SharedPreferences prefs) {
        return normalize(prefs.getString(KEY_MAP_MODE, MODE_NATIVE));
    }

    static String normalize(String mode) {
        if (MODE_NATIVE.equals(mode) || MODE_OFF.equals(mode) || MODE_MIRROR.equals(mode)) {
            return mode;
        }
        return MODE_NATIVE;
    }

    /** 模块界面保存后调一下，让 provider 的进程顺便预热（可选）。 */
    static void warmUp(Context context) {
        try {
            context.getContentResolver().call(HookProvider.URI, HookProvider.METHOD, null, null);
        } catch (Throwable ignored) {
        }
    }

    static Uri providerUri() {
        return HookProvider.URI;
    }
}
