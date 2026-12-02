package com.xmz28.carwithin.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 车机端导航桥：收到投屏 App 的请求，用 CarWith 自己的入口把导航指令发给车机屏上的百度地图。
 *
 * <p>为什么不让 App 直接发：App 一 {@code startActivity(baidumap://map/navi...)}，
 * 会被 CarWith 的 HomeActivity 当成「第三方想开地图 App」拦掉（系统日志
 * {@code START ... result code=102}），车机那边什么都不会发生；而 shell 直接 am start
 * 却能成功。所以改由 CarWith 进程内部走它自己的 API：
 * {@code com.carwith.launcher.map.k.v().a0(context, "com.baidu.BaiduMap", uri)}
 * ——这是 CarWith 点「家 / 公司」卡片时走的同一条路，会自己处理车机屏、包名和实例复用。
 */
final class CarNaviBridge {

    static final String ACTION_RESUME_NAV = "com.xmz28.carwithin.action.RESUME_NAV";
    /** 和 DestHooks 里同名，App 收到就停掉后续补发。 */
    static final String ACTION_CAR_NAVI_ON = "com.xmz28.carwithin.action.CAR_NAVI_ON";
    private static final String APP_PACKAGE = "com.xmz28.carwithin";

    private static final List<Context> registered = new ArrayList<>();
    private static volatile Context appContext;
    private static volatile long lastNaviOnAt;

    static void install(ClassLoader loader) {
        Logs.i("车机导航桥已装载（等待 App 的 " + ACTION_RESUME_NAV + "）");
        hookMapNavStatus(loader);
    }

    /**
     * 盯着 CarWith 自己的「地图正在导航」状态。
     *
     * <p>{@code MapConfigManager.setMapNavStatus(pkgName, isNavigation)} 是 CarWith 记
     * 「车机屏上这块地图是不是在导航」的地方——它的侧边导航胶囊、巡航自动接管
     * （{@code NavigationCruseAutoHelper}）都听这一个开关。所以它比百度那边任何信号都准：
     * 一变 true 就说明车机真的在导航了，App 该停掉补发（再补一条会把导航退掉重算）。
     */
    private static void hookMapNavStatus(ClassLoader loader) {
        try {
            Class<?> type = XposedHelpers.findClassIfExists(
                    "com.carwith.launcher.map.MapConfigManager", loader);
            if (type == null) {
                Logs.i("没找到 MapConfigManager，车机导航状态监视跳过");
                return;
            }
            XposedBridge.hookAllMethods(type, "setMapNavStatus", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Boolean navigating = null;
                    for (Object arg : param.args) {
                        if (arg instanceof Boolean) navigating = (Boolean) arg;
                    }
                    if (navigating == null || !navigating) return;
                    notifyNaviOn();
                }
            });
            Logs.i("车机导航状态监视已挂上：MapConfigManager.setMapNavStatus");
        } catch (Throwable error) {
            Logs.e("hook MapConfigManager 失败", error);
        }
    }

    private static void notifyNaviOn() {
        long now = System.currentTimeMillis();
        synchronized (CarNaviBridge.class) {
            if (now - lastNaviOnAt < 5000) return;
            lastNaviOnAt = now;
        }
        Context context = appContext;
        if (context == null) context = HookConfig.appContext();
        if (context == null) return;
        try {
            Intent notice = new Intent(ACTION_CAR_NAVI_ON);
            notice.setPackage(APP_PACKAGE);
            notice.putExtra("reason", "carNavStatus");
            notice.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(notice);
            Logs.i("车机地图已在导航（CarWith 状态），通知 App 停止补发");
        } catch (Throwable error) {
            Logs.e("广播车机导航状态失败", error);
        }
    }

    /** CarWith 的 Application 起来后注册接收器。 */
    static void attach(Context context) {
        if (context == null) return;
        appContext = context;
        synchronized (registered) {
            if (registered.contains(context)) return;
            registered.add(context);
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_RESUME_NAV);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    String uri = intent == null ? null : intent.getStringExtra("uri");
                    if (uri == null || uri.isEmpty()) return;
                    resumeNavi(ctx, uri);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            Logs.i("车机导航桥接收器已注册");
        } catch (Throwable error) {
            Logs.e("注册车机导航桥失败", error);
        }
    }

    /**
     * 从 CarWith 进程里发一条手机端导航意图。
     *
     * <p>为什么绕这一道：投屏 App 自己 startActivity 会被 CarWith 当「第三方开地图」
     * 拦掉（{@code result code=102}），车机毫无反应；而同样的意图从系统/自身进程发出去
     * 能过，百度地图收到后会因为它已经连着 CarWith 而把导航转给车机屏（实测有效）。
     */
    private static void resumeNavi(Context context, String uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            // 必须显式指定「手机这块屏」：不指定的话 CarWith 会在框架层把地图 App 的启动
            // 重定向到车机屏（实测车机卡上会冒出手机版百度地图首页），导航永远起不来。
            // CarWith 自己处理 systemui 的跳转时也是这么写的（HomeActivity.y2）。
            android.app.ActivityOptions options = android.app.ActivityOptions.makeBasic();
            options.setLaunchDisplayId(0);
            context.startActivity(intent, options.toBundle());
            Logs.i("已从车机进程在手机屏发起导航：" + uri);
        } catch (Throwable error) {
            Logs.e("发起车机导航失败：" + uri, error);
        }
    }
}
