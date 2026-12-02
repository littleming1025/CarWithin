package com.example.carwithin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Surface

internal enum class InstrumentModel(val title: String, val profile: StreamProfile) {
    NINEBOT_JPEG("九号 4.3 寸", StreamProfile.jpeg43()),
    NINEBOT_FIVE("九号 5 寸", StreamProfile.defaults()),
    NINEBOT_SEVEN("九号 7 寸（实验）", StreamProfile.sevenInch()),
    TAILING("台铃 4.3 寸", StreamProfile.tailing43()),
    ZEEHO("极核 6.2 寸", StreamProfile.zeeho62()),
    ZEEHO_AE4I("极核 AE4i Pro+ 6.2 寸", StreamProfile.zeehoAE4i());

    val supportsVehicleBle get() = this == NINEBOT_JPEG || this == NINEBOT_FIVE || this == NINEBOT_SEVEN


    fun matches(name: String?) = when (this) {
        NINEBOT_SEVEN -> name?.matches(Regex("DIRECT-[A-Za-z0-9]{8}")) == true
        TAILING -> DeviceCatalog.tailingCandidate(name)
        ZEEHO -> DeviceCatalog.zeehoCandidate(name)
        ZEEHO_AE4I -> DeviceCatalog.ae4iCandidate(name)
        else -> DeviceCatalog.ninebotCandidate(name)
    }
}

/** The decoder owns its input bitmap. Copy once only for an active instrument output. */
internal class VideoPreview {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var bitmap: Bitmap? = null
    private var serial = 0L

    @Synchronized
    fun update(frame: Bitmap) {
        val previous = bitmap
        val target = if (previous?.width == frame.width && previous.height == frame.height) {
            previous
        } else {
            previous?.recycle()
            Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        }
        Canvas(target).drawBitmap(frame, 0f, 0f, paint)
        serial++
    }

    @Synchronized
    fun clear() {
        bitmap?.recycle()
        bitmap = null
        serial++
    }

    /**
     * [videoTarget] lets the sender hand a decoder Surface straight to the encoder (GPU 直出);
     * [displayArea] is the per-dashboard margin from upstream 1.0.7.
     */
    fun source(
        profile: StreamProfile,
        displayArea: OutputDisplayArea,
        videoTarget: ((Surface?) -> Unit)? = null,
        grantedFps: (() -> Int)? = null,
    ): MirrorSession.FrameSource = object : MirrorSession.FrameSource {

        private var drawn = -1L
        private var fresh = false
        private var updates = 0L
        private val area = RectF()

        override fun videoPush() = videoTarget != null
        override fun sourceFps() = grantedFps?.invoke() ?: -1
        override fun attachVideoSurface(surface: Surface?) { videoTarget?.invoke(surface) }

        override fun draw(canvas: Canvas, paint: Paint, frame: Int): Boolean = synchronized(this@VideoPreview) {
            val picture = bitmap ?: return@synchronized false
            if (drawn != serial) {
                val usableWidth = profile.width() - displayArea.left - displayArea.right
                val usableHeight = profile.height() - displayArea.top - displayArea.bottom
                val bounds = profile.rect(picture.width, picture.height, usableWidth, usableHeight)
                area.set(displayArea.left + bounds[0], displayArea.top + bounds[1],
                    displayArea.left + bounds[2], displayArea.top + bounds[3])
                canvas.drawColor(Color.BLACK)
                canvas.save()
                canvas.clipRect(displayArea.left, displayArea.top, profile.width() - displayArea.right, profile.height() - displayArea.bottom)
                canvas.drawBitmap(picture, null, area, this@VideoPreview.paint)
                canvas.restore()
                drawn = serial
                fresh = true
                updates++
            }
            true
        }

        override fun hasFreshFrame(): Boolean = synchronized(this@VideoPreview) {
            bitmap != null && (drawn != serial || fresh)
        }
        override fun freshFrame() = fresh
        override fun freshFrames() = updates
        override fun submitted() { fresh = false }
    }
}

internal class InstrumentOutput(
    context: Context,
    route: P2pController.Route,
    profile: StreamProfile,
    preview: VideoPreview?,
    displayArea: OutputDisplayArea,
    onStatus: (String) -> Unit,
    onLog: (String) -> Unit,
    onFinished: (String?) -> Unit,
    onInput: (String, Int, ByteArray) -> Unit = { _, _, _ -> },
    onRawFrame: (String, Int, ByteArray) -> Unit = { _, _, _ -> },
    onCounted: (String, Int, ByteArray) -> Unit = { _, _, _ -> },
    /** 直出通道：把编码器 Surface 交回 CarLife 解码器；null 表示回退位图。 */
    private val videoTarget: ((Surface?) -> Unit)? = null,
    /** 手机端 CarLife 实际协商到的画布帧率，用来避免仪表端空转重复帧。 */
    private val grantedFps: (() -> Int)? = null,
) {
    private val session = MirrorSession(context, route, null, false, profile, preview?.source(profile, displayArea, videoTarget, grantedFps), object : MirrorSession.Listener {

        override fun log(message: String) {
            if (!message.startsWith("FPS：") && !message.startsWith("手机耗时") &&
                !message.startsWith("新来源帧") && !message.startsWith("封包/发送") &&
                !message.startsWith("节奏：") && !message.startsWith("RTCP #") &&
                !message.startsWith("KCP待确认")) onLog(message)
        }
        override fun stats(message: String) = onStatus(message)
        override fun finished() = onFinished(null)
        override fun finished(reason: String?) = onFinished(reason)
        override fun input(channel: String, command: Int, payload: ByteArray) = onInput(channel, command, payload)
        override fun rawFrame(channel: String, command: Int, payload: ByteArray) = onRawFrame(channel, command, payload)
        override fun counted(channel: String, command: Int, payload: ByteArray) = onCounted(channel, command, payload)

    })

    fun run() = session.run()
    fun stop() = session.stop()

    companion object {
        const val WIDTH = 848
        const val HEIGHT = 480
        const val FPS = 20
    }
}
