package com.xmz28.carwithin.xposed;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * 把模块的开关暴露给被 hook 的进程。
 *
 * <p>为什么不用 XSharedPreferences：LSPosed 的 prefs 镜像是给「模块自己」写的文件，
 * 权限 0660、属主是模块 uid，被 hook 的 CarWith / 百度地图根本读不到（实测如此）。
 * ContentProvider 是系统提供的跨进程通道，只要 exported 就能查，不需要 root，
 * 也不用给目标 App 加任何权限。
 *
 * <p>只读，写还是走模块自己的界面。
 */
public class HookProvider extends ContentProvider {

    public static final String AUTHORITY = "com.xmz28.carwithin.xposed.config";
    public static final String METHOD = "config";
    /** 读上一次记录的目的地。 */
    public static final String METHOD_DEST = "dest";
    /** 写目的地（百度地图进程里捕获到就存进来）。 */
    public static final String METHOD_DEST_PUT = "dest_put";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/config");

    public static final String DEST_NAME = "dest_name";
    public static final String DEST_LAT = "dest_lat";
    public static final String DEST_LNG = "dest_lng";
    public static final String DEST_URI = "dest_uri";
    public static final String DEST_TIME = "dest_time";
    public static final String DEST_SOURCE = "dest_source";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (METHOD_DEST_PUT.equals(method)) return putDest(extras);
        if (METHOD_DEST.equals(method)) return readDest();
        if (!METHOD.equals(method)) return null;
        SharedPreferences prefs = getContext() == null ? null
                : getContext().getSharedPreferences(HookConfig.PREFS, 0);
        Bundle result = new Bundle();
        if (prefs == null) {
            result.putString(HookConfig.KEY_MAP_MODE, HookConfig.MODE_NATIVE);
            result.putBoolean(HookConfig.KEY_FORCE_RIDE, true);
            result.putBoolean(HookConfig.KEY_AUTO_NAV, true);
            return result;
        }
        result.putString(HookConfig.KEY_MAP_MODE, HookConfig.readMode(prefs));
        result.putBoolean(HookConfig.KEY_FORCE_RIDE,
                prefs.getBoolean(HookConfig.KEY_FORCE_RIDE, true));
        result.putBoolean(HookConfig.KEY_AUTO_NAV,
                prefs.getBoolean(HookConfig.KEY_AUTO_NAV, true));
        return result;
    }

    /** 百度地图进程把目的地存进来，落盘到模块自己的 prefs。 */
    private Bundle putDest(Bundle extras) {
        if (extras == null) return null;
        SharedPreferences prefs = prefs();
        if (prefs == null) return null;
        prefs.edit()
                .putString(DEST_NAME, extras.getString("name", ""))
                .putFloat(DEST_LAT, (float) extras.getDouble("lat", 0))
                .putFloat(DEST_LNG, (float) extras.getDouble("lng", 0))
                .putString(DEST_URI, extras.getString("uri", ""))
                .putString(DEST_SOURCE, extras.getString("source", ""))
                .putLong(DEST_TIME, extras.getLong("time", System.currentTimeMillis()))
                .apply();
        return null;
    }

    /** 投屏进程 / App 读回来，决定要不要给车机补一条导航指令。 */
    private Bundle readDest() {
        Bundle result = new Bundle();
        SharedPreferences prefs = prefs();
        if (prefs == null) return result;
        result.putString(DEST_NAME, prefs.getString(DEST_NAME, ""));
        result.putDouble(DEST_LAT, prefs.getFloat(DEST_LAT, 0));
        result.putDouble(DEST_LNG, prefs.getFloat(DEST_LNG, 0));
        result.putString(DEST_URI, prefs.getString(DEST_URI, ""));
        result.putString(DEST_SOURCE, prefs.getString(DEST_SOURCE, ""));
        result.putLong(DEST_TIME, prefs.getLong(DEST_TIME, 0));
        return result;
    }

    private SharedPreferences prefs() {
        return getContext() == null ? null
                : getContext().getSharedPreferences(HookConfig.PREFS, 0);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
