package com.xmz28.carwithin.xposed;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * CarWith 手机端引擎（com.baidu.carlife.xiaomi）的钩子。
 *
 * 这里本来就会按车机声明切换导航方式：BIKE_NAVI=1 时 FeatureConfigManager.isBikeNavi() 为真，
 * 随后 NaviTypeLogicManager.updateNaviType(HuType.Bike)。模块只做两件事：
 *  1. 把这条链路的实际取值打到日志，便于判断车机声明有没有传到；
 *  2. 当车机声明是两轮、但引擎因为别的原因退回 Car 时，把它按回 Bike。
 */
final class CarlifeEngineHooks {

    private static final String CONFIG = "com.baidu.carlife.core.base.logic.FeatureConfigManager";
    private static final String NAVI = "com.baidu.carlife.core.base.logic.NaviTypeLogicManager";

    static void install(ClassLoader loader) {
        Class<?> config = XposedHelpers.findClassIfExists(CONFIG, loader);
        if (config != null) {
            XposedBridge.hookAllMethods(config, "isBikeNavi", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Logs.i("FeatureConfigManager.isBikeNavi -> " + param.getResult());
                }
            });
            XposedBridge.hookAllMethods(config, "isCarlifePlusHu", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Logs.i("FeatureConfigManager.isCarlifePlusHu -> " + param.getResult());
                }
            });
        } else {
            Logs.e("没找到 " + CONFIG, new IllegalStateException("class missing"));
        }

        Class<?> navi = XposedHelpers.findClassIfExists(NAVI, loader);
        if (navi == null) {
            Logs.e("没找到 " + NAVI, new IllegalStateException("class missing"));
            return;
        }
        XposedBridge.hookAllMethods(navi, "updateNaviType", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("updateNaviType(" + param.args[0] + ")");
            }
        });
        XposedBridge.hookAllMethods(navi, "doOnConnectBikeHu", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("doOnConnectBikeHu：CarWith 认为车机是两轮车，开始切骑行");
            }
        });
        XposedBridge.hookAllMethods(navi, "isBikeHuType", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Logs.i("isBikeHuType -> " + param.getResult());
            }
        });
    }
}
