package com.xmz28.carwithin.xposed;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 百度地图（com.baidu.BaiduMap）的钩子。
 *
 * 仪表上那张导航卡是它的 HiCar 页面（com.baidu.hicar.HiCarMapsActivity），
 * 由 CarWith 用 openapi 拉起。逆向确认路线类型由
 * HiCarRoutePageCommand.c() 决定，它读 URI 的 type= 参数：
 *   car=0（驾车） / bus=1 / walk=2 / ride=3（骑行）。
 * CarWith 写死发 type=car，所以仪表上永远是汽车路线。
 * 这里把 c() 强制改成 3（ride），让仪表路线页按骑行规划。
 *
 * 每个 hook 独立安装，单个类找不到不影响其它 hook。
 */
final class BaiduMapHooks {

    private static final String HICAR = "com.baidu.hicar.HiCarMapsActivity";
    private static final String ROUTE_CMD = "com.baidu.hicar.openapi.command.HiCarRoutePageCommand";
    private static final String NAVI_CMD = "com.baidu.hicar.openapi.command.HiCarNaviApiCommand";
    private static final String OPENAPI = "com.baidu.hicar.openapi.b";
    /** CarWith 用 UCAR 协议问「手机现在是否在导航」，百度地图这边的应答方。 */
    private static final String WALK_NAVI_SERVICE = "com.baidu.hicar.service.WalkNaviService";
    private static final String NAVI_MANAGER = "com.baidu.baidunavis.BaiduNaviManager";

    /** 0=驾车 1=公交 2=步行 3=骑行，来自 HiCarRoutePageCommand.c() 的分支。 */
    private static final int ROUTE_TYPE_RIDE = 3;

    static void install(ClassLoader loader) {
        hookOpenApi(loader);
        hookRouteType(loader);
        hookNaviType(loader);
        hookActivity(loader);
        hookUcarNavState(loader);
        hookConfigListener(loader);
        // 记录用户要去哪儿：投屏成功后由车机侧补一条导航指令接着走。
        DestHooks.install(loader);
    }

    /**
     * 让百度地图如实回答「手机是否在导航」。
     *
     * <p>CarWith 连上后只发一条 {@code hicarmap/cruiserPage}（进巡航），不发导航指令，
     * 根因就在这里：它启动前会先问地图 App 一句「你手机端在导航吗」，问的就是 UCAR 服务
     * {@code AbstractUCarMapAppService} 的 {@code isNavOn()}。而百度地图这个类的实现是
     * 写死 {@code return false}（只有步行服务实现了它，且直接返回 false）。
     *
     * <p>CarWith 拿到 false，就认为手机没在导航，于是只开巡航页——手机上的骑行导航
     * 自然接不上。这里改成读百度地图自己的导航引擎状态。
     */
    private static void hookUcarNavState(ClassLoader loader) {
        try {
            Class<?> service = XposedHelpers.findClassIfExists(WALK_NAVI_SERVICE, loader);
            if (service == null) {
                Logs.e("没找到 " + WALK_NAVI_SERVICE + "，CarWith 仍会认为手机没在导航",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(service, "isNavOn", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    boolean real = navigating(loader);
                    Object origin = param.getResult();
                    param.setResult(real);
                    Logs.i("UCAR 问导航状态：原始 " + origin + " -> " + real);
                }
            });
            Logs.i("已挂钩 " + WALK_NAVI_SERVICE + ".isNavOn()：如实上报导航状态");
        } catch (Throwable error) {
            Logs.e("hook UCAR 导航状态失败", error);
        }
    }

