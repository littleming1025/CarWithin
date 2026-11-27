package com.example.carwithin

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Full-screen key listener used during AE4i handlebar capture.
 *
 * The capture page inside MainActivity only sees keys while that window has focus. The ZEEHO
 * cluster is paired as a Bluetooth HID keyboard (see the input-device inventory: `ZEEHO-039419`,
 * sources 0x101), so its keys go to whatever window is focused — often the CarWith projection
 * window instead of ours. This activity holds the foreground, keeps the screen on, consumes every
 * key, and reports a live counter, which makes "keys never arrive" impossible to confuse with
 * "keys arrived while the wrong page was open".
 */
class KeyCaptureActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var recent: TextView
    private lateinit var keyList: LinearLayout
    private val refresher = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        handler.post(refresher)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresher)
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101014"))
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "按键监听（全屏）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        })
        root.addView(TextView(this).apply {
            text = "这一页会一直占住前台并阻止息屏，车把按键会先送到这里。按完各键后返回上一页导出即可。"
            setTextColor(Color.parseColor("#9AA0A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(12))
        })
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#7FD1FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        root.addView(status)
        recent = TextView(this).apply {
            setTextColor(Color.parseColor("#C7CBD1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(10))
        }
        root.addView(recent)

        val exit = Button(this).apply {
            text = "退出全屏监听"
            setOnClickListener { finish() }
        }
        root.addView(exit)

        root.addView(TextView(this).apply {
            text = "选择当前要采集的按键（点一下再按车上对应的键）"
            setTextColor(Color.parseColor("#9AA0A6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(12), 0, dp(4))
        })

        keyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this)
        scroll.addView(keyList)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun render() {
        val capture = ZeehoKeyCapture.state.value
        status.text = "应用窗口 ${capture.activityKeys} 次 · 无障碍 ${capture.accessibilityKeys} 次\n" +
            "当前按键：${capture.armedKey.ifEmpty { "未选择" }} · 已采 ${capture.samples.size} 帧"
        recent.text = if (capture.recentKeys.isEmpty()) "还没有收到任何按键" else
            "最近：" + capture.recentKeys.take(4).joinToString("\n") { "· " + it.substringAfter(' ') }
        if (keyList.childCount == 0) {
            ZeehoKeyCapture.KEYS.forEach { key ->
                keyList.addView(Button(this).apply {
                    text = key
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setOnClickListener {
                        ProjectionService.instance?.armCapture(key)
                        render()
                    }
                })
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val service = ProjectionService.instance
        if (service != null) service.onSystemKey(event, viaAccessibility = false)
        else ZeehoKeyCapture.noteKey(event, viaAccessibility = false)
        // Swallow everything: BACK must not close this page or stop the projection.
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val service = ProjectionService.instance
        if (service != null) service.onSystemMotion(event) else ZeehoKeyCapture.recordMotion(event)
        return true
    }
}
