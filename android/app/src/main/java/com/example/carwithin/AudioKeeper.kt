package com.example.carwithin

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Keeps sound on the phone while the cluster mirrors the screen.
 *
 * When CarWith/CarLife starts a projection session it also grabs the audio path: it puts the
 * audio stack into communication mode, turns Bluetooth SCO on and lets the "car" own the speaker
 * and the microphone. On this bike there is no car audio sink at all — the HID link is BLE only —
 * so the audio simply goes nowhere: media turns quiet and the phone's microphone is no longer the
 * one being recorded.
 *
 * There is no public API to override another app's media routing, but everything that matters
 * here is communication routing, and that *is* controllable:
 *
 *  - pick the phone's built-in speaker as the communication device (`setCommunicationDevice`),
 *    which also brings the built-in microphone back for calls and voice input;
 *  - keep speakerphone on and Bluetooth SCO off, so the call path never lands on the cluster;
 *
 * The guard re-runs every two seconds because CarLife re-asserts its routing while connecting.
 * Every change it makes and every output-device change is written to the connection log, so the
 * effect is visible instead of guessed.
 */
internal object AudioKeeper {
    private var audio: AudioManager? = null
    private var handler: Handler? = null
    private var ticker: Runnable? = null
    private var callback: AudioDeviceCallback? = null
    private var report: ((String) -> Unit)? = null
    private var lastSignature = ""
    private var active = false
    private var appContext: Context? = null
    private var lastCorrectionAt = 0L
    private var suppressedCorrections = 0

    private const val TICK_MS = 2_000L

    fun isActive(): Boolean = active

