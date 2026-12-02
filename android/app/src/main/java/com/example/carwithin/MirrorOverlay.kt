package com.example.carwithin

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * CarLife 画面的悬浮窗（叠在其他应用上面那种，不是应用内的小卡片）。
 *
 * <h3>触控怎么分给两边</h3>
 * 原则：**画面区的每一下都属于车机**，窗口自己的操作全部挪到画面外面去。
 *
 * <ul>
 *   <li><b>画面区 · 单指</b> → 原样转给车机（点、滑、长按都是车机自己的，跟直接摸车机屏一样）；</li>
 *   <li><b>画面区 · 双指</b> → 等比缩放 + 挪动悬浮窗。CarLife 协议本身只有单指
 *       （{@code MSG_TOUCH_DOWN/UP/MOVE} 帧里没有 pointerId），车机本来就收不到第二根手指，
 *       所以抢过来不会让它少收到任何东西（真在单指拖动时按上第二根，会先补一个 UP 让它收手）；</li>
 *   <li><b>把手条左侧的四向箭头</b> → <b>只有按住它拖，才移动窗口</b>。
 *       把手条其余位置不响应拖动，所以想拖动不会误碰成车机的滑动；</li>
 *   <li><b>把手条按钮</b> → − / + 等比缩放、⛶ 进全屏横屏、✕ 关掉悬浮窗。
 *       全屏用系统返回手势退回小窗（全屏页里返回 = 回到主页并把悬浮窗浮回来）。</li>
 * </ul>
 *
 * <p>之前试过「双击把手条进全屏」，但双击在车机地图上是放大手势，两边抢同一个动作迟早出事；
 * 现在全屏只认 ⛶ 按钮，画面区一个手势都不抢。
 */
