package com.xmz28.carwithin.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

import java.lang.reflect.Field;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 在百度地图进程里记下「用户导航要去哪儿」，供投屏成功后让车机端接着导航。
 *
 * <p>背景：CarWith 连上后只发一条 {@code hicarmap/cruiserPage}（巡航），手机端的导航会话
 * 不会被迁移到车机上；而 CarWith 的「手机导航中 → 切车机」只对高德做了适配
 * （{@code MapOnPhoneNavStatus} 里写死 {@code com.autonavi.minimap}），百度这条路没人接。
 *
 * <p>于是换一条路：模块在百度地图里把目的地记下来，投屏成功后再补一条
 * {@code baidumap://map/navi?location=..} 指令，车机就会从巡航切进导航（实测有效）。
 *
 * <p>目的地有多个来源，谁先拿到用谁：
 * <ol>
 *   <li>{@code BaiduNaviManager.launchNavigator(...)} 的起终点参数——驾车导航必经；</li>
 *   <li>App 内部跳转导航页时携带的 {@code baidumap://map/navi...} 意图——骑行/步行走这条；</li>
 *   <li>路线规划结果 {@code RoutePlanModel} 的终点节点——兜底。</li>
 * </ol>
 */
final class DestHooks {

    /** 手动取证：adb shell am broadcast -a com.xmz28.carwithin.action.DUMP */
    static final String ACTION_DUMP = "com.xmz28.carwithin.action.DUMP";
    /** 手动回放：adb shell am broadcast -a com.xmz28.carwithin.action.REPLAY */
    static final String ACTION_REPLAY = "com.xmz28.carwithin.action.REPLAY";
    /** 发给投屏 App 的目的地。 */
    static final String ACTION_DEST = "com.xmz28.carwithin.action.DEST";
    /** 车机确实进了导航，App 收到后停止重试。 */
    static final String ACTION_CAR_NAVI_ON = "com.xmz28.carwithin.action.CAR_NAVI_ON";
    private static final String APP_PACKAGE = "com.xmz28.carwithin";

    private static final String NAVI_MANAGER = "com.baidu.baidunavis.BaiduNaviManager";
    private static final String ROUTE_SEARCH_MANAGER = "com.baidu.baidumaps.route.search.RouteSearchManager";
    private static final String MAPS_ACTIVITY = "com.baidu.baidumaps.MapsActivity";
    private static final String ROUTE_PLAN_MODEL = "bt0.c";

    private static volatile String destUri;
    private static volatile String destName;
    private static volatile double destLat;
    private static volatile double destLng;
    private static volatile String destSource;
    private static volatile long destTime;
    private static volatile long lastReplayAt;
    private static volatile long lastNaviOnAt;

    private static final Object LOCK = new Object();

    static void install(ClassLoader loader) {
        hookLaunchNavigator(loader);
        hookStartActivity(loader);
        hookRouteSearch(loader);
        hookBikeRoute(loader);
        hookMapActivity(loader);
        hookNaviGuide(loader);
        Logs.i("目的地捕获已装载（导航意图 + 算路 + 骑行算路 + launchNavigator + 导航页监视）");
    }

    /**
     * 监视「车机屏上真的进了导航」，进一次就通知 App 停手。
     *
     * <p>为什么要这个信号：投屏连上后 App 会分几轮补发导航指令（百度地图被重启后
     * CarLife 会话要几十秒才就绪，早发的会被丢掉）。但补发是有副作用的——导航已经在跑
     * 的时候再发一条 navi 指令，百度会把这次导航整个退掉重新算路。实测日志：
     * 第一次补发（连接后 18 秒）已经把车机带进导航（{@code BNHiCarRouteGuideFragment}
     * 04:05:06 创建），紧接着第二轮补发（04:05:27）触发
     * {@code HiCarBaseTask.goBack} + {@code setMapNavStatus isNavigation=false}，
     * 车机又退回了巡航页。
     *
     * <p>所以停了重试的判据必须是「车机真的进导航」，不是「指令发出去了」——
     * 指令 15 毫秒就到百度地图进程了，但那只说明它收到了。
     */
    private static void hookNaviGuide(ClassLoader loader) {
        // 车机屏导航页的 Fragment：只有真的进导航才会创建（巡航走的是 TLCruisePage）。
        Class<?> guide = XposedHelpers.findClassIfExists(
                "com.baidu.baidunavis.hicarnavi.BNHiCarRouteGuideFragment", loader);
        if (guide == null) {
            Logs.i("没找到 BNHiCarRouteGuideFragment，车机导航页监视跳过");
            return;
        }
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                notifyCarNaviOn(param.method.getName());
            }
        };
        XposedBridge.hookAllConstructors(guide, hook);
        XposedBridge.hookAllMethods(guide, "onCreateView", hook);
        Logs.i("车机导航页监视已挂上：BNHiCarRouteGuideFragment");
    }

    /** 通知投屏 App：车机已经进导航了，后面的补发都别发了。 */
    static void notifyCarNaviOn(String reason) {
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            // 一个导航页会连着创建好几次（构造 + onCreateView），5 秒内只报一次。
            if (now - lastNaviOnAt < 5000) return;
            lastNaviOnAt = now;
        }
        Context context = HookConfig.appContext();
        if (context == null) return;
        try {
            Intent intent = new Intent(ACTION_CAR_NAVI_ON);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra("reason", reason);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(intent);
            Logs.i("车机已进入导航（" + reason + "），通知 App 停止补发");
        } catch (Throwable error) {
            Logs.e("通知 App 车机已导航失败", error);
        }
    }

    /**
     * 骑行的算路入口：{@code RouteSearchManager.calcRoutePlanByBike(FootBikeRouteSearchParam, SearchResponse)}。
     *
     * <p>骑行的参数类和驾车的不是一套（{@code FootBikeRouteSearchParam} 只多一个偏好字段，
     * 起终点在父类 {@code CommonSearchParam} 里），字段名未知，这里把参数对象整棵打一遍，
     * 再由 {@link #readEndpoint} 按「像终点」的字段名去找。
     */
    private static void hookBikeRoute(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists(ROUTE_SEARCH_MANAGER, loader);
            if (manager == null) return;
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    for (Object arg : param.args) {
                        if (arg == null) continue;
                        String type = arg.getClass().getName();
                        if (!type.contains("footbike") && !type.contains("FootBike")) continue;
                        deepDump("骑行算路参数", arg, 0);
                        for (String field : new String[]{"mEndNode", "mEndPoint", "endNode", "mEnd"}) {
                            Object end = readField(arg, field);
                            if (end == null) continue;
                            double[] point = readPoint(end);
                            if (point == null) continue;
                            save("calcRoutePlanByBike", readName(end), point[0], point[1], null);
                            break;
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(manager, "calcRoutePlanByBike", hook);
            XposedBridge.hookAllMethods(manager, "calcRoutePlanByMultiBike", hook);
            // 「从已有路线直接开导航」这条也接上，参数同样是起终点节点。
            XposedBridge.hookAllMethods(manager, "calcRoutePlanByNavi", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    captureFromNodes(param.args, "calcRoutePlanByNavi");
                }
            });
            // 诊断：骑行参数对象一被 new 出来就说明骑行算路开始了，顺便把调用栈打出来，
            // 好知道骑行实际走的是哪个入口（骑行导航没有走 calcRoutePlanByBike）。
            Class<?> paramClass = XposedHelpers.findClassIfExists(
                    "com.baidu.baidumaps.route.footbike.model.FootBikeRouteSearchParam", loader);
            if (paramClass != null) {
                XposedBridge.hookAllConstructors(paramClass, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        Logs.i("骑行参数对象已创建，调用栈：\n" + stackTrace());
                        deepDump("骑行参数", p.thisObject, 0);
                        captureFromNodes(p.thisObject == null ? new Object[0]
                                : new Object[]{p.thisObject}, "FootBikeRouteSearchParam");
                    }
                });
            }
            Logs.i("已挂钩 calcRoutePlanByBike：骑行算路目的地");
        } catch (Throwable error) {
            Logs.e("hook 骑行算路失败", error);
        }
    }

    /** 打印 6 层调用栈，用于认路。 */
    private static String stackTrace() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder();
        for (int i = 2; i < frames.length && i < 9; i++) {
            sb.append("\n    at ").append(frames[i]);
        }
        return sb.toString();
    }

    /** 反射读字段，读不到返回 null，不抛。 */    private static Object readField(Object bean, String name) {
        Class<?> type = bean.getClass();
        while (type != null && type != Object.class) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(bean);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 把对象第一层字段打出来，用于认路（只打非静态、非集合）。 */
    private static void deepDump(String label, Object bean, int depth) {
        Class<?> type = bean.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(bean);
                    if (value == null) continue;
                    if (value instanceof java.util.Map || value instanceof java.util.List) continue;
                    String text = String.valueOf(value);
                    if (text.length() > 160) text = text.substring(0, 160) + "…";
                    Logs.i(label + " ." + field.getName() + " = " + text);
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
    }

    /**
     * 算路 → 导航的唯一出口：{@code RouteSearchManager.calcRouteToNaviRoute(activity, 起点, 终点, 途经, ...)}。
     * 车机端（openapi）和手机端点击「开始导航」最后都汇到这里，是拿到终点最稳的一处。
     */
    private static void hookRouteSearch(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists(ROUTE_SEARCH_MANAGER, loader);
            if (manager == null) {
                Logs.e("没找到 " + ROUTE_SEARCH_MANAGER + "，算路层目的地捕获不可用",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(manager, "calcRouteToNaviRoute", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    StringBuilder sb = new StringBuilder("calcRouteToNaviRoute 参数：");
                    for (int i = 0; i < param.args.length; i++) {
                        Object arg = param.args[i];
                        sb.append("\n  [").append(i).append("] ")
                                .append(arg == null ? "null" : arg.getClass().getName())
                                .append(" = ").append(arg);
                    }
                    Logs.i(sb.toString());

                    // 终点一般是第 3 个参数（起点、途经之后）。按「有真实地名」优先，
                    // 其次「有坐标」来挑，避免把起点当成目的地。
                    captureFromNodes(param.args, "calcRouteToNaviRoute");
                }
            });
            Logs.i("已挂钩 RouteSearchManager.calcRouteToNaviRoute：捕获算路终点");
        } catch (Throwable error) {
            Logs.e("hook RouteSearchManager 失败", error);
        }
    }

    /** 兜底：MapsActivity 自己处理导航意图时也记一份（外部跳转常走这里，不经过 startActivity）。 */
    private static void hookMapActivity(ClassLoader loader) {
        try {
            Class<?> activity = XposedHelpers.findClassIfExists(MAPS_ACTIVITY, loader);
            if (activity == null) return;
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    for (Object arg : param.args) {
                        if (!(arg instanceof Intent)) continue;
                        Uri data = ((Intent) arg).getData();
                        if (data == null) continue;
                        String uri = data.toString();
                        if (!uri.contains("navi")) continue;
                        captureUri(uri);
                    }
                }
            };
            XposedBridge.hookAllMethods(activity, "onNewIntent", hook);
            XposedBridge.hookAllMethods(activity, "onCreate", hook);
            Logs.i("已挂钩 MapsActivity：捕获外部导航意图");
        } catch (Throwable error) {
            Logs.e("hook MapsActivity 失败", error);
        }
    }

    /** 拿到 Context 后注册取证/回放广播。 */
    static void attach(final Context context) {
        if (context == null) return;
        try {
            IntentFilter filter = new IntentFilter(ACTION_DUMP);
            filter.addAction(ACTION_REPLAY);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) return;
                    if (ACTION_REPLAY.equals(intent.getAction())) {
                        Logs.i("收到手动回放指令");
                        synchronized (LOCK) {
                            lastReplayAt = 0;
                        }
                        replay(HookConfig.appContext(), "手动触发");
                        return;
                    }
                    dumpAll(ctx);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            Logs.i("取证/回放广播已注册");
        } catch (Throwable error) {
            Logs.e("注册取证广播失败", error);
        }
    }

    // ---------------------------------------------------------------- 捕获

    /**
     * 驾车导航的唯一入口。签名有两族：
     * <pre>
     * launchNavigator(Activity, xm.d 起点, String 起点名, xm.d 终点, String 终点名, int, boolean, int)
     * launchNavigator(Activity, xm.j 起点, xm.j 终点, List 途经, int, boolean, int[, Bundle|boolean])
     * </pre>
     * 起点终点对象的字段名未知，这里按「字段名像坐标就取」的方式读，读不到就当没有。
     */
    private static void hookLaunchNavigator(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists(NAVI_MANAGER, loader);
            if (manager == null) {
                Logs.e("没找到 " + NAVI_MANAGER + "，驾车导航目的地无法捕获",
                        new IllegalStateException("class missing"));
                return;
            }
            XposedBridge.hookAllMethods(manager, "launchNavigator", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        captureLaunchNavigator(param.args);
                    } catch (Throwable error) {
                        Logs.e("解析 launchNavigator 参数失败", error);
                    }
                }
            });
            Logs.i("已挂钩 launchNavigator：捕获驾车导航目的地");
        } catch (Throwable error) {
            Logs.e("hook launchNavigator 失败", error);
        }
    }

    private static void captureLaunchNavigator(Object[] args) {
        if (args == null) return;
        StringBuilder sb = new StringBuilder("launchNavigator 参数：");
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            sb.append("\n  [").append(i).append("] ")
                    .append(arg == null ? "null" : arg.getClass().getName())
                    .append(" = ").append(arg);
        }
        Logs.i(sb.toString());
        captureFromNodes(args, "launchNavigator");
    }

    /**
     * 从一组参数里挑出目的地节点。
     *
     * <p>挑的规则（起点永远叫「我的位置」，目的地要么有真名要么只有坐标）：
     * <ol>
     *   <li>有真实地名的节点优先——名字比坐标更不容易挑错，回放时还能直接用来查；</li>
     *   <li>都没有名字时，取第一个带坐标的节点（参数顺序是起点在前、终点在后，
     *       所以从后往前扫，第一个带坐标的就是终点）。</li>
     * </ol>
     */
    private static void captureFromNodes(Object[] args, String source) {
        String name = null;
        double lat = 0;
        double lng = 0;
        double fallbackLat = 0;
        double fallbackLng = 0;
        for (int i = args.length - 1; i >= 0; i--) {
            Object arg = args[i];
            if (arg == null || arg instanceof String || arg instanceof Number
                    || arg instanceof Boolean || arg instanceof java.util.List
                    || arg instanceof Bundle || arg instanceof Context) {
                continue;
            }
            double[] point = readPoint(arg);
            String nodeName = readName(arg);
            if (nodeName != null) {
                name = nodeName;
                if (point != null) {
                    lat = point[0];
                    lng = point[1];
                }
                break;
            }
            if (point != null && fallbackLat == 0 && fallbackLng == 0) {
                fallbackLat = point[0];
                fallbackLng = point[1];
            }
        }
        if (name != null) {
            save(source, name, lat, lng, null);
        } else if (fallbackLat != 0) {
            save(source, null, fallbackLat, fallbackLng, null);
        }
    }

    /** App 内部跳导航页时会带一个 baidumap://map/navi... 的 Intent，骑行/步行走这条。 */
    private static void hookStartActivity(ClassLoader loader) {
        try {
            Class<?> activity = XposedHelpers.findClassIfExists("android.app.Activity", loader);
            if (activity == null) return;
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    for (Object arg : param.args) {
                        if (!(arg instanceof Intent)) continue;
                        Uri data = ((Intent) arg).getData();
                        if (data == null) continue;
                        String uri = data.toString();
                        if (!uri.contains("navi")) continue;
                        Logs.i("截到导航意图：" + uri);
                        captureUri(uri);
                    }
                }
            };
            XposedBridge.hookAllMethods(activity, "startActivity", hook);
            Logs.i("已挂钩 Activity.startActivity：捕获导航意图");
        } catch (Throwable error) {
            Logs.e("hook startActivity 失败", error);
        }
    }

    /**
     * 从 navi Uri 里取参数。百度 openapi 的 NaviApiModel 认这几个键（逆向 c10.a 确认）：
     * {@code location=lat,lng}、{@code query=地名}、{@code type=car|bus|walk|ride}。
     */
    private static void captureUri(String uri) {
        try {
            Uri parsed = Uri.parse(uri);
            String query = parsed.getQueryParameter("query");
            String location = parsed.getQueryParameter("location");
            if (location == null) location = parsed.getQueryParameter("destination");
            if (location == null) location = parsed.getQueryParameter("end");
            if (query == null) query = parsed.getQueryParameter("name");
            // destination 可能是 "name:西湖" 这种写法，拆出地名。
            if (location != null && location.contains("name:")) {
                if (query == null) query = location.substring(location.indexOf("name:") + 5);
                location = null;
            }
            double lat = 0;
            double lng = 0;
            if (location != null) {
                String[] parts = location.split(",");
                if (parts.length >= 2) {
                    lat = parse(parts[0]);
                    lng = parse(parts[1]);
                }
            }
            if (lat == 0 && lng == 0 && query == null) return;
            save("intent", query, lat, lng, uri);
        } catch (Throwable error) {
            Logs.e("解析导航意图失败：" + uri, error);
        }
    }

    // ---------------------------------------------------------------- 存储

    private static void save(String source, String name, double lat, double lng, String uri) {
        boolean hasPoint = isValid(lat, lng);
        boolean hasName = name != null && !name.isEmpty() && !"地图上的点".equals(name);
        if (!hasPoint && !hasName) {
            Logs.i("目的地没读到有效内容，跳过（" + source + "）");
            return;
        }
        synchronized (LOCK) {
            destSource = source;
            destName = name;
            destLat = lat;
            destLng = lng;
            destUri = uri;
            destTime = System.currentTimeMillis();
        }
        Logs.i(String.format(Locale.US, "目的地已记录（%s）：name=%s lat=%.6f lng=%.6f uri=%s",
                source, name, lat, lng, uri));
        publish(name, lat, lng);
    }

    /**
     * 把目的地发给投屏 App。
     *
     * <p>为什么必须发出去：CarWith 一连接，系统会把百度地图整个进程重启
     * （实测日志 {@code Start proc com.baidu.BaiduMap ... caller=com.miui.carlink}），
     * 内存里记的东西全没了，只剩下「连接之后」才知道要导航这件事——那时目的地已经丢了。
     * 所以一记下来就广播给 App，由 App 落盘、连上投屏后补导航指令。
     */
    private static void publish(String name, double lat, double lng) {
        Context context = HookConfig.appContext();
        if (context == null) return;
        if (lat == 0 && lng == 0 && (name == null || name.isEmpty())) return;
        try {
            Intent intent = new Intent(ACTION_DEST);
            intent.setPackage(APP_PACKAGE);
            intent.putExtra("name", name == null ? "" : name);
            intent.putExtra("lat", lat);
            intent.putExtra("lng", lng);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(intent);
            Logs.i("目的地已广播给投屏 App");
        } catch (Throwable error) {
            Logs.e("广播目的地失败", error);
        }
    }

    /** 有没有已经记下的目的地。 */
    static boolean hasDest() {
        return destTime > 0 && (isValid(destLat, destLng)
                || (destName != null && !destName.isEmpty()));
    }

    static String destUri() {
        return destUri;
    }

    // ---------------------------------------------------------------- 回放

    /**
     * 把记下的目的地重新发一条导航指令。
     *
     * <p>这条指令百度地图自己会认（{@code NaviApiModel} 读 {@code location}/{@code query}），
     * 连上车机时它会转给 CarWith，车机就从巡航切进导航——等于把手机上的这次导航「重放」一遍。
     */
    static void replay(Context context, String reason) {
        if (context == null) return;
        if (!hasDest()) {
            Logs.i("没有记住的目的地，跳过导航回放（" + reason + "）");
            return;
        }
        String uri = buildNaviUri();
        if (uri == null) {
            Logs.i("目的地数据不完整，跳过导航回放（" + reason + "）");
            return;
        }
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (now - lastReplayAt < 15000) {
                Logs.i("刚回放过，跳过（" + reason + "）");
                return;
            }
            lastReplayAt = now;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            Logs.i("已在车机上重放导航（" + reason + "）：" + uri);
        } catch (Throwable error) {
            Logs.e("重放导航失败：" + uri, error);
        }
    }

    /** 组装导航 Uri：有坐标用坐标，只有名字就用名字查。 */
    private static String buildNaviUri() {
        if (isValid(destLat, destLng)) {
            return String.format(Locale.US,
                    "baidumap://map/navi?location=%.6f,%.6f&coord_type=gcj02&src=android.carwithin",
                    destLat, destLng);
        }
        if (destName != null && !destName.isEmpty()) {
            return "baidumap://map/navi?query=" + Uri.encode(destName)
                    + "&coord_type=gcj02&src=android.carwithin";
        }
        return null;
    }

    /** CarLife 连上时调一次（现在只做记录，不再自己发指令）。 */
    static void onCarLifeConnected() {
        // 这条老路子已经废掉：原先是在百度地图进程里等 9 秒自己 startActivity 一条 navi Uri。
        // 两个毛病：
        //  1. 那属于「第三方想开地图」，会被 CarWith 的 HomeActivity 拦掉（系统日志 result code=102）；
        //  2. 更要命的是万一它真发出去了，投屏 App 18 秒那条补发就变成第二条指令，
        //     会把刚起来的导航又退掉（实测第二条 navi 会触发 goBack 回巡航）。
        // 现在统一由 App 走 ACTION_RESUME_NAV → CarNaviBridge 从 CarWith 进程里发起。
        Logs.i("CarLife 已连接（接续导航交给投屏 App 的补发流程，模块不再自己发）");
    }

    // ---------------------------------------------------------------- 取证

    private static void dumpAll(Context context) {
        Logs.i("====== 目的地取证开始 ======");
        Logs.i(String.format(Locale.US, "内存记录：source=%s name=%s lat=%.6f lng=%.6f time=%d",
                destSource, destName, destLat, destLng, destTime));
        dumpRoutePlanModel(context.getClassLoader());
        dumpNaviManager(context.getClassLoader());
        Logs.i("====== 目的地取证结束 ======");
    }

    /** 路线规划模型：{@code bt0.c.b().c("RoutePlanModel")}，终点在 {@code l()}。 */
    private static void dumpRoutePlanModel(ClassLoader loader) {
        try {
            Class<?> holder = XposedHelpers.findClassIfExists(ROUTE_PLAN_MODEL, loader);
            if (holder == null) {
                Logs.i("RoutePlanModel 持有类 " + ROUTE_PLAN_MODEL + " 找不到");
                return;
            }
            Object instance = XposedHelpers.callStaticMethod(holder, "b");
            Object model = XposedHelpers.callMethod(instance, "c", "RoutePlanModel");
            if (model == null) {
                Logs.i("RoutePlanModel = null（当前没有算路结果）");
                return;
            }
            dumpFields("RoutePlanModel", model);
            Object end = XposedHelpers.callMethod(model, "l");
            if (end != null) {
                dumpFields("  终点节点", end);
            }
        } catch (Throwable error) {
            Logs.e("dump RoutePlanModel 失败", error);
        }
    }

    private static void dumpNaviManager(ClassLoader loader) {
        try {
            Class<?> manager = XposedHelpers.findClassIfExists(NAVI_MANAGER, loader);
            if (manager == null) return;
            Object instance = XposedHelpers.callStaticMethod(manager, "getInstance");
            Logs.i("导航中=" + XposedHelpers.callMethod(instance, "isProNaviBegin")
                    + " 巡航中=" + XposedHelpers.callMethod(instance, "isCruiseBegin"));
            Logs.i("终点 UID=" + XposedHelpers.callMethod(instance, "getRoutePlanEndNodeUid"));
            Object info = XposedHelpers.callMethod(instance, "getRoutePlanStatusInfo");
            if (info instanceof Bundle) {
                StringBuilder sb = new StringBuilder("routePlanStatusInfo：");
                for (String key : ((Bundle) info).keySet()) {
                    sb.append(" | ").append(key).append("=").append(((Bundle) info).get(key));
                }
                Logs.i(sb.toString());
            }
        } catch (Throwable error) {
            Logs.e("dump BaiduNaviManager 失败", error);
        }
    }

    private static void dumpFields(String label, Object bean) {
        StringBuilder sb = new StringBuilder(label).append("（").append(bean.getClass().getName()).append("）");
        Class<?> type = bean.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    Object value = field.get(bean);
                    if (value == null) continue;
                    if (value instanceof java.util.List || value instanceof java.util.Map) continue;
                    String text = String.valueOf(value);
                    if (text.length() > 120) text = text.substring(0, 120) + "…";
                    sb.append("\n    .").append(field.getName()).append(" = ").append(text);
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
        Logs.i(sb.toString());
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 从坐标对象里读经纬度。
     *
     * <p>百度这边字段名被 Titan 混淆成了 a/b/c/d/e 这种单字母，按名字找不可靠；
     * 但 {@code toString()} 是稳定的：「{@code mName=地图上的点, geopoint=GeoPoint(12015999,3030999)}」。
     * 所以先解析 toString 里的 {@code GeoPoint(经度×1e5, 纬度×1e5)}，
     * 解析不到再退回到按字段名找。
     */
    private static double[] readPoint(Object point) {
        double[] parsed = parseGeoPoint(String.valueOf(point));
        if (parsed != null) return parsed;
        for (String getter : new String[]{"getGeoPoint", "getPoint", "getGeoPointStr"}) {
            try {
                Object child = XposedHelpers.callMethod(point, getter);
                if (child == null) continue;
                double[] nested = parseGeoPoint(String.valueOf(child));
                if (nested != null) return nested;
                double[] direct = readDirect(child);
                if (direct != null) return direct;
            } catch (Throwable ignored) {
            }
        }
        double[] direct = readDirect(point);
        if (direct != null) return direct;
        // 坐标藏在子对象里：按名字找一层（geopoint / point / node …）。
        Class<?> type = point.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                String name = field.getName().toLowerCase(Locale.US);
                boolean looksLikePoint = name.contains("geo") || name.equals("point")
                        || name.equals("mpoint") || name.equals("node") || name.equals("mnode")
                        || name.endsWith("endnode") || name.endsWith("endpoint");
                if (!looksLikePoint) continue;
                try {
                    field.setAccessible(true);
                    Object child = field.get(point);
                    if (child == null || child instanceof String) continue;
                    double[] nested = parseGeoPoint(String.valueOf(child));
                    if (nested != null) return nested;
                    double[] inner = readDirect(child);
                    if (inner != null) return inner;
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    /** 解析 {@code GeoPoint(12015999,3030999)}：x 是经度、y 是纬度，单位 1e-5 度。 */
    private static double[] parseGeoPoint(String text) {
        if (text == null) return null;
        int at = text.indexOf("GeoPoint(");
        if (at < 0) return null;
        int end = text.indexOf(')', at);
        if (end < 0) return null;
        String inside = text.substring(at + 9, end);
        String[] parts = inside.split(",");
        if (parts.length < 2) return null;
        double lng = normalizeLng(parse(parts[0].trim()));
        double lat = normalizeLat(parse(parts[1].trim()));
        if (!isValid(lat, lng)) return null;
        return new double[]{lat, lng};
    }

    /** 直接在对象自己的字段里找经纬度，支持 lat/lng、latitude/longitude、x/y 三套命名。 */
    private static double[] readDirect(Object bean) {
        double lat = Double.NaN;
        double lng = Double.NaN;
        double x = Double.NaN;
        double y = Double.NaN;
        Class<?> type = bean.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                String name = field.getName().toLowerCase(Locale.US);
                boolean isLat = name.equals("lat") || name.equals("mlat") || name.contains("latitude");
                boolean isLng = name.equals("lng") || name.equals("lon") || name.equals("mlng")
                        || name.equals("mlon") || name.contains("longitude");
                boolean isX = name.equals("x");
                boolean isY = name.equals("y");
                if (!isLat && !isLng && !isX && !isY) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(bean);
                    if (!(value instanceof Number)) continue;
                    double raw = ((Number) value).doubleValue();
                    if (raw == 0) continue;
                    if (isLat) lat = raw;
                    else if (isLng) lng = raw;
                    else if (isX) x = raw;
                    else y = raw;
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
        if (!Double.isNaN(lat) && !Double.isNaN(lng)) {
            return new double[]{normalizeLat(lat), normalizeLng(lng)};
        }
        // GeoPoint(x=经度, y=纬度)，单位 1e-5 度。
        if (!Double.isNaN(x) && !Double.isNaN(y)) {
            return new double[]{normalizeLat(y), normalizeLng(x)};
        }
        return null;
    }

    private static double normalizeLat(double value) {
        return Math.abs(value) > 180 ? value / 100000d : value;
    }

    private static double normalizeLng(double value) {
        return Math.abs(value) > 180 ? value / 100000d : value;
    }

    private static boolean isValid(double lat, double lng) {
        return lat != 0 && lng != 0 && Math.abs(lat) <= 90 && Math.abs(lng) <= 180;
    }

    private static String readName(Object point) {
        // 同样走 toString：「mName=地图上的点, geopoint=...」，名字在前。
        String text = String.valueOf(point);
        int at = text.indexOf("mName=");
        if (at >= 0) {
            int end = text.indexOf(',', at);
            String name = end > at ? text.substring(at + 6, end) : text.substring(at + 6);
            name = name.trim();
            // 「我的位置」「地图上的点」是起点/纯坐标的占位名，不算真实目的地。
            if (!name.isEmpty() && !"我的位置".equals(name) && !"地图上的点".equals(name)) {
                return name;
            }
        }
        Class<?> type = point.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                String name = field.getName().toLowerCase(Locale.US);
                if (!name.contains("name") && !name.contains("title")) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(point);
                    if (value instanceof String && !((String) value).isEmpty()) {
                        return (String) value;
                    }
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    private static double parse(String text) {
        try {
            return Double.parseDouble(text.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
