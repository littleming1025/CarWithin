package com.xmz28.carwithin.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 拦截手机百度地图的「百度CarLife已连接 / 进入百度CarLife专属导航模式」弹窗。
 *
 * 逆向 com.baidu.baidumaps.duhelper.carlife.CarLifeConnectPresenter（classes12.dex）：
 *  - onCarLifeConnected()            检测到 CarLife 连接，准备弹窗；
 *  - requestShowDialog()             走 HomeDialogManager 优先级排队；
 *  - showCarLifeConnectDialog()      真正 new BluetoothConnectDialog(...).r() 弹出来；
 *  - showCarLifeConnectDialog$lambda$3  点「进入导航后切换」→ 打开 routepage?type=car（驾车）。
 *
 * 这个弹窗纯粹是百度地图自己的引导/广告，挡住仪表导航、点错还会跳到驾车路线页，
 * 对我们「手机骑行导航 → 投屏」的流程有百害无一利。这里把展示链路整个掐掉：
 *  - onCarLifeConnected / requestShowDialog / showCarLifeConnectDialog 直接置空返回；
 *  - 同时把开关 isCarlifeDialogSwitchOn() 强制为 false，双保险。
 *
 * 只拦弹窗，不碰导航本身：手机百度地图里已经开始的骑行导航照常运行。
 * 类在 com.baidu.BaiduMap 主进程加载，作用域需勾选百度地图。
 */
final class CarLifeDialogHooks {

    private static final String PRESENTER =
            "com.baidu.baidumaps.duhelper.carlife.CarLifeConnectPresenter";
    private static final String GLOBAL_CONFIG =
            "com.baidu.mapframework.common.config.GlobalConfig";

    static void install(ClassLoader loader) {
        boolean any = false;

        Class<?> presenter = XposedHelpers.findClassIfExists(PRESENTER, loader);
        if (presenter != null) {
            // 展示链路三处都拦，任一处生效即可；重复拦截无害。
            // onCarLifeConnected 是「车机连上了」的唯一回调，顺便拿它当接续导航的触发点。
            blockVoid(presenter, "onCarLifeConnected");
            XposedBridge.hookAllMethods(presenter, "onCarLifeConnected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    DestHooks.onCarLifeConnected();
                }
            });
            blockVoid(presenter, "requestShowDialog");
            blockVoid(presenter, "showCarLifeConnectDialog");
            any = true;
            Logs.i("已挂钩 " + PRESENTER + "：拦截 CarLife 专属导航弹窗");
        } else {
            Logs.e("没找到 " + PRESENTER + "，弹窗拦截未安装",
                    new IllegalStateException("class missing"));
        }

        Class<?> config = XposedHelpers.findClassIfExists(GLOBAL_CONFIG, loader);
        if (config != null) {
            try {
                XposedBridge.hookAllMethods(config, "isCarlifeDialogSwitchOn", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Logs.i("isCarlifeDialogSwitchOn " + param.getResult() + " -> false（关掉弹窗开关）");
                        param.setResult(Boolean.FALSE);
                    }
                });
                any = true;
                Logs.i("已挂钩 " + GLOBAL_CONFIG + ".isCarlifeDialogSwitchOn()");
            } catch (Throwable error) {
                Logs.e("hook isCarlifeDialogSwitchOn 失败", error);
            }
        }

        if (!any) Logs.e("CarLife 弹窗拦截一个 hook 都没装上", new IllegalStateException("no hook"));
    }

    /** 让一个 void 方法直接返回，什么都不做。 */
    private static void blockVoid(Class<?> clazz, String method) {
        try {
            XposedBridge.hookAllMethods(clazz, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Logs.i("拦截 " + clazz.getSimpleName() + "." + method + "()：不弹专属导航提示");
                    param.setResult(null);
                }
            });
        } catch (Throwable error) {
            Logs.e("hook " + method + " 失败", error);
        }
    }
}
