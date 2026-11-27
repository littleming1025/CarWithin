package com.example.carwithin

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Reports whether the cluster is also connected as an audio device.
 *
 * The AE4i's dashboard exposes A2DP (media) and HFP (call) besides HID, and the audio log shows
 * exactly that: `蓝牙音频(ZEEHO-039419)` and `蓝牙通话(ZEEHO-039419)` appear in the output device
 * list the moment a session starts. Media routed there never comes out of the phone speaker.
 *
 * Disconnecting another device's profile is not available to a normal app — `BluetoothA2dp.disconnect`
 * is a system API in every shipping SDK — so this stays read-only and turns the fact into an
 * actionable line instead of silently guessing.
 */
internal object BluetoothAudioGuard {
    private fun permitted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** Connected audio-profile devices, as "蓝牙音频(名称)" style entries. */
    fun connected(context: Context): List<String> {
        if (!permitted(context)) return emptyList()
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return emptyList()
        val out = ArrayList<String>(2)
        intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET).forEach { profile ->
            val devices = runCatching { manager.getConnectedDevices(profile) }.getOrNull().orEmpty()
            val label = if (profile == BluetoothProfile.A2DP) "蓝牙音频" else "蓝牙通话"
            devices.forEach { out.add("$label(${it.name ?: it.address})") }
        }
        return out
    }

    /** True when a device that looks like the cluster currently owns an audio profile. */
    fun zeehoAudioConnected(context: Context): List<String> =
        connected(context).filter { it.contains("ZEEHO", true) }

    /** One actionable sentence, or null when nothing of the cluster is holding audio. */
    fun advice(context: Context): String? {
        val links = zeehoAudioConnected(context)
        if (links.isEmpty()) return null
        return "仪表还连着音频通道：${links.joinToString("、")}——媒体/通话声音会被送到车机而不是手机。" +
            "应用没有权限主动断开别的设备的音频配置，请在系统蓝牙里点开这台仪表，关掉「媒体音频」和「通话音频」（HID 按键链路不受影响）。"
    }
}