internal class MirrorOverlay(
    private val service: ProjectionService,
    private val context: Context,
) {

    companion object {
        const val MIN_SCALE = 0.35f
        /**
         * 上限卡在 1.2：默认宽度是屏幕的 82%，再大就顶到屏幕边，
         * 把手条最右边的 ✕ 会被推出屏幕点不到。要满屏用 ⛶ 进全屏横屏。
         */
        const val MAX_SCALE = 1.20f
        /** 悬浮窗默认占屏幕宽度的比例（跟主页那张预览卡差不多大）。 */
        private const val BASE_WIDTH_RATIO = 0.82f
        private const val BAR_DP = 38
        private const val PAD_DP = 6
        /** 四向箭头把手的触摸宽度（画得小一点、点得宽一点）。 */
        private const val MOVE_HANDLE_DP = 44
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        // NOT_FOCUSABLE 同时意味着 NOT_TOUCH_MODAL：窗口外的触摸照旧落到下面的应用，
        // 也不会把输入法顶起来抢焦点。
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val root: FrameLayout
    private val bar: LinearLayout
    private val video: SurfaceView
    private val scaleText: TextView

    private var surface: Surface? = null
    private var attached = false
    private var scale = 1f
    /** 用户自己拖过位置就不再自动居中（不然每次转屏都把人家摆的位置冲掉）。 */
    private var userMoved = false
    /** 画面宽高比（宽 / 高），随 CarLife 协商出的画布变。 */
    private var aspect = 1024f / 484f

    // ---------------------------------------------------------------- 触控状态

    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downWinX = 0
    private var downWinY = 0
    private var movedFar = false

    private var mode = 0 // 0 空闲 / 1 转给车机 / 2 缩放挪窗
    private var pinchStartDist = 0f
    private var pinchStartScale = 1f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var lastNx = 0f
    private var lastNy = 0f

    /**
     * 只挂在四向箭头图标上的拖动。
     *
     * <p>把手条其余位置刻意不接拖动：整条都能拖的话，手一抖就变成「想滑车机画面结果把窗口挪走了」，
     * 反过来也一样。留一个明确的小把手，两边就永远不会互相误判。
     */
    private val dragTouch = View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                movedFar = false
                downRawX = event.rawX
                downRawY = event.rawY
                downWinX = params.x
                downWinY = params.y
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!movedFar && hypot(dx.toFloat(), dy.toFloat()) > 4f * density) movedFar = true
                    if (movedFar) {
                        userMoved = true
                        params.x = downWinX + dx
                        params.y = downWinY + dy
                        clampIntoScreen()
                        updateLayout()
                    }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                true
            }
            else -> false
        }
    }

    /** 画面区：单指转给车机，双指缩放 / 挪窗。 */
    private val videoTouch = View.OnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = 1
                lastNx = (event.x / view.width).coerceIn(0f, 1f)
                lastNy = (event.y / view.height).coerceIn(0f, 1f)
                forward(MotionEvent.ACTION_DOWN, lastNx, lastNy)
                true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    // 车机只认单指，第二根手指按下来就说明这是「操作窗口」而不是「操作车机」。
                    // 先在原位补一个 UP，让车机把上一笔单指手势收干净，免得卡在按下状态。
                    if (mode == 1) forward(MotionEvent.ACTION_UP, lastNx, lastNy)
                    mode = 2
                    pinchStartDist = pointerSpan(event)
                    pinchStartScale = scale
                    lastFocusX = focusX(event)
                    lastFocusY = focusY(event)
                }
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 2 && event.pointerCount >= 2) {
                    val span = pointerSpan(event)
                    if (pinchStartDist > 1f && span > 1f) {
                        val next = pinchStartScale * (span / pinchStartDist)
                        if (abs(next - scale) > 0.01f) applyScale(next)
                    }
                    val fx = focusX(event)
                    val fy = focusY(event)
                    moveBy((fx - lastFocusX).roundToInt(), (fy - lastFocusY).roundToInt())
                    lastFocusX = fx
                    lastFocusY = fy
                } else if (mode == 1) {
                    lastNx = (event.x / view.width).coerceIn(0f, 1f)
                    lastNy = (event.y / view.height).coerceIn(0f, 1f)
                    forward(MotionEvent.ACTION_MOVE, lastNx, lastNy)
                }
                true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 松开一根但还有一根：结束窗口手势，剩下那根不再补发，
                // 否则车机会收到一个没有 DOWN 的 MOVE。
                if (mode == 2 && event.pointerCount <= 2) {
                    mode = 0
                    service.persistOverlayScale(scale)
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                if (mode == 1) forward(MotionEvent.ACTION_UP, lastNx, lastNy)
                if (mode == 2) service.persistOverlayScale(scale)
                mode = 0
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mode == 1) forward(MotionEvent.ACTION_UP, lastNx, lastNy)
                if (mode == 2) service.persistOverlayScale(scale)
                mode = 0
                true
            }
            else -> false
        }
    }

    init {
        val pad = (PAD_DP * density).roundToInt()
        root = RootView(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 14f * density
                setColor(Color.parseColor("#F20A1226"))
                setStroke((1.5f * density).roundToInt(), Color.parseColor("#4D7DA2FF"))
            }
            setPadding(pad, 0, pad, pad)
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        scaleText = label("100%", 11f, "#B9C6E6")
        bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (BAR_DP * density).roundToInt(),
            )
            addView(MoveHandle(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (MOVE_HANDLE_DP * density).roundToInt(), ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setOnTouchListener(dragTouch)
            })
            addView(TextView(context).apply {
                text = "本机 CarLife"
                setTextColor(Color.parseColor("#E6ECFA"))
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(chip("−") { stepScale(-0.1f) })
            addView(scaleText)
            addView(chip("+") { stepScale(0.1f) })
            addView(chip("⛶") { service.enterFullscreenFromOverlay() })
            addView(chip("✕") { service.setOverlayEnabled(false) })
        }

        video = SurfaceView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            )
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    surface = h.surface
                    service.attachPreview(h.surface, overlay = true)
                }

                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(h: SurfaceHolder) {
                    surface?.let { service.detachPreview(it) }
                    surface = null
                }
            })
            setOnTouchListener(videoTouch)
        }

        column.addView(bar)
        column.addView(video)
        root.addView(column)

        scale = service.overlayScale()
        aspect = service.carLifeAspect()
        params.width = pad * 2 + videoWidth(scale)
        params.height = barHeight() + videoHeight(scale) + pad
    }

    // ------------------------------------------------------------------ 挂载

    /**
     * 屏幕转方向时（全屏横屏退回来那一瞬间）也要跟着重算。
     *
     * <p>踩过的坑：从全屏横屏退回来时 `restoreOverlay()` 会立刻重建悬浮窗，
     * 而那时屏幕还在横屏，`resources.displayMetrics.widthPixels` 报的是横屏宽度，
     * 于是悬浮窗被算成 2331×1217 这种超过竖屏宽度的尺寸。挂在窗口上的 View 每次
     * 配置变化都会收到这个回调，在这里按新方向重算就一次都不会错。
     */
    private inner class RootView(context: Context) : FrameLayout(context) {
        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
            super.onConfigurationChanged(newConfig)
            applyScale(scale)
        }
    }

    fun show() {
        if (attached) return
        if (!android.provider.Settings.canDrawOverlays(context)) {
            service.record("悬浮窗：还没拿到「显示在其他应用上层」权限，无法显示")
            return
        }
        val (screenWidth, screenHeight) = screenSize()
        userMoved = false
        params.x = ((screenWidth - params.width) / 2).coerceAtLeast(0)
        params.y = ((screenHeight - params.height) / 3).coerceAtLeast(0)
        try {
            windowManager.addView(root, params)
            attached = true
            refreshScaleLabel()
            service.record("悬浮窗已显示（${params.width}×${params.height}）")
        } catch (error: Throwable) {
            service.record("悬浮窗显示失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    fun hide() {
        if (!attached) return
        attached = false
        surface?.let { service.detachPreview(it) }
        surface = null
        try {
            windowManager.removeView(root)
        } catch (ignored: Throwable) {
        }
        service.record("悬浮窗已隐藏")
    }

    val isShowing: Boolean
        get() = attached

    /** 画布比例变了（不同车机 / 不同画布档位）就重新算窗口高度。 */
    fun updateAspect() {
        val next = service.carLifeAspect()
        if (abs(next - aspect) < 0.001f) return
        aspect = next
        applyScale(scale)
    }

    fun applyScale(next: Float) {
        scale = next.coerceIn(MIN_SCALE, MAX_SCALE)
        val pad = (PAD_DP * density).roundToInt()
        // 画面区要正好是 宽 × 宽/比例，圆角容器的内边距单独算进去，否则画面会被挤成黑边。
        params.width = pad * 2 + videoWidth(scale)
        params.height = barHeight() + videoHeight(scale) + pad
        clampIntoScreen()
        updateLayout()
        refreshScaleLabel()
    }

    /**
     * 尺寸/方向稳定后校一次。
     *
     * <p>从全屏横屏退回来时，悬浮窗是按「还在横屏」的屏幕尺寸建的，转回竖屏后要重算；
     * 如果用户没自己拖过，顺手重新居中——否则会贴在屏幕左上角（clamp 把 x/y 摁到 0 了）。
     */
    fun settle() {
        applyScale(scale)
        if (userMoved) return
        val (screenWidth, screenHeight) = screenSize()
        params.x = ((screenWidth - params.width) / 2).coerceAtLeast(0)
        params.y = ((screenHeight - params.height) / 3).coerceAtLeast(0)
        updateLayout()
    }

    private fun stepScale(delta: Float) {
        applyScale(scale + delta)
        service.persistOverlayScale(scale)
    }

    private fun videoWidth(s: Float): Int {
        val (screenWidth, _) = screenSize()
        val pad = (PAD_DP * density).roundToInt()
        val min = (160 * density).roundToInt()
        // 再大的比例也不许超过屏幕（含左右内边距），否则把手条最右边的 ✕ 会被推出屏幕。
        val max = (screenWidth - pad * 2).coerceAtLeast(min)
        return (screenWidth * BASE_WIDTH_RATIO * s).roundToInt().coerceIn(min, max)
    }

    /** 当前屏幕宽高。优先用 WindowManager 的实时值，Service 的 Resources 有时还停在旧方向。 */
    private fun screenSize(): Pair<Int, Int> {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val bounds = windowManager.currentWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
            } catch (ignored: Throwable) {
            }
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun videoHeight(s: Float): Int = (videoWidth(s) / aspect).roundToInt()

    private fun barHeight() = (BAR_DP * density).roundToInt()

    private fun refreshScaleLabel() {
        scaleText.text = "${(scale * 100).roundToInt()}%"
    }

    private fun updateLayout() {
        if (!attached) return
        try {
            windowManager.updateViewLayout(root, params)
        } catch (ignored: Throwable) {
        }
    }

    private fun clampIntoScreen() {
        val (screenWidth, screenHeight) = screenSize()
        // 整窗保持在屏幕内：放大后自动往回挪一点，不然把手条右边的 ✕ 会被挤出屏幕。
        params.x = params.x.coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
    }

    private fun moveBy(dx: Int, dy: Int) {
        if (!attached || (dx == 0 && dy == 0)) return
        params.x += dx
        params.y += dy
        clampIntoScreen()
        updateLayout()
    }

    /** 把手条最左边的四向箭头：唯一的拖动把手。 */
    private inner class MoveHandle(context: Context) : View(context) {
        private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#7DA2FF")
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 1.7f * density
            strokeCap = android.graphics.Paint.Cap.ROUND
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.24f
            val head = r * 0.46f
            // 一横一竖两条轴线 + 四个箭头，画出来就是「四向移动」的记号，
            // 不依赖字体里有没有 ✥ 这类字形。
            canvas.drawLine(cx - r, cy, cx + r, cy, line)
            canvas.drawLine(cx, cy - r, cx, cy + r, line)
            canvas.drawLine(cx - r, cy, cx - r + head, cy - head, line)
            canvas.drawLine(cx - r, cy, cx - r + head, cy + head, line)
            canvas.drawLine(cx + r, cy, cx + r - head, cy - head, line)
            canvas.drawLine(cx + r, cy, cx + r - head, cy + head, line)
            canvas.drawLine(cx, cy - r, cx - head, cy - r + head, line)
            canvas.drawLine(cx, cy - r, cx + head, cy - r + head, line)
            canvas.drawLine(cx, cy + r, cx - head, cy + r - head, line)
            canvas.drawLine(cx, cy + r, cx + head, cy + r - head, line)
        }
    }

    private fun label(text: String, size: Float, color: String) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(Color.parseColor(color))
        gravity = Gravity.CENTER
        setPadding((4 * density).roundToInt(), 0, (4 * density).roundToInt(), 0)
    }

    private fun chip(text: String, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#DCE6FF"))
        gravity = Gravity.CENTER
        setPadding((9 * density).roundToInt(), 0, (9 * density).roundToInt(), 0)
        setOnClickListener { onClick() }
    }

    private fun forward(action: Int, nx: Float, ny: Float) {
        service.touch(action, nx, ny)
    }

    private fun pointerSpan(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 1f
        return hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
    }

    private fun focusX(event: MotionEvent): Float =
        if (event.pointerCount < 2) event.x else (event.getX(0) + event.getX(1)) / 2f

    private fun focusY(event: MotionEvent): Float =
        if (event.pointerCount < 2) event.y else (event.getY(0) + event.getY(1)) / 2f
}
