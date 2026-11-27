package com.example.carwithin

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Raw reverse-control frame recorder for ZEEHO AE4i Pro+ key discovery.
 *
 * The instrument sends every physical button/joystick event through the same control channels
 * used for touch reverse control. Upstream never published the payload format, so this recorder
 * deliberately keeps the bytes verbatim instead of trying to decode them. The user arms one key,
 * presses that key on the handlebar, and exports the labelled frames for offline analysis.
 */
internal data class ZeehoCaptureSample(
    val index: Int,
    val elapsedMs: Long,
    val wallClock: String,
    val key: String,
    val channel: String,
    val command: Int,
    val code: Int,
    val edge: Int,
    val length: Int,
    val hex: String,
    /** Human-readable decoding for Android KeyEvent samples; empty for raw instrument frames. */
    val detail: String = "",
)

/**
 * One distinct (channel, command) pair seen on any instrument socket.
 *
 * This is the decisive diagnostic: if pressing a handlebar key produces *any* inbound frame, it
 * must appear here as a new row or a rising count, even when the payload format is unknown and
 * even when it is filtered out of the key samples as a heartbeat.
 */
internal data class ZeehoCensusEntry(
    val channel: String,
    val command: Int,
    var count: Long,
    val samples: MutableList<String> = mutableListOf(),
)

internal data class ZeehoCaptureState(
    val active: Boolean = false,
    val armedKey: String = "",
    val samples: List<ZeehoCaptureSample> = emptyList(),
    /** Heartbeats are counted but not stored, so real key events are not buried. */
    val ignoredHeartbeats: Long = 0,
    /** Joystick-style MotionEvents seen while armed (hat/axis movement). */
    val motions: Long = 0,
    /** Keys delivered to an app window (Activity.dispatchKeyEvent). */
    val activityKeys: Long = 0,
    /** Keys delivered through the accessibility key filter. */
    val accessibilityKeys: Long = 0,
    /** Media/consumer keys captured through a MediaSession or the media-button broadcast. */
    val mediaKeys: Long = 0,
    /** Volume steps changed while listening (the handlebar volume pair shows up here). */
    val volumeChanges: Long = 0,
    /** Most recent keys regardless of arming, newest first. */
    val recentKeys: List<String> = emptyList(),
)

internal object ZeehoKeyCapture {
    /** AE4i Pro+ uses a dual-joystick handlebar (C-Link OS 2.0). */
    val KEYS: List<String> = listOf(
        "左摇杆 上", "左摇杆 下", "左摇杆 左", "左摇杆 右", "左摇杆 中键(OK)",
        "右摇杆 上", "右摇杆 下", "右摇杆 左", "右摇杆 右", "右摇杆 中键(OK)",
        "SET 键", "返回键", "菜单键", "其他/未标注",
    )

    /** Export caps: one chat message can carry roughly 10k characters. */
    private const val EXPORT_MAX = 9_000
    private const val PER_KEY_MAX = 8
    private const val HEX_BYTES = 48
    private const val EXPORT_DETAIL_MAX = 120

    private var baseAt = SystemClock.elapsedRealtime()
    private var counter = 0
    private val mutable = MutableStateFlow(ZeehoCaptureState())
    val state = mutable.asStateFlow()

    private const val CENSUS_MAX = 40
    private val census = LinkedHashMap<String, ZeehoCensusEntry>()
    private var censusFrames = 0L

    /** Arm one key. Earlier samples are kept so one session can cover every key. */
    fun arm(key: String) {
        baseAt = SystemClock.elapsedRealtime()
        counter = 0
        lastMotionAt = 0
        lastMotionSignature = ""
        mutable.update { it.copy(active = true, armedKey = key) }
    }

    fun disarm() {
        mutable.update { it.copy(active = false, armedKey = "") }
    }

    fun clear() {
        baseAt = SystemClock.elapsedRealtime()
        counter = 0
        synchronized(census) { census.clear(); censusFrames = 0 }
        mutable.update { ZeehoCaptureState() }
    }

