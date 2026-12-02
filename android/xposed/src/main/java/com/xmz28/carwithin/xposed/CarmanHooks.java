package com.xmz28.carwithin.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * CarWith 车机端（com.miui.carlink）的钩子。
 *
 * 目标不是改界面文字，而是把「两轮车型」这条路上卡住的几道判定放开：
 *  - BMapBridge.getAuthKeyResult / getAuthMiniResult：地图 SDK 的授权结果；
 *  - BMapBridge.setVehicleType / getVehicleType：车机端持有的车型；
 *  - ClientVerify.checkHUID / setCarUUID：仪表 HUID 校验（原来拿不到就判 -1）；
 *  - 骑行路线被拒时错误码是 ERROR_BIKE_NO_UUID / ERROR_BIKE_AUTH，这里把前两道闸放开。
 */
final class CarmanHooks {

    private static final String BRIDGE = "net.easyconn.carman.bridge.BMapBridge";
    private static final String VERIFY = "net.easyconn.carman.utils.ClientVerify";

    static void install(ClassLoader loader) {
        hookBridge(loader);
        hookVerify(loader);
    }

    private static void hookBridge(ClassLoader loader) {
        Class<?> bridge = XposedHelpers.findClassIfExists(BRIDGE, loader);
        if (bridge == null) {
            Logs.e("没找到 " + BRIDGE, new IllegalStateException("class missing"));
            return;
        }

        XposedBridge.hookAllMethods(bridge, "setVehicleType", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("setVehicleType(" + name(param.args) + ") 调用方 " + caller());
            }
        });

        XposedBridge.hookAllMethods(bridge, "getVehicleType", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Logs.i("getVehicleType -> " + name(new Object[]{param.getResult()}));
            }
        });

        // 授权结果：false 时骑行/摩托会被判 ERROR_BIKE_AUTH，这里直接放行。
        forceTrue(bridge, "getAuthKeyResult");
        forceTrue(bridge, "getAuthMiniResult");

        XposedBridge.hookAllMethods(bridge, "planRoute", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("planRoute 开始，车型=" + vehicleName(bridge) + "，参数=" + param.args.length);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Logs.i("planRoute 结束，异常=" + param.getThrowable());
            }
        });

        XposedBridge.hookAllMethods(bridge, "initialize", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Logs.i("BMapBridge.initialize 完成，enableBMap=" + call(bridge, "enableBMap")
                        + "，authKey=" + call(bridge, "getAuthKeyResult")
                        + "，authMini=" + call(bridge, "getAuthMiniResult"));
            }
        });

        XposedBridge.hookAllMethods(bridge, "loadMiniAuth", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                StringBuilder sb = new StringBuilder("loadMiniAuth(");
                for (Object arg : param.args) {
                    sb.append(arg instanceof String ? brief((String) arg) : String.valueOf(arg)).append(", ");
                }
                Logs.i(sb.append(")").toString());
            }
        });
    }

    private static void hookVerify(ClassLoader loader) {
        Class<?> verify = XposedHelpers.findClassIfExists(VERIFY, loader);
        if (verify == null) {
            Logs.e("没找到 " + VERIFY, new IllegalStateException("class missing"));
            return;
        }
        // checkHUID(Context, phoneHuid, phoneName, carName) 返回 1 = 同意，-1 = 拒绝
        XposedBridge.hookAllMethods(verify, "checkHUID", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Logs.i("checkHUID 原始结果=" + param.getResult()
                        + "，参数=" + java.util.Arrays.toString(param.args) + "（强制改为 1）");
                param.setResult(1);
            }
        });
        XposedBridge.hookAllMethods(verify, "setCarUUID", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("setCarUUID(" + java.util.Arrays.toString(param.args) + ")");
            }
        });
        XposedBridge.hookAllMethods(verify, "saveHUID", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Logs.i("saveHUID(" + java.util.Arrays.toString(param.args) + ")");
            }
        });
    }

    private static void forceTrue(Class<?> clazz, String method) {
        XposedBridge.hookAllMethods(clazz, method, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object origin = param.getResult();
                param.setResult(Boolean.TRUE);
                Logs.i(method + " 原始=" + origin + "（改为 true）");
            }
        });
    }

    private static Object call(Class<?> clazz, String method) {
        Object instance = instanceOf(clazz);
        if (instance == null) return "null";
        try {
            Method m = clazz.getDeclaredMethod(method);
            m.setAccessible(true);
            return m.invoke(instance);
        } catch (Throwable error) {
            return "err:" + error.getClass().getSimpleName();
        }
    }

    /** BMapBridge 是单例，字段名混淆成了 a，直接按类型找静态字段更稳。 */
    private static Object instanceOf(Class<?> clazz) {
        for (java.lang.reflect.Field field : clazz.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (!clazz.equals(field.getType())) continue;
            try {
                field.setAccessible(true);
                return field.get(null);
            } catch (Throwable ignored) {
            }
        }
        try {
            Method get = clazz.getDeclaredMethod("get");
            get.setAccessible(true);
            return get.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String vehicleName(Class<?> bridge) {
        Object instance = instanceOf(bridge);
        if (instance == null) return "未知";
        try {
            Method m = bridge.getDeclaredMethod("getVehicleType");
            m.setAccessible(true);
            Object value = m.invoke(instance);
            return name(new Object[]{value});
        } catch (Throwable error) {
            return "err:" + error.getClass().getSimpleName();
        }
    }

    private static String name(Object[] args) {
        if (args == null || args.length == 0) return "null";
        StringBuilder sb = new StringBuilder();
        for (Object arg : args) {
            if (sb.length() > 0) sb.append(", ");
            if (arg == null) {
                sb.append("null");
            } else if (arg instanceof Enum) {
                sb.append(((Enum<?>) arg).name());
            } else if (arg instanceof String) {
                sb.append(brief((String) arg));
            } else {
                sb.append(arg.getClass().getSimpleName());
            }
        }
        return sb.toString();
    }

    private static String brief(String text) {
        if (text == null) return "null";
        return text.length() <= 48 ? text : text.substring(0, 48) + "…";
    }

    private static String caller() {
        StackTraceElement[] stack = new Throwable().getStackTrace();
        for (StackTraceElement element : stack) {
            String cls = element.getClassName();
            if (cls.startsWith("net.easyconn.carman.") && !cls.endsWith("CarmanHooks")) {
                return cls.substring(cls.lastIndexOf('.') + 1) + "#" + element.getMethodName()
                        + ":" + element.getLineNumber();
            }
        }
        return "?";
    }
}
