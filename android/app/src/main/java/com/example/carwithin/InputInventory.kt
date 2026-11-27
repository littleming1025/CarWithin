package com.example.carwithin

import android.view.InputDevice

/**
 * Snapshot of the input devices Android can actually see.
 *
 * This answers the one question the capture logs cannot: whether the handlebar joystick is
 * present as an input device on the phone at all. If no joystick/gamepad/DPAD device is listed
 * while the instrument is connected and mirroring, the cluster never forwards the joystick to
 * the phone, and no amount of key interception can capture it.
 */
internal object InputInventory {
    internal data class Entry(
        val id: Int,
        val name: String,
        val sources: Int,
        val kind: String,
        val descriptor: String,
    )

    fun entries(): List<Entry> = InputDevice.getDeviceIds().toList()
        .mapNotNull { id -> runCatching { InputDevice.getDevice(id) }.getOrNull() }
        .map { device ->
            Entry(
                id = device.id,
                name = device.name.orEmpty(),
                sources = device.sources,
                kind = kind(device.sources),
                descriptor = runCatching { device.descriptor }.getOrDefault(""),
            )
        }

    /**
     * Devices that can report a joystick / hat direction.
     *
     * SOURCE_DPAD (0x201) and SOURCE_GAMEPAD (0x401) both *include* the keyboard bit, so a plain
     * keyboard (0x101) satisfies a naive `sources and SOURCE_DPAD != 0` test. Every keyboard was
     * reported as a "pad" because of that. Compare against the full mask instead.
     */
    private fun isPad(sources: Int): Boolean =
        (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (sources and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD

    fun pads(): List<Entry> = entries().filter { isPad(it.sources) }

    /** Bluetooth HID / keyboard devices that look like the cluster's handlebar remote. */
    fun remoteKeyboards(): List<Entry> = entries().filter {
        it.sources and InputDevice.SOURCE_KEYBOARD != 0 &&
            (it.name.contains("ZEEHO", true) || it.name.contains("ZEEHOK", true))
    }

    private fun kind(sources: Int): String {
        val parts = ArrayList<String>(4)
        if (sources and InputDevice.SOURCE_JOYSTICK != 0) parts.add("摇杆")
        if (sources and InputDevice.SOURCE_GAMEPAD != 0) parts.add("手柄")
        if (sources and InputDevice.SOURCE_DPAD != 0) parts.add("方向键")
        if (sources and InputDevice.SOURCE_KEYBOARD != 0) parts.add("键盘")
        if (sources and InputDevice.SOURCE_TOUCHSCREEN != 0) parts.add("触摸屏")
        if (sources and InputDevice.SOURCE_MOUSE != 0) parts.add("鼠标")
        if (sources and InputDevice.SOURCE_ROTARY_ENCODER != 0) parts.add("旋钮")
        return if (parts.isEmpty()) "其他" else parts.joinToString("/")
    }

    /** Multi-line inventory used by the capture export and the diagnostics page. */
    fun describe(): String {
        val all = entries()
        val remotes = all.filter { isPad(it.sources) || it.name.contains("ZEEHO", true) }
        return buildString {
            append("输入设备 ").append(all.size).append(" 个，摇杆/方向键类 ")
                .append(all.count { isPad(it.sources) }).append(" 个，极核键盘类 ")
                .append(all.count { it.name.contains("ZEEHO", true) }).append(" 个\n")
            for (entry in all) {
                append("  #").append(entry.id).append(' ').append(entry.name)
                append(" · ").append(entry.kind)
                append(" · sources=0x").append(Integer.toHexString(entry.sources))
                if (remotes.any { it.id == entry.id }) append(" · ★按键候选")
                append('\n')
            }
        }
    }
}
