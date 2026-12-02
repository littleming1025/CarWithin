package com.xmz28.carwithin.xposed;

import android.app.ActivityOptions;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 替 CarWithin 在车机屏打开「百度地图手机版」。
 *
 * 注意：不是 CarWith 的 BigMapLauncherActivity / 百度 HiCar 车机地图。用户要的是手机版
 * com.baidu.BaiduMap 在仪表那块虚拟屏上全屏显示，路线与导航都由手机版自己负责。
 * 模块跑在 CarWith 进程里只是为了借它的 Context 找到车机屏并替我们发起 startActivity，
 * 全程不需要 root。App 侧只发一条广播（com.xmz28.carwithin.action.OPEN_CAR_MAP）。
 */
final class CarMap {

    private static final String ACTION = "com.xmz28.carwithin.action.OPEN_CAR_MAP";
    private static final String CARWITH = "com.miui.carlink";
    /** 百度地图手机版（不是车机版 / HiCar）。 */
    private static final String BAIDU_MOBILE = "com.baidu.BaiduMap";

    private static boolean registered = false;

    static void install(ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length == 0 || !(param.args[0] instanceof Context)) return;
                    register((Context) param.args[0]);
                }
            });
            Logs.i("已挂钩 Application.attach，等广播");
        } catch (Throwable error) {
            Logs.e("挂钩 Application.attach 失败", error);
        }
    }

    private static void register(Context context) {
        if (registered) return;
        registered = true;
        try {
            IntentFilter filter = new IntentFilter(ACTION);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            Logs.i("广播接收器已注册：" + ACTION);
        } catch (Throwable error) {
            Logs.e("注册广播接收器失败", error);
        }
    }

    private static final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Logs.i("收到打开大地图请求");
            Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
            new Handler(Looper.getMainLooper()).post(() -> open(app));
        }
    };

    private static void open(Context context) {
        Display target = carDisplay(context);
        if (target == null) {
            Logs.e("没找到车机屏，放弃打开百度地图手机版", new IllegalStateException("no carlink display"));
            return;
        }
        Intent intent;
        try {
            intent = context.getPackageManager().getLaunchIntentForPackage(BAIDU_MOBILE);
        } catch (Throwable error) {
            intent = null;
            Logs.e("查询百度地图手机版失败", error);
        }
        if (intent == null) {
            Logs.e("没找到百度地图手机版 " + BAIDU_MOBILE, new IllegalStateException("package missing"));
            return;
        }
        // MULTIPLE_TASK 让手机版在仪表那块屏上单独起一个任务；否则 singleTask 的地图会
        // 把手机上已有的任务原样搬到前台，结果还是留在手机屏。
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(target.getDisplayId());
            context.startActivity(intent, options.toBundle());
            Logs.i("已在车机屏 " + target.getDisplayId() + " 拉起百度地图手机版 " + BAIDU_MOBILE);
        } catch (Throwable error) {
            Logs.e("带 displayId 启动百度地图手机版失败", error);
            try {
                context.startActivity(intent);
                Logs.i("已退回默认屏启动百度地图手机版（仪表未全屏）");
            } catch (Throwable second) {
                Logs.e("默认屏启动也失败", second);
            }
        }
    }

    /** 车机屏：虚拟屏名字是包名，桌面那块最宽；即使还有别的 CarWith 屏也照常启动手机版地图。 */
    private static Display carDisplay(Context context) {
        try {
            DisplayManager manager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (manager == null) return null;
            Display best = null;
            for (Display display : manager.getDisplays()) {
                Logs.i("display " + display.getDisplayId() + " name=" + display.getName()
                        + " " + display.getMode().getPhysicalWidth() + "×" + display.getMode().getPhysicalHeight());
                if (!String.valueOf(display.getName()).contains(CARWITH)) continue;
                if (best == null || display.getMode().getPhysicalWidth() > best.getMode().getPhysicalWidth()) {
                    best = display;
                }
            }
            return best;
        } catch (Throwable error) {
            Logs.e("枚举显示器失败", error);
            return null;
        }
    }
}