    /** 读百度地图导航引擎：{@code isProNaviBegin()} 为真表示确实在导航中。 */
    private static boolean navigating(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClass(NAVI_MANAGER, loader);
            Object instance = XposedHelpers.callStaticMethod(manager, "getInstance");
            Object pro = XposedHelpers.callMethod(instance, "isProNaviBegin");
            Object cruise = XposedHelpers.callMethod(instance, "isCruiseBegin");
            Logs.i("导航引擎状态：导航中=" + pro + "，巡航中=" + cruise);
            return Boolean.TRUE.equals(pro);
        } catch (Throwable error) {
            Logs.e("读导航引擎状态失败", error);
            return false;
        }
    }

    /**
     * 探测：车机巡航页拉起时，把百度地图手里的路线参数打出来。
     *
     * <p>目的是找出「手机端正在导航的目的地」存在哪个字段——拿到它，才能在车机侧
     * 补一条 navi 指令把导航接过去。
     */
    private static void probeRouteModel(ClassLoader loader) {
        try {
            Class<?> model = XposedHelpers.findClassIfExists(
                    "com.baidu.baidumaps.route.model.RouteSearchModel", loader);
            if (model == null) return;
            Object instance = XposedHelpers.callStaticMethod(model, "getInstance");
            if (instance == null) return;
            dumpBean("mRouteSearchParam",
                    XposedHelpers.getObjectField(instance, "mRouteSearchParam"));
            dumpBean("mSearchParam",
                    XposedHelpers.getObjectField(instance, "mSearchParam"));
            Object routeParam = XposedHelpers.getObjectField(instance, "mRouteSearchParam");
            if (routeParam != null) {
                dumpBean("  起点", XposedHelpers.getObjectField(routeParam, "mStartNode"));
                dumpBean("  终点", XposedHelpers.getObjectField(routeParam, "mEndNode"));
            }
        } catch (Throwable error) {
            Logs.e("探测路线参数失败", error);
        }
    }

    private static void dumpBean(String label, Object bean) {
        if (bean == null) {
            Logs.i(label + " = null");
            return;
        }
        Logs.i(label + " 类型 " + bean.getClass().getName());
        for (java.lang.reflect.Field field : bean.getClass().getFields()) {
            try {
                Object value = field.get(bean);
                if (value == null) continue;
                String text = String.valueOf(value);
                if (text.length() > 140) text = text.substring(0, 140) + "…";
                Logs.i("  " + label + "." + field.getName() + " = " + text);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 百度地图进程也接配置广播，切「强制骑行」后不用重启百度地图。 */
    private static void hookConfigListener(ClassLoader loader) {
        try {
            Class<?> application = XposedHelpers.findClassIfExists("android.app.Application", loader);
            if (application == null) return;
            XposedBridge.hookAllMethods(application, "attach", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length == 0 || !(param.args[0] instanceof android.content.Context)) {
                        return;
                    }
                    HookConfig.attach((android.content.Context) param.args[0]);
                    DestHooks.attach((android.content.Context) param.args[0]);
                }
            });
        } catch (Throwable error) {
            Logs.e("挂钩 Application.attach 失败", error);
        }
    }

    /** 诊断：openapi 分发器收到什么 Uri、创建什么命令。 */
    private static void hookOpenApi(ClassLoader loader) {
        try {
            Class<?> api = XposedHelpers.findClassIfExists(OPENAPI, loader);
            if (api == null) {
                Logs.e("没找到 " + OPENAPI, new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(api, "r", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0) {
                        Logs.i("openapi.r 收到：" + param.args[0]);
                        if (param.args[0] instanceof Intent) {
                            notifyCarNavi((Intent) param.args[0]);
                        }
                    }
                }
            });
            Logs.i("已挂钩 " + OPENAPI + ".r()");
        } catch (Throwable error) {
            Logs.e("hook openapi 失败", error);
        }
    }

    /** 核心：无论 URI 里 type= 是什么，路线页一律按骑行(3)规划。 */
    private static void hookRouteType(ClassLoader loader) {
        try {
            Class<?> cmd = XposedHelpers.findClassIfExists(ROUTE_CMD, loader);
            if (cmd == null) {
                Logs.e("没找到 " + ROUTE_CMD + "，骑行路线 hook 未生效",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(cmd, "c", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!HookConfig.forceRide()) return;
                    Logs.i("HiCarRoutePageCommand.c() 被调用，强制返回 " + ROUTE_TYPE_RIDE + "（骑行）");
                    param.setResult(ROUTE_TYPE_RIDE);
                }
            });
            XposedBridge.hookAllConstructors(cmd, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Logs.i("HiCarRoutePageCommand 构造：" + (param.args.length > 0 ? param.args[0] : ""));
                }
            });
            Logs.i("已挂钩 " + ROUTE_CMD + ".c()：强制骑行路线");
        } catch (Throwable error) {
            Logs.e("hook 路线类型失败", error);
        }
    }

    /**
     * 核心之二：直接发起导航时也强制骑行。
     *
     * CarWith 从车机端点「开始导航」走的是 HiCarNaviApiCommand，不经过路线页，所以
     * 只钩 HiCarRoutePageCommand.c() 没用在它身上。逆向确认：
     *  - HiCarNaviApiCommand.f() 读 NaviApiModel（c10.a）的 type 字段，再作为 int 传给
     *    openapi.d.u(...) 的算路方式；
     *  - type: 0=驾车 1=公交 2=步行 3=骑行。
     *
     * 这里只在进入 f() 之前把模型的 type 改成 3，作用域严格限制在这条命令上，
     * 不碰搜索、路况等其它 openapi 调用。
     */
    private static void hookNaviType(ClassLoader loader) {
        try {
            Class<?> cmd = XposedHelpers.findClassIfExists(NAVI_CMD, loader);
            if (cmd == null) {
                Logs.e("没找到 " + NAVI_CMD + "，直接导航的骑行 hook 未生效",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(cmd, "f", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!HookConfig.forceRide()) return;
                    forceRide(param.thisObject);
                }
            });
            Logs.i("已挂钩 " + NAVI_CMD + ".f()：直接导航强制骑行");
        } catch (Throwable error) {
            Logs.e("hook 直接导航方式失败", error);
        }
    }

    /** 把 HiCarNaviApiCommand 手里的 NaviApiModel.type 改成骑行。 */
    private static void forceRide(Object command) {
        try {
            Object model = XposedHelpers.getObjectField(command, "z");
            if (model == null) return;
            int before = XposedHelpers.getIntField(model, "o");
            if (before == ROUTE_TYPE_RIDE) return;
            XposedHelpers.setIntField(model, "o", ROUTE_TYPE_RIDE);
            Logs.i("直接导航方式 " + before + " -> " + ROUTE_TYPE_RIDE + "（骑行）");
        } catch (Throwable error) {
            Logs.e("改写直接导航方式失败", error);
        }
    }

    /** 诊断：把 HiCar 页面拉起时的 Uri 与 extras 打出来。 */
    private static void hookActivity(ClassLoader loader) {
        try {
            Class<?> activity = XposedHelpers.findClassIfExists(HICAR, loader);
            if (activity == null) {
                Logs.e("没找到 " + HICAR, new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(activity, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    rewriteRouteType(param.thisObject);
                    dump("onCreate", param.thisObject);
                    probeRouteModel(loader);
                }
            });
            XposedBridge.hookAllMethods(activity, "onNewIntent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof Intent) {
                        rewriteIntent((Intent) param.args[0]);
                        dumpIntent("newIntent", (Intent) param.args[0]);
                        notifyCarNavi((Intent) param.args[0]);
                    }
                    dump("onNewIntent", param.thisObject);
                }
            });
        } catch (Throwable error) {
            Logs.e("hook HiCar Activity 失败", error);
        }
    }

    /**
     * 车机真的进了导航就通知 App 别再补发了。
     *
     * <p>App 那边的接续是有重试的（连上后百度地图的 CarLife 会话要几十秒才就绪，
     * 早补的指令会被丢掉）。车机这边一确认进入导航就发一条，App 收到后停掉后面的重试，
     * 免得重复补发把导航又从头算一遍。
     */
    private static void notifyCarNavi(Intent intent) {
        try {
            if (intent == null) return;
            Uri data = intent.getData();
            if (data == null) return;
            String uri = data.toString();
            if (!uri.contains("navi") || uri.contains("cruiserPage")) return;
            DestHooks.notifyCarNaviOn("newIntent");
        } catch (Throwable error) {
            Logs.e("通知 App 车机已导航失败", error);
        }
    }

    /** 把 Activity 的 Intent data 里 type=car 改成 type=ride（骑行）。 */    private static void rewriteRouteType(Object activity) {
        try {
            Object intent = XposedHelpers.callMethod(activity, "getIntent");
            if (intent instanceof Intent) rewriteIntent((Intent) intent);
        } catch (Throwable error) {
            Logs.e("改写 HiCar Intent 失败", error);
        }
    }

    /**
     * 百度 HiCar 路线页按 URI 的 type= 决定出行方式：
     * car=驾车 / bus=公交 / walk=步行 / ride=骑行（逆向 HiCarRoutePageCommand.c 确认）。
     * CarWith 写死传 car，这里在 Intent 层改成 ride。
     */
    private static void rewriteIntent(Intent intent) {
        try {
            if (!HookConfig.forceRide()) return;
            Uri data = intent.getData();
            if (data == null) return;
            String uri = data.toString();
            if (!uri.contains("routepage")) return;
            String type = data.getQueryParameter("type");
            if ("ride".equals(type)) return;
            String fixed = uri.replace("type=car", "type=ride")
                    .replace("type=walk", "type=ride")
                    .replace("type=bus", "type=ride")
                    .replace("type=bike", "type=ride");
            if (fixed.equals(uri) && type == null) {
                fixed = uri + (uri.contains("?") ? "&" : "?") + "type=ride";
            }
            intent.setData(Uri.parse(fixed));
            Logs.i("HiCar 路线类型 car -> ride（骑行）：" + fixed);
        } catch (Throwable error) {
            Logs.e("改写路线 Uri 失败", error);
        }
    }

    private static void dump(String where, Object activity) {
        try {
            Object intent = XposedHelpers.callMethod(activity, "getIntent");
            if (intent instanceof Intent) dumpIntent(where, (Intent) intent);
        } catch (Throwable error) {
            Logs.e("读取 HiCar Intent 失败", error);
        }
    }

    private static void dumpIntent(String where, Intent intent) {
        if (intent == null) {
            Logs.i("HiCar " + where + "：Intent 为空");
            return;
        }
        StringBuilder sb = new StringBuilder("HiCar ").append(where)
                .append("：action=").append(intent.getAction())
                .append(" data=").append(intent.getDataString());
        Bundle extras = intent.getExtras();
        if (extras != null && !extras.isEmpty()) {
            for (String key : extras.keySet()) {
                Object value;
                try {
                    value = extras.get(key);
                } catch (Throwable error) {
                    value = "?";
                }
                sb.append(" | ").append(key).append("=").append(value);
            }
        }
        Logs.i(sb.toString());
    }
}
