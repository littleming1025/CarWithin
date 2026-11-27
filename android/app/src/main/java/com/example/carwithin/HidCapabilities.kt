package com.example.carwithin

import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File

/**
 * What the cluster's Bluetooth HID device *declares*, as opposed to what it actually sends.
 *
 * Android gives every input device a key capability bitmap in sysfs. If the AE4i's handlebar
 * remote declares no keys at all, no key interception can ever work and the answer is "firmware
 * does not report". If it declares consumer-control keys (PLAYPAUSE / NEXTSONG / VOLUMEUP …),
 * then the events never reach an Activity or an accessibility service — they are routed to the
 * media session / audio service — which is exactly why both counters stayed at 0.
 *
 * Everything here is read-only: /proc/bus/input/devices and sysfs capabilities.
 */
internal object HidCapabilities {
    private const val PROC = "/proc/bus/input/devices"

    fun describe(): String {
        val out = StringBuilder()
        val devices = entries()
        if (devices.isEmpty()) {
            out.append("系统里找不到名称含 ZEEHO 的输入设备。仪表当前没有作为 HID 键盘连上手机，")
                .append("所以按键不可能有任何事件（先去系统蓝牙重连 ZEEHOK1 那台）。\n")
            return out.toString()
        }
        for (device in devices) {
            out.append(device.name).append("（id=").append(device.id)
                .append("，sources=0x").append(Integer.toHexString(device.sources)).append("）\n")
            out.append(device.body.trimEnd()).append('\n')
        }
        out.append(verdict())
        return out.toString().trimEnd()
    }

    private data class Entry(val id: Int, val name: String, val sources: Int, val body: String)

    private fun entries(): List<Entry> = InputDevice.getDeviceIds().toList()
        .mapNotNull { id -> runCatching { InputDevice.getDevice(id) }.getOrNull() }
        .filter { it.name?.contains("ZEEHO", true) == true }
        .map { device ->
            Entry(device.id, device.name.orEmpty(), device.sources, body(device))
        }

    /**
     * `InputDevice.hasKeys` is the only key-capability query that survives SELinux (proc and sysfs
     * are both unreadable to an app on this ROM), and it is authoritative: it reports the exact
     * Android key codes the device can produce.
     */
    private fun declaredKeys(device: InputDevice): List<Int>? {
        if (Build.VERSION.SDK_INT < 31) return null
        val max = runCatching { KeyEvent.getMaxKeyCode() }.getOrDefault(300)
        val codes = (1..max).toList()
        val supported = runCatching { device.hasKeys(*codes.toIntArray()) }.getOrNull() ?: return null
        return codes.filterIndexed { index, _ -> supported.getOrNull(index) == true }
    }

    /** Public-API part plus whatever sysfs will tell us about the same device. */
    private fun body(device: InputDevice): String = buildString {
        val axes = listOf(
            MotionEvent.AXIS_X, MotionEvent.AXIS_Y,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y,
            MotionEvent.AXIS_RX, MotionEvent.AXIS_RY,
        )
        val declared = axes.filter { runCatching { device.getMotionRange(it) != null }.getOrDefault(false) }
        append("  坐标轴：").append(if (declared.isEmpty()) "无（纯按键设备）"
            else declared.joinToString(" ") { MotionEvent.axisToString(it) }).append('\n')
        append("  键盘类型：").append(
            if (device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC) "全键盘"
            else "非字母键盘（媒体键/小键盘）"
        ).append('\n')

        val keys = declaredKeys(device)
        when {
            keys == null -> append("  声明按键：无法查询（需要 Android 12+）\n")
            keys.isEmpty() -> append("  声明按键：0 个 —— 设备接上了，但没有声明任何按键\n")
            else -> {
                append("  声明按键：").append(keys.size).append(" 个\n")
                append("  ").append(keys.take(28).joinToString("、") { "$it ${KeyEvent.keyCodeToString(it)}" })
                if (keys.size > 28) append(" …（其余 ").append(keys.size - 28).append(" 个）")
                append('\n')
            }
        }

        val sysfs = sysfsKeys(device.name.orEmpty())
        if (sysfs != null) {
            append("  sysfs 按键位图：").append(sysfs.ifEmpty { "空" }).append('\n')
        }
        val block = procBlock(device.name.orEmpty())
        if (block != null) append("  驱动句柄：").append(block.handlers.ifEmpty { "未知" }).append('\n')
    }

    /** Tries the class path used by most kernels; null when the ROM blocks sysfs as well. */
    private fun sysfsKeys(name: String): String? {
        val dirs = runCatching { File("/sys/class/input").listFiles() }.getOrNull() ?: return null
        for (dir in dirs.orEmpty()) {
            val candidateName = runCatching { File(dir, "name").readText().trim() }.getOrNull() ?: continue
            if (!candidateName.equals(name, ignoreCase = true)) continue
            val raw = runCatching { File(dir, "device/capabilities/key").readText().trim() }.getOrNull()
                ?: runCatching { File(dir, "capabilities/key").readText().trim() }.getOrNull()
                ?: return null
            return raw
        }
        return null
    }