    /**
     * Count every inbound frame by channel + command, keeping a few distinct payload samples.
     * Runs whether or not a key is armed and regardless of the heartbeat filter, so a new command
     * caused by a handlebar key can never be silently dropped.
     */
    @Synchronized
    fun censusFrame(channel: String, command: Int, payload: ByteArray) {
        censusFrames++
        val id = channel + "|" + command
        val preview = when {
            payload.isEmpty() -> "空"
            payload.size <= 16 -> hex(payload) + "（${payload.size}B）"
            else -> hex(payload.copyOfRange(0, 16)) + " …（${payload.size}B）"
        }
        val entry = census[id]
        if (entry == null) {
            if (census.size >= CENSUS_MAX && !census.containsKey("其他|0")) {
                census["其他|0"] = ZeehoCensusEntry("其他（超出上限的通道）", 0, 0)
            }
            census[id] = ZeehoCensusEntry(channel, command, 1, mutableListOf(preview))
        } else {
            entry.count++
            if (entry.samples.size < 3 && !entry.samples.contains(preview)) entry.samples.add(preview)
        }
    }

    /** Compact one-line summary for the capture page. */
    fun censusSummary(): String = synchronized(census) {
        "入站普查：$censusFrames 帧 / ${census.size} 类命令"
    }

    /** One line per (channel, command) pair, most frequent first. */
    fun censusLines(max: Int): List<String> = synchronized(census) {
        census.values.sortedByDescending { it.count }.take(max).map { entry ->
            val sample = entry.samples.firstOrNull() ?: ""
            "${entry.channel} 0x${Integer.toHexString(entry.command)} ×${entry.count}" +
                if (sample.isEmpty()) "" else " · $sample"
        }
    }

    private fun censusText(): String {
        val snapshot = synchronized(census) { census.map { it.value } }
        if (snapshot.isEmpty()) return "（尚未收到任何仪表入站帧）"
        val out = StringBuilder()
        out.append("共 ").append(censusFrames).append(" 帧 / ").append(snapshot.size).append(" 类命令。")
            .append("按车把按键时，这里若出现新行或某行计数突增，就是按键帧。\n")
        for (entry in snapshot) {
            out.append(entry.channel).append(" 0x").append(Integer.toHexString(entry.command))
                .append(" ×").append(entry.count)
            if (entry.samples.isNotEmpty()) out.append(" 样本: ").append(entry.samples.joinToString(" | "))
            out.append('\n')
        }
        return out.toString()
    }

    /**
     * Periodic keepalives are not key events. The AE4i sends 0x70000001 / 0x70000000 on the
     * control channel every second and 0x40 on the auxiliary channel every few seconds. Keeping
     * them made the export look like 19 "captured" frames while the actual key press was missing.
     */
    private fun heartbeat(channel: String, command: Int): Boolean =
        (channel == "会话控制" && (command == 0x70000001 || command == 0x70000000)) ||
            (channel == "媒体配套" && command == 0x40)