    fun start(context: Context, log: (String) -> Unit) {
        if (active) return
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return
        audio = manager
        appContext = context.applicationContext
        report = log
        active = true
        lastSignature = ""
        val looper = Handler(Looper.getMainLooper())
        handler = looper
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) =
                describe("音频设备新增")

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) =
                describe("音频设备移除")
        }
        runCatching { manager.registerAudioDeviceCallback(devices, looper) }
        callback = devices
        lastCorrectionAt = 0L
        suppressedCorrections = 0
        enforce(manager, announce = true)
        val job = object : Runnable {
            override fun run() {
                audio?.let { enforce(it, announce = false) }
                handler?.postDelayed(this, TICK_MS)
            }
        }
        ticker = job
        looper.postDelayed(job, TICK_MS)
    }

    fun stop() {
        if (!active) return
        active = false
        ticker?.let { handler?.removeCallbacks(it) }
        ticker = null
        callback?.let { runCatching { audio?.unregisterAudioDeviceCallback(it) } }
        callback = null
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { audio?.clearCommunicationDevice() }
        }
        runCatching { audio?.isBluetoothScoOn = false }
        appContext = null
        audio = null
        handler = null
        report?.invoke("音频守护已停止：通话与麦克风恢复系统默认路由")
        report = null
    }

    /** One-shot snapshot for the settings page. */
    fun snapshot(context: Context): String {
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return "这台手机没有音频服务"
        return buildString {
            append("模式：").append(modeName(manager.mode))
            append("，外放：").append(if (manager.isSpeakerphoneOn) "开" else "关")
            append("，蓝牙 SCO：").append(if (manager.isBluetoothScoOn) "开" else "关").append('\n')
            if (Build.VERSION.SDK_INT >= 31) {
                append("通话音路：").append(manager.communicationDevice?.let { deviceName(it) } ?: "系统默认").append('\n')
            }
            append("当前输出：").append(outputs(manager).joinToString("、").ifEmpty { "无" }).append('\n')
            append("蓝牙音频：").append(
                BluetoothAudioGuard.connected(context).joinToString("、").ifEmpty { "未连接" }
            ).append('\n')
            BluetoothAudioGuard.advice(context)?.let { append(it).append('\n') }
            append("媒体音量：").append(
                runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            ).append('/')
                .append(runCatching { manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0))
        }
    }

    private fun enforce(manager: AudioManager, announce: Boolean) {
        val changes = ArrayList<String>(3)
        runCatching {
            if (manager.isBluetoothScoOn) {
                manager.isBluetoothScoOn = false
                changes.add("关闭蓝牙 SCO")
            }
        }
        runCatching {
            if (!manager.isSpeakerphoneOn) {
                manager.isSpeakerphoneOn = true
                changes.add("打开外放")
            }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val current = manager.communicationDevice
            if (current?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                val speaker = manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null && runCatching { manager.setCommunicationDevice(speaker) }
                        .getOrDefault(false)
                ) {
                    changes.add("通话音路切回手机外放")
                }
            }
        }
        // The link re-asserts its routing every few seconds. Logging each correction turned the
        // connection log into a wall of identical lines, so only the first one per minute is kept.
        if (changes.isNotEmpty() || announce) {
            val now = System.currentTimeMillis()
            if (announce || now - lastCorrectionAt >= 60_000) {
                val extra = if (suppressedCorrections > 0) "（期间又纠正 $suppressedCorrections 次）" else ""
                lastCorrectionAt = now
                suppressedCorrections = 0
                report?.invoke(
                    (if (announce) "音频守护已开启：" else "音频守护：") + changes.joinToString("、") +
                        (if (changes.isEmpty()) "已保持手机外放与手机麦克风" else "") + extra
                )
            } else {
                suppressedCorrections++
            }
        }
        // Audible on the phone only if the cluster is not also holding the audio profile.
        if (announce) appContext?.let { context -> BluetoothAudioGuard.advice(context)?.let { report?.invoke(it) } }
        describe(if (announce) "投屏开始时的音频状态" else null)
    }

    /** Logs the current routing, but only when it actually differs from the last line. */
    private fun describe(tag: String?) {
        val manager = audio ?: return
        val signature = buildString {
            append(modeName(manager.mode))
            append('|').append(manager.isSpeakerphoneOn)
            append('|').append(manager.isBluetoothScoOn)
            append('|').append(outputs(manager).joinToString(","))
            if (Build.VERSION.SDK_INT >= 31) {
                append('|').append(manager.communicationDevice?.let { deviceName(it) } ?: "-")
            }
        }
        if (tag == null && signature == lastSignature) return
        lastSignature = signature
        val line = buildString {
            if (tag != null) append(tag).append("：")
            append(modeName(manager.mode))
            append(" · 外放").append(if (manager.isSpeakerphoneOn) "开" else "关")
            append(" · SCO").append(if (manager.isBluetoothScoOn) "开" else "关")
            append(" · 输出 ").append(outputs(manager).joinToString("、").ifEmpty { "无" })
            if (Build.VERSION.SDK_INT >= 31) {
                append(" · 通话音路 ").append(manager.communicationDevice?.let { deviceName(it) } ?: "默认")
            }
        }
        report?.invoke(line)
    }

    private fun outputs(manager: AudioManager): List<String> = runCatching {
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.isSink }
            .map { deviceName(it) }
            .distinct()
    }.getOrDefault(emptyList())

    private fun deviceName(device: AudioDeviceInfo): String =
        typeName(device.type) + (device.productName?.toString()?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: "")

    private fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机外放"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手机麦克风"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙音频"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 音频"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
        AudioDeviceInfo.TYPE_TELEPHONY -> "通话线路"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "模拟线路"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "数字线路"
        25 -> "远程混音"      // TYPE_REMOTE_SUBMIX
        else -> "类型$type"
    }

    private fun modeName(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "普通"
        AudioManager.MODE_RINGTONE -> "响铃"
        AudioManager.MODE_IN_CALL -> "通话中"
        AudioManager.MODE_IN_COMMUNICATION -> "通话/对讲"
        AudioManager.MODE_INVALID -> "无效"
        else -> "模式$mode"
    }
}