    private data class Block(
        val name: String,
        val handlers: String,
        val keyRaw: String,
        val evRaw: String,
    )

    /** Parses the blank-line separated blocks of /proc/bus/input/devices. */
    private fun procBlock(name: String): Block? {
        val text = runCatching { File(PROC).readText() }.getOrNull() ?: return null
        var handlers = ""
        var keyRaw = ""
        var evRaw = ""
        var current = ""
        var matched = false
        for (line in text.lineSequence()) {
            if (line.isBlank()) {
                if (matched) return Block(current, handlers, keyRaw, evRaw)
                handlers = ""; keyRaw = ""; evRaw = ""; matched = false
                continue
            }
            when {
                line.startsWith("N: Name=") -> {
                    current = line.removePrefix("N: Name=").trim().trim('"')
                    matched = current.equals(name, ignoreCase = true)
                }
                matched && line.startsWith("H: Handlers=") -> handlers = line.removePrefix("H: Handlers=").trim()
                matched && line.startsWith("B: KEY=") -> keyRaw = line.removePrefix("B: KEY=").trim()
                matched && line.startsWith("B: EV=") -> evRaw = line.removePrefix("B: EV=").trim()
            }
        }
        return if (matched) Block(current, handlers, keyRaw, evRaw) else null
    }

    /**
     * sysfs prints a key bitmap as whitespace-separated 64-bit words, most significant first.
     * Code N therefore lives in word `size-1-N/64`, bit `N%64`.
     */
    private fun decodeBitmap(raw: String): List<Int> {
        val words = raw.split(' ', '\t', '\n').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val codes = ArrayList<Int>()
        for ((index, word) in words.withIndex()) {
            val value = runCatching { word.toLong(16) }.getOrNull() ?: continue
            if (value == 0L) continue
            val base = (words.size - 1 - index) * 64
            for (bit in 0 until 64) {
                if (value shr bit and 1L == 1L) codes.add(base + bit)
            }
        }
        return codes.sorted()
    }

    private fun name(code: Int): String = KEY_NAMES[code] ?: "code=$code"

    /** Reads the declared keys of every ZEEHO device and turns them into a conclusion. */
    private fun verdict(): String {
        val devices = InputDevice.getDeviceIds().toList()
            .mapNotNull { id -> runCatching { InputDevice.getDevice(id) }.getOrNull() }
            .filter { it.name?.contains("ZEEHO", true) == true }
        if (devices.isEmpty()) return ""
        val codes = devices.flatMap { declaredKeys(it).orEmpty() }.distinct().sorted()
        if (codes.isEmpty()) {
            return "结论：设备已连接，但没有声明任何按键（声明按键 0 个）。" +
                "仪表只是作为蓝牙设备挂在系统里，车把按键根本没有作为 HID 键盘上报——手机端无从截获。\n"
        }
        val media = codes.filter { isConsumer(it) }
        val plain = codes.filterNot { isConsumer(it) }
        return when {
            plain.isEmpty() ->
                "结论：设备声明的 ${codes.size} 个键全是媒体/消费类（" +
                    codes.take(10).joinToString("、") { KeyEvent.keyCodeToString(it) } +
                    "）。这类键不走 Activity、不走无障碍，只发给媒体会话与音频服务——这正是两边都是 0 的原因。" +
                    "采集时已自动开启「媒体键通道」，请在暂停音乐后重按一次。\n"
            media.isEmpty() ->
                "结论：设备声明的都是普通按键（" +
                    plain.take(10).joinToString("、") { KeyEvent.keyCodeToString(it) } +
                    "）。既然普通键也没到达应用窗口与无障碍，说明上报在系统层被投屏/蓝牙栈截走了。\n"
            else ->
                "结论：既有普通按键（" + plain.take(8).joinToString("、") { KeyEvent.keyCodeToString(it) } +
                    "）也有媒体键（" + media.take(8).joinToString("、") { KeyEvent.keyCodeToString(it) } +
                    "）。普通键应能在焦点窗口或无障碍里看到；媒体键要走媒体会话。\n"
        }
    }

