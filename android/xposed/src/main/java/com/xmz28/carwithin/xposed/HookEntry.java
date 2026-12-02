package com.xmz28.carwithin.xposed;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 模块入口。只做分发，具体挂钩子在各自的 Hooks 类里。
 *
 * 三个目标进程：
 *  - com.miui.carlink：CarWith 车机端，车型判定、百度地图桥接、ClientVerify 都在这里；
 *  - com.baidu.carlife.xiaomi：CarWith 手机端引擎，功能表解析与导航方式切换在这里；
 *  - com.baidu.BaiduMap：百度地图，仪表上那张导航卡其实是它的 HiCar 页面。
 */
public class HookEntry implements IXposedHookLoadPackage, IXposedHookZygoteInit {

    @Override
    public void initZygote(StartupParam startupParam) {
        Logs.i("zygote 初始化，模块路径 " + startupParam.modulePath);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        String pkg = lp.packageName;
        try {
            if ("com.miui.carlink".equals(pkg)) {
                Logs.i("进入 CarWith 车机端：" + lp.processName);
                CarmanHooks.install(lp.classLoader);
                CarMap.install(lp.classLoader);
                // 车机地图卡的两种模式（镜像跟随 / 车机端原生导航），由模块界面上的开关决定。
                MapModeHooks.install(lp.classLoader);
                // 「投送音频」开关要落到 CarWith 自己的音频通道上（只靠 App 不放声音是关不掉改道的）。
                AudioChannelHooks.install(lp.classLoader);
            } else if ("com.baidu.carlife.xiaomi".equals(pkg)) {
                Logs.i("进入 CarWith 手机端引擎：" + lp.processName);
                CarlifeEngineHooks.install(lp.classLoader);
            } else if ("com.baidu.BaiduMap".equals(pkg)) {
                Logs.i("进入百度地图：" + lp.processName);
                BaiduMapHooks.install(lp.classLoader);
                // 拦截「进入百度CarLife专属导航模式」弹窗（主进程 com.baidu.BaiduMap）。
                // 弹窗类在 classes12.dex，只有主进程加载；子进程加载不到会安全跳过。
                CarLifeDialogHooks.install(lp.classLoader);
            }
        } catch (Throwable error) {
            Logs.e("装载 " + pkg + " 失败", error);
        }
    }
}
