package com.xmz28.carwithin.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 把投屏 App 的「投送音频」开关，真正接到 CarWith 自己的音频通道上。
 *
 * <p>为什么必须在这里改，而不是在 App 里「不放」：CarWith 一开投屏就用自己的
 * {@code AudioPolicy}（{@code createAudioRecordSink}，loopback）把手机所有媒体声音抓进
 * remote-submix，再走 CarLife 的 MEDIA 通道送来。被抓住的声音在手机上已经是静音的
 * （这就是“两边都没声”的来源）。所以“关掉投送音频、声音回到手机”这件事，
 * 只有让 CarWith 自己别去抓才做得到。
 *
 * <p>CarWith 在 {@code audio_video_connect_setting} 这个 SharedPreferences 里留了两个开关：
 * <ul>
 *   <li>{@code close_carwith_audio_channel}：走「车机蓝牙」通道时用——CarWith 不再从
 *       CarLife 通道抓媒体声音，改由系统按正常路由（蓝牙 / 外放）播放。
 *       反编译 {@code com.carwith.audio.g.W()} 看到：它为 true 时整段 BT 音频路由才生效；
 *       {@code l1.d.M()}（startRecord）为 true 时直接 return，一个录音器都不建。</li>
 *   <li>{@code close_audio_diversion}：只影响媒体/TTS/VR 这几路是否单独再抓一遍
 *       （“音频融合”那一档），不改变“声音是否还留在手机上”。</li>
 * </ul>
 *
 * <p>这两个键在读的时候才取（{@code w2.a.j()} / {@code w2.a.i()} 每次都读 SP），所以本模块
 * 只要把值写进 CarWith 自己的 SP，就能让它的下一次「开音频通道」按新值走。写完再重启一次
 * 投屏最稳（录音器是会话开始时建的）。
 */
final class AudioChannelHooks {

    /** App → 模块：把 CarWith 音频通道打开或关掉。extra：native=true 表示声音留在手机。 */
    static final String ACTION_AUDIO_NATIVE = "com.xmz28.carwithin.action.AUDIO_NATIVE";

    private static final String PREFS = "audio_video_connect_setting";
    private static final String KEY_CLOSE_CHANNEL = "close_carwith_audio_channel";
    private static final String KEY_CLOSE_DIVERSION = "close_audio_diversion";

    private static final List<Context> registered = new ArrayList<>();
    private static volatile long lastReport;

    private AudioChannelHooks() {
    }

    /** CarWith 的 Application 起来后注册接收器（重复调用安全）。 */
    static void attach(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        synchronized (registered) {
            for (Context known : registered) {
                if (known == app) return;
            }
            registered.add(app);
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_AUDIO_NATIVE);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null) return;
                    boolean keepLocal = intent.getBooleanExtra("native", true);
                    apply(ctx, keepLocal);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            Logs.i("音频通道开关接收器已注册，当前 " + describe(app));
        } catch (Throwable error) {
            Logs.e("注册音频通道开关失败", error);
        }
    }

    /** 写 CarWith 自己的 SP：native=true → 关掉音频通道，让声音留在手机。 */
    private static void apply(Context context, boolean soundStaysOnPhone) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean ok = prefs.edit()
                    .putBoolean(KEY_CLOSE_CHANNEL, soundStaysOnPhone)
                    .putBoolean(KEY_CLOSE_DIVERSION, false)
                    .commit();
            Logs.i(soundStaysOnPhone
                    ? "投送音频关：已让 CarWith 停掉自己的音频通道（声音回到手机原生输出）"
                    : "投送音频开：CarWith 音频通道恢复（媒体声音重新由 CarLife 送去车机）");
            if (!ok) Logs.i("写 " + PREFS + " 失败，CarWith 可能不会立刻按新值走");
        } catch (Throwable error) {
            Logs.e("写 CarWith 音频开关失败", error);
        }
    }

    /** 日志里带上真实的 SP 值，免得“以为改了其实没改”。 */
    private static String describe(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return KEY_CLOSE_CHANNEL + "=" + prefs.getBoolean(KEY_CLOSE_CHANNEL, false)
                    + "，" + KEY_CLOSE_DIVERSION + "=" + prefs.getBoolean(KEY_CLOSE_DIVERSION, false);
        } catch (Throwable error) {
            return "读不到（" + error + "）";
        }
    }

    /** 诊断用：CarWith 每次问“通道关没关”都把答案记一行（2 秒限流）。 */
    static void install(ClassLoader loader) {
        hookReader(loader, "w2.a", "j", KEY_CLOSE_CHANNEL);
        hookReader(loader, "w2.a", "i", KEY_CLOSE_DIVERSION);
    }

    private static void hookReader(ClassLoader loader, String className, String method, String key) {
        try {
            Class<?> type = XposedHelpers.findClassIfExists(className, loader);
            if (type == null) {
                Logs.i("没找到 " + className + "，" + key + " 的读取日志跳过");
                return;
            }
            XposedBridge.hookAllMethods(type, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    long now = System.currentTimeMillis();
                    if (now - lastReport < 2000) return;
                    lastReport = now;
                    Logs.i("CarWith 读 " + key + " → " + param.getResult());
                }
            });
        } catch (Throwable error) {
            Logs.e("hook " + className + "." + method + " 失败", error);
        }
    }
}
