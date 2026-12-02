package com.xmz28.carwithin.xposed;

import android.app.ActivityOptions;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 车机端地图卡的两条路，由模块界面上的开关切换。
 *
 * <p>逆向确认 CarWith 决定地图卡怎么起，只看一个开关：
 * {@code audio_video_connect_setting/car_map_mobile_mode}（读它的是 {@code w2.m.k()}）。
 * 这个值最终变成启动百度地图时塞进 Intent 的 {@code isUcarMode = !car_map_mobile_mode}：
 *
 * <ul>
 *   <li>{@code isUcarMode = false}：百度地图按「手机版」跑，车机卡就是手机版首页；</li>
 *   <li>{@code isUcarMode = true}：百度地图按车机模式跑，车机会调起自己的
 *       {@code com.baidu.hicar.HiCarMapsActivity}，手机上开始导航后这里就是车机版导航卡。</li>
 * </ul>
 *
 * <p>所以两种模式都从这一个点切：
 *
 * <ul>
 *   <li><b>镜像跟随</b>：{@code k() = true}（手机版），另外放行百度地图在车机屏的
 *       Activity 跳转——CarWith 原本对百度地图的跳转是静默丢弃的，
 *       导致车机上的实例永远停在首页。</li>
 *   <li><b>车机端原生导航</b>：{@code k() = false}（车机模式），跳转规则保持 CarWith 原样。</li>
 *   <li><b>不干预</b>：两处都不改。</li>
 * </ul>
 */
final class MapModeHooks {

    /** 连车配置的读取入口，k() 就是 car_map_mobile_mode。 */
    private static final String CONNECT_SETTING = "w2.m";
    private static final String HOME = "com.carwith.launcher.home.HomeActivity";

    private static final String BAIDU = "com.baidu.BaiduMap";
    private static final String AMAP = "com.autonavi.minimap";

    /** k() 每次起地图都会被调一轮，日志只在对不上时打一次，免得刷屏。 */
    private static volatile Boolean lastOverridden;

    static void install(ClassLoader loader) {
        hookMobileMode(loader);
        hookActivityRedirect(loader);
        hookContext(loader);
        // 投屏 App 接不动车机导航（它 startActivity 会被 CarWith 拦掉，result code=102），
        // 所以由 CarWith 进程自己把导航指令发给车机屏上的百度地图。
        CarNaviBridge.install(loader);
    }

    /**
     * 车机地图卡模式：镜像 → 手机版，原生 → 车机模式。不干预时保留 CarWith 自己的值。
     */
    private static void hookMobileMode(ClassLoader loader) {
        try {
            Class<?> setting = XposedHelpers.findClassIfExists(CONNECT_SETTING, loader);
            if (setting == null) {
                Logs.e("没找到 " + CONNECT_SETTING + "，地图卡模式切换不可用",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(setting, "k", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!HookConfig.isMirrorOrNative()) return;
                    boolean want = HookConfig.isMirror();
                    Object origin = param.getResult();
                    param.setResult(want);
                    if (!Boolean.valueOf(want).equals(origin)
                            && !Boolean.valueOf(want).equals(lastOverridden)) {
                        lastOverridden = want;
                        Logs.i("地图卡模式 -> " + (want ? "手机版" : "车机模式（原生导航）")
                                + "，CarWith 原值 " + origin);
                    }
                }
            });
            Logs.i("已挂钩 " + CONNECT_SETTING + ".k()：地图卡模式");
        } catch (Throwable error) {
            Logs.e("hook 地图卡模式失败", error);
        }
    }

    /**
     * 镜像跟随：把 CarWith 丢掉的那次跳转真正执行掉。
     *
     * <p>HomeActivity.y2() 处理「投屏应用想在车机屏跳 Activity」，对百度/高德是直接
     * return（连提示都不弹）。于是车机上的百度地图实例永远停在首页，手机上开始导航也
     * 切不过去。这里在镜像模式下接管：把原始 Intent 原样在车机那块屏上启动。
     */
    private static void hookActivityRedirect(ClassLoader loader) {
        try {
            Class<?> home = XposedHelpers.findClassIfExists(HOME, loader);
            if (home == null) {
                Logs.e("没找到 " + HOME + "，镜像跳转放行不可用",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedHelpers.findAndHookMethod(home, "y2", Context.class, Intent.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!HookConfig.isMirror()) return;
                            if (param.args.length < 3) return;
                            Context context = param.args[0] instanceof Context
                                    ? (Context) param.args[0] : null;
                            Intent wrapper = param.args[1] instanceof Intent
                                    ? (Intent) param.args[1] : null;
                            int display = param.args[2] instanceof Integer
                                    ? (Integer) param.args[2] : -1;
                            if (context == null || wrapper == null || display < 0) return;

                            String target = wrapper.getStringExtra("target_package_name");
                            if (!BAIDU.equals(target) && !AMAP.equals(target)) return;
                            Intent source = sourceIntent(wrapper);
                            if (source == null) return;

                            if (launch(context, source, display)) {
                                Logs.i("镜像跟随：已放行 " + target + " 在车机屏 "
                                        + display + " 的跳转 " + source.getComponent());
                                param.setResult(null);
                            }
                        }
                    });
            Logs.i("已挂钩 " + HOME + ".y2()：放行百度地图在车机屏的跳转");
        } catch (Throwable error) {
            Logs.e("hook 镜像跳转失败", error);
        }
    }

    /** 拿被包装的原始 Intent（CarWith 的 AMS 拦截后塞进来的）。 */
    private static Intent sourceIntent(Intent wrapper) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return wrapper.getParcelableExtra("src_intent_from_caller", Intent.class);
            }
            Object value = wrapper.getParcelableExtra("src_intent_from_caller");
            return value instanceof Intent ? (Intent) value : null;
        } catch (Throwable error) {
            return null;
        }
    }

    private static boolean launch(Context context, Intent source, int display) {
        try {
            Intent intent = new Intent(source);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(display);
            context.startActivity(intent, options.toBundle());
            return true;
        } catch (Throwable error) {
            Logs.e("在车机屏启动被拦的 Intent 失败", error);
            return false;
        }
    }

    /** 拿 CarWith 的 Context 读配置并注册广播，切换开关后进程内即时生效。 */
    private static void hookContext(ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args.length == 0 || !(param.args[0] instanceof Context)) return;
                            HookConfig.attach((Context) param.args[0]);
                            CarNaviBridge.attach((Context) param.args[0]);
                            // 投送音频开关：收到 App 的请求就改 CarWith 自己的音频通道，声音才能真正回到手机
                            AudioChannelHooks.attach((Context) param.args[0]);
                        }
                    });
        } catch (Throwable error) {
            Logs.e("挂钩 Application.attach 失败", error);
        }
    }
}