    /** Android key codes that only the media/volume path can deliver. */
    private fun isConsumer(code: Int): Boolean = when (code) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_MUTE, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_MUSIC, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_ASSIST,
        -> true
        else -> false
    }

    /** Linux consumer-control usage range plus the volume/power keys the handlebar may reuse. */
    private val CONSUMER_KEYS = setOf(
        113, 114, 115, 116, 119, 128, 139, 142, 152, 158, 163, 164, 165, 166, 167, 168, 169,
        171, 172, 173, 174, 175, 176, 177, 178, 200, 201, 207, 208, 212, 217, 224, 225, 226,
        227, 240, 248,
    )

    private val KEY_NAMES: Map<Int, String> = buildMap {
        val rows = listOf(
            1 to "ESC", 2 to "1", 3 to "2", 4 to "3", 5 to "4", 6 to "5", 7 to "6", 8 to "7",
            9 to "8", 10 to "9", 11 to "0", 12 to "MINUS", 13 to "EQUAL", 14 to "BACKSPACE",
            15 to "TAB", 16 to "Q", 17 to "W", 18 to "E", 19 to "R", 20 to "T", 21 to "Y",
            22 to "U", 23 to "I", 24 to "O", 25 to "P", 26 to "LEFTBRACE", 27 to "RIGHTBRACE",
            28 to "ENTER", 29 to "LEFTCTRL", 30 to "A", 31 to "S", 32 to "D", 33 to "F",
            34 to "G", 35 to "H", 36 to "J", 37 to "K", 38 to "L", 39 to "SEMICOLON",
            40 to "APOSTROPHE", 41 to "GRAVE", 42 to "LEFTSHIFT", 43 to "BACKSLASH",
            44 to "Z", 45 to "X", 46 to "C", 47 to "V", 48 to "B", 49 to "N", 50 to "M",
            51 to "COMMA", 52 to "DOT", 53 to "SLASH", 54 to "RIGHTSHIFT", 55 to "KPASTERISK",
            56 to "LEFTALT", 57 to "SPACE", 58 to "CAPSLOCK", 59 to "F1", 60 to "F2",
            61 to "F3", 62 to "F4", 63 to "F5", 64 to "F6", 65 to "F7", 66 to "F8",
            67 to "F9", 68 to "F10", 69 to "NUMLOCK", 70 to "SCROLLLOCK", 71 to "KP7",
            72 to "KP8", 73 to "KP9", 74 to "KPMINUS", 75 to "KP4", 76 to "KP5", 77 to "KP6",
            78 to "KPPLUS", 79 to "KP1", 80 to "KP2", 81 to "KP3", 82 to "KP0", 83 to "KPDOT",
            87 to "F11", 88 to "F12", 96 to "KPENTER", 97 to "RIGHTCTRL", 98 to "KPSLASH",
            99 to "SYSRQ", 100 to "RIGHTALT", 102 to "HOME", 103 to "UP", 104 to "PAGEUP",
            105 to "LEFT", 106 to "RIGHT", 107 to "END", 108 to "DOWN", 109 to "PAGEDOWN",
            110 to "INSERT", 111 to "DELETE", 113 to "MUTE", 114 to "VOLUMEDOWN",
            115 to "VOLUMEUP", 116 to "POWER", 119 to "PAUSE", 125 to "LEFTMETA",
            126 to "RIGHTMETA", 127 to "COMPOSE", 128 to "STOP", 129 to "AGAIN",
            130 to "PROPS", 131 to "UNDO", 132 to "FRONT", 133 to "COPY", 134 to "OPEN",
            135 to "PASTE", 136 to "FIND", 137 to "CUT", 138 to "HELP", 139 to "MENU",
            140 to "CALC", 141 to "SETUP", 142 to "SLEEP", 143 to "WAKEUP", 150 to "WWW",
            152 to "COFFEE", 154 to "CYCLEWINDOWS", 155 to "MAIL", 156 to "BOOKMARKS",
            157 to "COMPUTER", 158 to "BACK", 159 to "FORWARD", 161 to "EJECTCD",
            163 to "NEXTSONG", 164 to "PLAYPAUSE", 165 to "PREVIOUSSONG", 166 to "STOPCD",
            167 to "RECORD", 168 to "REWIND", 169 to "PHONE", 170 to "ISO", 171 to "CONFIG",
            172 to "HOMEPAGE", 173 to "REFRESH", 174 to "EXIT", 175 to "MOVE", 176 to "EDIT",
            177 to "SCROLLUP", 178 to "SCROLLDOWN", 183 to "F13", 184 to "F14", 185 to "F15",
            186 to "F16", 187 to "F17", 188 to "F18", 189 to "F19", 190 to "F20", 191 to "F21",
            192 to "F22", 193 to "F23", 194 to "F24", 200 to "PLAYCD", 201 to "PAUSECD",
            205 to "SUSPEND", 206 to "CLOSE", 207 to "PLAY", 208 to "FASTFORWARD",
            209 to "BASSBOOST", 210 to "PRINT", 212 to "CAMERA", 213 to "SOUND",
            214 to "QUESTION", 215 to "EMAIL", 216 to "CHAT", 217 to "SEARCH",
            218 to "CONNECT", 224 to "BRIGHTNESSDOWN", 225 to "BRIGHTNESSUP",
            226 to "MEDIA", 227 to "SWITCHVIDEOMODE", 228 to "KBDILLUMTOGGLE",
            229 to "KBDILLUMDOWN", 230 to "KBDILLUMUP", 231 to "SEND", 232 to "REPLY",
            233 to "FORWARDMAIL", 234 to "SAVE", 235 to "DOCUMENTS", 236 to "BATTERY",
            237 to "BLUETOOTH", 238 to "WLAN", 240 to "UNKNOWN", 241 to "VIDEO_NEXT",
            242 to "VIDEO_PREV", 243 to "BRIGHTNESS_CYCLE", 244 to "BRIGHTNESS_AUTO",
            245 to "DISPLAY_OFF", 246 to "WWAN", 247 to "RFKILL", 248 to "MICMUTE",
        )
        rows.forEach { (code, label) -> put(code, label) }
    }
}
