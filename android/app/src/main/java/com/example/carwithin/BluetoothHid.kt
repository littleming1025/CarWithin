package com.example.carwithin

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 车把按键只可能走两条路：蓝牙 HID（仪表当键盘）或 PXC 反控帧。PXC 那条已经被入站普查证明
 * 不存在，于是唯一能继续查的就是 HID 链路本身：设备是不是真的“已连接”，还是只是“已配对”。
 * 已配对但未连接时，按多少下都到不了手机，重新配对/重连就能解决——这一点靠 InputDevice 清单
 * 看不出来（配对过的设备也会短暂留在清单里）。
 */
internal object BluetoothHid {
    const val PERMISSION = Manifest.permission.BLUETOOTH_CONNECT

    fun needsPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED

    fun describe(context: Context): String {
        if (needsPermission(context)) return "未授予「附近的设备 / 蓝牙」权限，读不到连接状态。点上面的按钮授权后再看。"
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return "这台手机没有蓝牙服务"
        val adapter = runCatching { manager.adapter }.getOrNull() ?: return "蓝牙适配器不可用"
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return "蓝牙未开启：仪表不可能作为 HID 键盘把按键送到手机"

        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val gatt = runCatching { manager.getConnectedDevices(BluetoothProfile.GATT).orEmpty() }.getOrDefault(emptyList())
        val gattServer = runCatching { manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).orEmpty() }.getOrDefault(emptyList())
        val connected = (gatt + gattServer).distinctBy { it.address }

        val builder = StringBuilder()
        builder.append("已配对 ").append(bonded.size).append(" 台，当前已连接 ").append(connected.size).append(" 台\n")
        bonded.forEach { device ->
            val name = device.name ?: device.address
            val live = connected.any { it.address == device.address }
            builder.append(if (live) "· 已连接  " else "· 仅配对  ").append(name)
            if (device.name?.contains("ZEEHO", true) == true) builder.append("  ★极核")
            builder.append('\n')
        }
        val zeeho = bonded.filter { it.name?.contains("ZEEHO", true) == true }
        when {
            zeeho.isEmpty() -> builder.append("结论：系统里没有 ZEEHO 蓝牙设备，说明仪表没和手机配对成 HID，按键不可能到手机。")
            zeeho.none { device -> connected.any { it.address == device.address } } ->
                builder.append("结论：ZEEHO 只是“已配对”，当前没有 HID 连接——这就是按键一个都收不到的原因。去系统蓝牙里先断开再重连（或删除后重新配对）仪表，再回来按车把键。")
            else -> builder.append("结论：ZEEHO 的 HID 连接在线。按键到底上报不上报，看「读取 HID 按键能力」的结果：声明 0 个按键＝仪表没把车把按键做成 HID 键；声明的全是媒体键＝事件走媒体会话（采集时会自动开启该通道）。另外注意，若仪表同时连着「蓝牙音频」通道，声音会走车机，可在系统蓝牙里关掉它的媒体音频。")
        }
        return builder.toString().trimEnd()
    }
}