    private fun add(
        channel: String,
        command: Int,
        payload: ByteArray,
        detail: String = "",
        code: Int = ZeehoInputBridge.code(payload),
        edge: Int = ZeehoInputBridge.edge(payload),
    ) {
        val now = SystemClock.elapsedRealtime()
        val sample = ZeehoCaptureSample(
            index = ++counter,
            elapsedMs = now - baseAt,
            wallClock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()),
            key = mutable.value.armedKey,
            channel = channel,
            command = command,
            code = code,
            edge = edge,
            length = payload.size,
            hex = hex(payload),
            detail = detail,
        )
        mutable.update { it.copy(samples = (listOf(sample) + it.samples).take(600)) }
    }

    /** Store a raw instrument frame. Returns true when it was kept. */
    fun record(channel: String, command: Int, payload: ByteArray): Boolean {
        censusFrame(channel, command, payload)
        if (!mutable.value.active) return false
        if (heartbeat(channel, command)) {
            mutable.update { it.copy(ignoredHeartbeats = it.ignoredHeartbeats + 1) }
            return false
        }
        add(channel, command, payload)
        return true
    }

    /**
     * Count every key that reaches the app, armed or not, and keep the last few descriptions.
     *
     * This separates the two failure modes that used to look identical: no keys arriving at all
     * (the handlebar is consumed elsewhere) versus keys arriving while nothing was armed.
     */
    fun noteKey(event: KeyEvent, viaAccessibility: Boolean) {
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "MULTIPLE"
        }
        val info = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) +
            " keycode=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)}) action=$action" +
            " src=0x${Integer.toHexString(event.source)} dev=${event.device?.name.orEmpty()}"
        mutable.update {
            it.copy(
                activityKeys = it.activityKeys + if (viaAccessibility) 0 else 1,
                accessibilityKeys = it.accessibilityKeys + if (viaAccessibility) 1 else 0,
                recentKeys = (listOf(info) + it.recentKeys).take(10),
            )
        }
    }

    /**
     * Consumer-control keys (play/pause, next/prev, volume...) are delivered to the media session
     * stack, never to a window and never to an accessibility service. Counting them separately
     * turns "0 keys everywhere" into a readable answer.
     */
    fun noteMediaKey(event: KeyEvent, via: String) {
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "MULTIPLE"
        }
        val info = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) +
            " 媒体键 keycode=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)})" +
            " action=$action via=$via dev=${event.device?.name.orEmpty()}"
        val active = mutable.value.active
        mutable.update {
            it.copy(
                mediaKeys = it.mediaKeys + 1,
                recentKeys = (listOf(info) + it.recentKeys).take(10),
            )
        }
        if (!active) return
        val payload = ByteArray(6)
        payload[0] = (event.keyCode and 0xff).toByte()
        payload[1] = ((event.keyCode ushr 8) and 0xff).toByte()
        payload[2] = when (event.action) {
            KeyEvent.ACTION_DOWN -> 1
            KeyEvent.ACTION_UP -> 0
            else -> 2
        }.toByte()
        payload[3] = event.repeatCount.coerceAtMost(255).toByte()
        add(
            "媒体键", event.keyCode, payload,
            "via=$via keycode=${event.keyCode} ${KeyEvent.keyCodeToString(event.keyCode)} action=$action",
            code = event.keyCode,
            edge = payload[2].toInt(),
        )
    }

    /** Volume changed while we were listening; the only in-app trace of a volume HID pair. */
    fun noteVolumeChange(stream: String, from: Int, to: Int) {
        val info = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) +
            " 音量 $stream $from → $to"
        val active = mutable.value.active
        mutable.update {
            it.copy(
                volumeChanges = it.volumeChanges + 1,
                recentKeys = (listOf(info) + it.recentKeys).take(10),
            )
        }
        if (!active) return
        val payload = byteArrayOf((from and 0xff).toByte(), (to and 0xff).toByte())
        add("音量变化", 0, payload, info, code = to - from, edge = 2)
    }

    /**
     * The AE4i reports supportHID=true and supportScreenTouch=false. Its handlebar joystick is
     * therefore delivered to Android as a KeyEvent (DPAD / BACK / MENU), not as a PXC 0x20 touch
     * frame. Capture these separately; the payload is a stable 16-byte encoding of the KeyEvent
     * while [detail] keeps the fields readable in the export.
     */
    fun recordSystemKey(event: KeyEvent): Boolean {
        if (!mutable.value.active) return false
        val payload = ByteArray(16)
        fun shortAt(at: Int, value: Int) {
            payload[at] = (value and 0xff).toByte()
            payload[at + 1] = ((value ushr 8) and 0xff).toByte()
        }
        fun intAt(at: Int, value: Int) {
            shortAt(at, value and 0xffff)
            shortAt(at + 2, (value ushr 16) and 0xffff)
        }
        payload[0] = when (event.action) {
            KeyEvent.ACTION_DOWN -> 1
            KeyEvent.ACTION_UP -> 0
            else -> 2
        }.toByte()
        shortAt(1, event.keyCode)
        shortAt(3, event.scanCode)
        intAt(5, event.source)
        intAt(9, event.deviceId)
        intAt(13, event.repeatCount)
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "MULTIPLE"
        }
        add(
            "系统按键", event.keyCode, payload,
            "keycode=${event.keyCode} ${KeyEvent.keyCodeToString(event.keyCode)} action=$action " +
                "scanCode=${event.scanCode} source=0x${Integer.toHexString(event.source)} " +
                "device=${event.device?.name.orEmpty()} repeat=${event.repeatCount}",
            code = event.keyCode,
            edge = when (event.action) {
                KeyEvent.ACTION_DOWN -> 1
                KeyEvent.ACTION_UP -> 0
                else -> 2
            },
        )
        return true
    }

    private var lastMotionAt = 0L
    private var lastMotionSignature = ""

    /**
     * A joystick/hat reports direction as a MotionEvent, not a KeyEvent. If the AE4i exposes its
     * handlebar as SOURCE_JOYSTICK, DPAD-style keys would never show up in dispatchKeyEvent, so
     * axis-carrying motion events are captured here as well.
     */
    fun recordMotion(event: MotionEvent): Boolean {
        if (!mutable.value.active) return false
        if (event.source and (InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_GAMEPAD or
                InputDevice.SOURCE_DPAD or InputDevice.SOURCE_MOUSE) == 0) return false
        val signature = describeMotion(event)
        val now = SystemClock.elapsedRealtime()
        // A held stick repeats the same values many times per second; keep one sample per state.
        if (signature == lastMotionSignature && now - lastMotionAt < 150) return false
        lastMotionSignature = signature
        lastMotionAt = now
        val payload = ByteArray(16)
        fun byteAt(at: Int, value: Float) {
            val scaled = (value.coerceIn(-1f, 1f) * 100f).toInt()
            payload[at] = (scaled and 0xff).toByte()
        }
        byteAt(0, event.getAxisValue(MotionEvent.AXIS_X))
        byteAt(1, event.getAxisValue(MotionEvent.AXIS_Y))
        byteAt(2, event.getAxisValue(MotionEvent.AXIS_HAT_X))
        byteAt(3, event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        payload[4] = (event.actionMasked and 0xff).toByte()
        add("摇杆轴", event.actionMasked, payload, signature, code = -1, edge = 2)
        mutable.update { it.copy(motions = it.motions + 1) }
        return true
    }

    private val interestingAxes = intArrayOf(
        MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
        MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_RZ,
        MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y,
        MotionEvent.AXIS_GAS, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_THROTTLE,
    )

    private fun describeMotion(event: MotionEvent): String {
        val sb = StringBuilder()
        sb.append("action=").append(motionActionName(event.actionMasked))
        sb.append(" device=").append(event.device?.name.orEmpty())
        sb.append(" source=0x").append(Integer.toHexString(event.source))
        for (axis in interestingAxes) {
            val value = event.getAxisValue(axis)
            if (value == 0f) continue
            sb.append(' ').append(MotionEvent.axisToString(axis)).append('=')
                .append(String.format(Locale.US, "%.2f", value))
        }
        return sb.toString()
    }

    private fun motionActionName(action: Int): String = when (action) {
        MotionEvent.ACTION_MOVE -> "MOVE"
        MotionEvent.ACTION_HOVER_MOVE -> "HOVER_MOVE"
        MotionEvent.ACTION_DOWN -> "DOWN"
        MotionEvent.ACTION_UP -> "UP"
        MotionEvent.ACTION_SCROLL -> "SCROLL"
        MotionEvent.ACTION_CANCEL -> "CANCEL"
        else -> "0x${Integer.toHexString(action)}"
    }

    fun exportText(
        device: String,
        accessibility: Boolean = false,
        inputDevices: String = "",
        rawFrames: Long = 0,
        bluetooth: String = "",
        hidCaps: String = "",
    ): String {
        val snapshot = state.value
        val out = StringBuilder()
        out.append("CarWithin 极核 AE4i Pro+ 按键采集\n")
        out.append("设备：").append(device).append("\n")
        out.append("采集时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append("\n")
        out.append("格式：序号 相对毫秒 通道 命令 推断码 边沿(1按下/0抬起/2单击) 长度 原始hex 说明\n")
        out.append("说明：原始hex是原始字节，未做任何解析；推断码仅供参考。" +
            "「系统按键」是 Android 收到的按键事件（极核摇杆走 HID 时会出现在这里）；" +
            "「摇杆轴」是 Android 收到的摇杆/方向键 MotionEvent；" +
            "「媒体键」是媒体会话收到、绕过了窗口与无障碍的那一类按键；" +
            "「音量变化」是媒体键监听期间发生的音量步进；" +
            "「视频拉取反馈」只在字节发生变化时记录。已过滤心跳帧 ${snapshot.ignoredHeartbeats} 个。\n")
        out.append("诊断：无障碍按键监听=").append(if (accessibility) "已开启" else "未开启")
        out.append("，原始帧钩子已见 ").append(rawFrames).append(" 帧，摇杆 MotionEvent ")
            .append(snapshot.motions).append(" 个\n")
        out.append("按键到达：应用窗口 ").append(snapshot.activityKeys)
            .append(" 次，无障碍 ").append(snapshot.accessibilityKeys)
            .append(" 次，媒体会话 ").append(snapshot.mediaKeys)
            .append(" 次，音量变化 ").append(snapshot.volumeChanges).append(" 次\n")
        if (snapshot.recentKeys.isNotEmpty()) {
            out.append("最近的按键：\n")
            for (line in snapshot.recentKeys) out.append("  ").append(line).append('\n')
        }
        out.append('\n')
        if (inputDevices.isNotEmpty()) {
            out.append("【输入设备清单】\n").append(inputDevices).append('\n')
        }
        if (bluetooth.isNotBlank()) {
            out.append("【蓝牙 HID 连接状态】\n").append(bluetooth).append('\n')
        }
        if (hidCaps.isNotBlank()) {
            out.append("【HID 按键能力】\n").append(hidCaps).append('\n')
        }
        out.append("【入站帧普查】\n").append(censusText()).append('\n')
        if (snapshot.samples.isEmpty()) {
            out.append("（没有采集到按键事件帧，但上面的普查会显示仪表到底发了什么。）\n")
            if (!accessibility) out.append("提示：无障碍按键监听未开启；若车把按键被 CarWith 前台窗口接收，本应用收不到。\n")
            out.append("提示：若普查里只有 0x70000001/0x70000000/0x40/0x72 这几种周期性命令，说明按键根本没有下发到手机。\n")
            return out.toString()
        }
        for (key in KEYS) {
            val frames = snapshot.samples.filter { it.key == key }.sortedBy { it.index }
            if (frames.isEmpty()) continue
            if (out.length >= EXPORT_MAX) {
                out.append("…（已达导出上限 ${EXPORT_MAX} 字，其余按键数据仍在应用内）\n")
                break
            }
            out.append("【").append(key).append("】").append(frames.size).append(" 事件帧")
            if (frames.size > PER_KEY_MAX) out.append("（仅列前 $PER_KEY_MAX 个）")
            out.append('\n')
            for (frame in frames.take(PER_KEY_MAX)) {
                if (out.length >= EXPORT_MAX) break
                out.append(String.format(Locale.US, "%d +%dms %s 0x%x code=%d edge=%d len=%d %s%s\n",
                    frame.index, frame.elapsedMs, frame.channel, frame.command,
                    frame.code, frame.edge, frame.length, shortHex(frame),
                    if (frame.detail.isEmpty()) "" else " | ${frame.detail.take(EXPORT_DETAIL_MAX)}"))
            }
            out.append('\n')
        }
        return out.toString()
    }

    /** Chat messages cap out near 10k characters, so long payloads are clipped in the export. */
    private fun shortHex(frame: ZeehoCaptureSample): String {
        if (frame.length <= HEX_BYTES) return frame.hex
        val head = frame.hex.split(' ').take(HEX_BYTES).joinToString(" ")
        return "$head …(共 ${frame.length} 字节)"
    }

    internal fun hex(payload: ByteArray): String {
        val out = StringBuilder(payload.size * 3)
        for (byte in payload) {
            if (out.isNotEmpty()) out.append(' ')
            out.append(String.format(Locale.US, "%02x", byte.toInt() and 0xff))
        }
        return out.toString()
    }
}
