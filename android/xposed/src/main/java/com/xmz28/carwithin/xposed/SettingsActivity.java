package com.xmz28.carwithin.xposed;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 模块自己的设置界面。
 *
 * LSPosed 管理器里点开本模块就能进这个页面；也可以从桌面图标打开。开关写进模块的
 * SharedPreferences（{@code xposedsharedprefs} 已打开，被 hook 的进程可读），
 * 保存后立刻给在跑的 CarWith / 百度地图发一条广播，不用重启手机。
 */
public class SettingsActivity extends Activity {

    private static final String CARWITH = "com.miui.carlink";
    private static final String BAIDU = "com.baidu.BaiduMap";

    private SharedPreferences prefs;
    private final List<RadioButton> modeButtons = new ArrayList<>();
    private Switch rideSwitch;
    private boolean binding;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // 自带标题栏会和下面的大标题重复，去掉它。
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        prefs = getSharedPreferences(HookConfig.PREFS, MODE_PRIVATE);
        setContentView(buildContent());
        bindValues();
    }

    // ---------------------------------------------------------------- 界面

    private View buildContent() {
        int textColor = color(android.R.attr.textColorPrimary, Color.BLACK);
        int muted = color(android.R.attr.textColorSecondary, Color.GRAY);
        int card = color(android.R.attr.colorBackground, Color.WHITE);
        int accent = color(android.R.attr.colorAccent, Color.parseColor("#3F51B5"));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(card);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(20);
        root.setPadding(pad, dp(24), pad, dp(32));
        // 状态栏、挖孔、底部手势条都避开；导航胶囊也算在 systemBars 里。
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            root.setPadding(pad, top + dp(16), pad, bottom + dp(24));
            return insets;
        });
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(title("CarWithin 骑行模块", 24, textColor, true));
        TextView lead = body("车机屏（或仪表）那张地图卡走哪条路，以及导航是不是强制骑行。"
                + "改完立即生效；如果当时没在投屏，下次开始投屏时按新设置执行。", 14, muted);
        lead.setPadding(0, dp(8), 0, dp(20));
        root.addView(lead);

        // —— 地图卡模式 ——
        LinearLayout modeCard = card(card, accent);
        modeCard.addView(section("车机端地图卡", 16, textColor));
        TextView modeHint = body("手机上开始导航后，车机屏那张卡显示什么。", 13, muted);
        modeHint.setPadding(0, dp(6), 0, dp(10));
        modeCard.addView(modeHint);

        modeCard.addView(option(HookConfig.MODE_MIRROR, "手机版地图卡",
                "车机卡跑百度地图手机版（有搜索、首页、我的），并放行它在车机屏被 CarWith 吞掉的页面跳转。"
                        + "注意：这张卡是独立实例，手机上开始导航不会自动同步过来，要在车机上自己选终点。", textColor, muted, accent));
        modeCard.addView(option(HookConfig.MODE_NATIVE, "车机端原生导航（推荐）",
                "让 CarWith 用百度地图的车机模式：手机上开始骑行导航，车机会自己调起 HiCar 导航卡"
                        + "（左侧车机版地图 + 右侧 CarWith 导航卡），实测能显示骑行路线。", textColor, muted, accent));
        modeCard.addView(option(HookConfig.MODE_OFF, "不干预",
                "两套 hook 都不装，完全交给 CarWith 自己处理。", textColor, muted, accent));
        root.addView(modeCard);

        // —— 导航方式 ——
        LinearLayout naviCard = card(card, accent);
        naviCard.addView(section("导航方式", 16, textColor));
        LinearLayout rideRow = new LinearLayout(this);
        rideRow.setOrientation(LinearLayout.HORIZONTAL);
        rideRow.setGravity(Gravity.CENTER_VERTICAL);
        rideRow.setPadding(0, dp(10), 0, dp(2));
        LinearLayout rideText = new LinearLayout(this);
        rideText.setOrientation(LinearLayout.VERTICAL);
        rideText.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rideText.addView(body("强制骑行导航", 15, textColor));
        rideText.addView(body("车机端发起的路线和导航都改成骑行", 13, muted));
        rideRow.addView(rideText);
        rideSwitch = new Switch(this);
        rideRow.addView(rideSwitch);
        naviCard.addView(rideRow);
        root.addView(naviCard);

        // —— 说明 ——
        LinearLayout helpCard = card(card, accent);
        helpCard.addView(section("生效范围", 15, textColor));
        helpCard.addView(body("本页只改模块的开关，权限仍归 LSPosed：需要在 LSPosed 里启用本模块，"
                + "作用域勾上「CarWith」「百度 CarLife」「百度地图」。作用域改动后要重启一次手机；"
                + "只改这里的开关不用重启，但车机卡已经起来的话，重新连一次投屏最稳。", 13, muted));
        LinearLayout.LayoutParams helpParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        helpParams.topMargin = dp(12);
        root.addView(helpCard, helpParams);

        TextView foot = body("模块版本 0.2 · 不需要 root", 12, muted);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(20), 0, 0);
        root.addView(foot);

        return scroll;
    }

    /** 一个选项：单选按钮 + 说明。整块可点，自己维护互斥。 */
    private View option(String mode, String title, String desc, int textColor,
                        int muted, int accent) {
        RadioButton button = new RadioButton(this);
        button.setTag(mode);
        button.setText(title);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(textColor);
        button.setButtonTintList(android.content.res.ColorStateList.valueOf(accent));
        button.setPadding(0, dp(8), 0, 0);
        modeButtons.add(button);

        TextView sub = body(desc, 12, muted);
        sub.setPadding(dp(30), 0, 0, dp(8));

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(0, 0, 0, dp(4));
        wrapper.addView(button);
        wrapper.addView(sub);
        wrapper.setOnClickListener(v -> select(mode));
        button.setOnClickListener(v -> select(mode));
        return wrapper;
    }

    private void select(String mode) {
        if (binding) return;
        for (RadioButton button : modeButtons) {
            button.setChecked(mode.equals(String.valueOf(button.getTag())));
        }
        save(mode, null);
    }

    // ---------------------------------------------------------------- 数据

    private void bindValues() {
        binding = true;
        String mode = HookConfig.readMode(prefs);
        for (RadioButton button : modeButtons) {
            button.setChecked(mode.equals(String.valueOf(button.getTag())));
        }
        rideSwitch.setChecked(prefs.getBoolean(HookConfig.KEY_FORCE_RIDE, true));
        binding = false;
        rideSwitch.setOnCheckedChangeListener((v, checked) -> save(null, checked));
    }

    private void save(String mode, Boolean ride) {
        SharedPreferences.Editor editor = prefs.edit();
        if (mode != null) editor.putString(HookConfig.KEY_MAP_MODE, mode);
        if (ride != null) editor.putBoolean(HookConfig.KEY_FORCE_RIDE, ride);
        editor.apply();

        String nowMode = mode != null ? mode : HookConfig.readMode(prefs);
        boolean nowRide = ride != null ? ride : prefs.getBoolean(HookConfig.KEY_FORCE_RIDE, true);
        broadcast(nowMode, nowRide);
        Toast.makeText(this, "已保存：" + label(nowMode)
                + (nowRide ? " · 强制骑行" : ""), Toast.LENGTH_SHORT).show();
    }

    private void broadcast(String mode, boolean ride) {
        Intent intent = new Intent(HookConfig.ACTION_CONFIG);
        intent.putExtra(HookConfig.KEY_MAP_MODE, mode);
        intent.putExtra(HookConfig.KEY_FORCE_RIDE, ride);
        for (String pkg : new String[]{CARWITH, BAIDU}) {
            try {
                Intent copy = new Intent(intent);
                copy.setPackage(pkg);
                sendBroadcast(copy);
            } catch (Throwable ignored) {
            }
        }
    }

    private String label(String mode) {
        if (HookConfig.MODE_NATIVE.equals(mode)) return "车机端原生导航";
        if (HookConfig.MODE_OFF.equals(mode)) return "不干预";
        return "手机版地图卡";
    }

    // ---------------------------------------------------------------- 小工具

    private TextView title(String text, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private TextView section(String text, int sp, int color) {
        TextView view = title(text, sp, color, true);
        view.setPadding(0, 0, 0, dp(4));
        return view;
    }

    private TextView body(String text, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        view.setLineSpacing(dp(3), 1f);
        return view;
    }

    private LinearLayout card(int background, int accent) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        layout.setPadding(pad, pad, pad, pad);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(mix(background, accent, 0.06f));
        shape.setCornerRadius(dp(14));
        shape.setStroke(dp(1), mix(background, accent, 0.18f));
        layout.setBackground(shape);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(12);
        layout.setLayoutParams(params);
        return layout;
    }

    private int color(int attr, int fallback) {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(attr, value, true)) {
            if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return value.data;
            }
            if (value.resourceId != 0) {
                try {
                    return getResources().getColor(value.resourceId, getTheme());
                } catch (Throwable ignored) {
                }
            }
        }
        return fallback;
    }

    private int mix(int base, int accent, float ratio) {
        int r = Math.round(Color.red(base) * (1 - ratio) + Color.red(accent) * ratio);
        int g = Math.round(Color.green(base) * (1 - ratio) + Color.green(accent) * ratio);
        int b = Math.round(Color.blue(base) * (1 - ratio) + Color.blue(accent) * ratio);
        return Color.rgb(clamp(r), clamp(g), clamp(b));
    }

    private int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
