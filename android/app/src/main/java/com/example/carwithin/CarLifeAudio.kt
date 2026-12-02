package com.example.carwithin

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays the media audio that CarWith sends on the CarLife MEDIA channel.
 *
 * CarWith reroutes every media stream into `AUDIO_DEVICE_OUT_REMOTE_SUBMIX` the moment a
 * projection session starts, then forwards the captured PCM to the head unit over the MEDIA
 * channel. The head unit is this app, and until now it read those frames and dropped them
 * (`// 本应用不转发音频，只做统计与丢弃`), which is exactly why sound disappeared on both ends:
 * the phone speaker was already muted by the reroute and nobody played the copy.
 *
 * So the fix is to play that stream here — this app *is* the head unit (第 ② 层), and the phone is
 * where that head unit physically lives. Which of the phone's sinks counts as "the car's speaker"
 * is the user's choice:
 *
 *  - [AudioRoute.SYSTEM]     -> follow the phone: Bluetooth audio if connected, else speaker;
 *  - [AudioRoute.PHONE]      -> force the built-in speaker;
 *  - [AudioRoute.BLUETOOTH]  -> prefer a connected Bluetooth sink (the instrument, once paired).
 *
 * There is deliberately no "instrument" route here: the cluster is 第 ③ 层 (a second hop that
 * re-casts what this head unit shows and plays), not one of this head unit's own speakers.
 *
 * Two things matter for audio quality and both are easy to get wrong:
 *
 *  1. The protocol reader must never block. Writing to an AudioTrack can block for tens of
 *     milliseconds; doing that on the MEDIA read thread stalls the socket and the phone drops
 *     audio, which sounds like crackle. Frames are queued here and written by one worker.
 *  2. The track must be created once and kept. Releasing and rebuilding it per route change or
 *     per frame produces clicks, and a leaked instance is torn down mid-stream.
 *
 * Format is not negotiated in the published protocol, so it is detected from the bytes: an ADTS
 * header means AAC (reported once instead of played as noise), anything else is treated as raw
 * 16-bit PCM at [SAMPLE_RATE] stereo.
 */
internal object CarLifeAudio {
    /**
     * CarWith 的媒体环回在系统里就是 44100Hz / 立体声 / 16bit（`dumpsys media.audio_flinger`
     * 里那条 AUDIO_DEVICE_IN_REMOTE_SUBMIX 的录音线程就是这个格式）。按 48kHz 播会让播放器
     * 比数据到达快 8.8%，缓冲被反复抽干，听起来就是持续刺啦与卡顿。
     */
    private const val SAMPLE_RATE = 44_100
    private const val CHANNELS = 2
    /** 大一点的抗抖动窗口：媒体帧到达间隔抖动时，先吃缓冲而不是发出断续的刺啦声。 */
    private const val QUEUE_LIMIT = 120
    private const val BUFFER_MULTIPLIER = 4
    /** 16bit 立体声的一帧是 4 字节；不足一帧的尾巴必须留到下一块，否则声道交替错乱。 */
    private const val FRAME_BYTES = 4
    /** 短视频的音块短而且间隔抖，攒到约 40ms 再一次写入，避免 AudioTrack 反复抽干。 */
    private const val WRITE_TARGET_BYTES = 7_056

    private var manager: AudioManager? = null
    private var report: ((String) -> Unit)? = null
    private var route: AudioRoute = AudioRoute.PHONE
    private var sink: AudioDeviceInfo? = null

    @Volatile private var running = false
    private var worker: Thread? = null
    private var track: AudioTrack? = null
    private var queue = LinkedBlockingQueue<ByteArray>(QUEUE_LIMIT)
    /** 只在播放线程访问：跨块的半帧字节与待写入缓冲。 */
    private var pending = ByteArray(0)

    // 诊断计数，供设置页与日志使用。
    @Volatile private var framesIn = 0L
    @Volatile private var bytesIn = 0L
    @Volatile private var framesOut = 0L
    @Volatile private var bytesOut = 0L
    @Volatile private var dropped = 0L
    @Volatile private var aacReported = false
    @Volatile private var failureReported = false
    @Volatile private var formatDecided = false
    @Volatile private var aacStream = false
    private var lastReportAt = 0L
    /** 上一份报告时的播放头位置，用来判断 AudioTrack 到底有没有在被混音器消费。 */
    @Volatile private var lastHeadFrames = 0L
    @Volatile private var lastHeadAt = 0L
    /** 最近一块 PCM 的峰值（0 = 静音，最大 32767），用来区分“没播放”和“在播静音”。 */
    @Volatile private var peak = 0

    fun isRunning(): Boolean = running

    /**
     * 已连接的蓝牙音频出口（仪表连上后它就是仪表喇叭）。没有就返回 null。
     *
     * 第 ③ 层要不要从手机出声，就看这个：有蓝牙音频出口时，声音跟着画面一起走仪表，
     * 手机外放自动安静；没有时仪表那边没有放声音的地方，只能仍由手机外放出声。
     */
    fun bluetoothSinkName(context: Context): String? {
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return null
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        val device = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: return null
        return device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "蓝牙音频"
    }

    fun start(context: Context, route: AudioRoute, log: (String) -> Unit) {
        report = log
        if (running) {
            // 已经在播：只有目标变了才需要重建播放器。
            if (this.route != route) setRoute(route)
            return
        }
        this.route = route
        manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
        if (manager == null) {
            log("音频：这台手机没有音频服务，媒体声音无法接管")
            return
        }
        framesIn = 0; bytesIn = 0; framesOut = 0; bytesOut = 0; dropped = 0
        aacReported = false; failureReported = false; lastReportAt = System.currentTimeMillis()
        formatDecided = false; aacStream = false
        queue = LinkedBlockingQueue(QUEUE_LIMIT)
        pending = ByteArray(0)
        running = true
        val thread = Thread({ pump() }, "carlife-audio")
        thread.isDaemon = true
        worker = thread
        thread.start()
        log("音频：已接管 CarLife 媒体通道，输出到" + targetName())
        refreshRouteLater()
    }

    /**
     * 让系统重建一次音频通路。
     *
     * CarWith 每轮投屏都会新建一条 remote-submix 环回；已经在播的 App 那条 AudioTrack 仍挂在
     * 上一轮的环回上，于是“点播放没声、切一首才有声”（切歌会重建音轨）。公开 API 里唯一能
     * 触发整条策略重算的手段是切换音频模式，这里在会话开始后做一次无声的来回切换。
     */
    private fun refreshRouteLater() {
        val manager = manager ?: return
        val bounce = Runnable {
            if (!running) return@Runnable
            runCatching {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                manager.mode = AudioManager.MODE_NORMAL
            }
            report?.invoke("音频：已请求系统重建音频通路（避免重新投屏后要点切歌才有声）")
        }
        Thread({
            runCatching { Thread.sleep(1_500) }
            if (running) bounce.run()
        }, "carlife-audio-bounce").apply { isDaemon = true }.start()
    }

    /** Route change while projecting: rebuild the track once so the new sink takes effect. */
    fun setRoute(route: AudioRoute) {
        if (this.route == route) return
        this.route = route
        if (!running) return
        // 让写入线程自己换轨，避免在别的线程上释放正在写的 AudioTrack。
        rebuild = true
        report?.invoke("音频：媒体通道输出改为" + targetName())
    }

    @Volatile private var rebuild = false

    fun stop(announce: Boolean = true) {
        if (!running) return
        running = false
        worker?.interrupt()
        worker = null
        release()
        queue.clear()
        if (announce) {
            report?.invoke(
                "音频：媒体通道已停止（收到 $framesIn 帧 / ${bytesIn / 1024} KiB，播出 $framesOut 帧 / ${bytesOut / 1024} KiB，丢弃 $dropped 帧）"
            )
        }
        report = null
        manager = null
    }

    /** 实际输出设备名（回退后），用于日志和设置页，避免“播出到仪表”但实际进了黑洞的误导。 */
    private fun actualSinkName(): String = sink?.productName?.toString()?.takeIf { it.isNotBlank() }
        ?: when {
            route == AudioRoute.BLUETOOTH -> "蓝牙音频设备（未找到，已回退手机外放）"
            else -> "手机外放"
        }

    private fun targetName(route: AudioRoute = this.route): String = when (route) {
        AudioRoute.PHONE -> "手机外放"
        AudioRoute.BLUETOOTH -> "蓝牙设备"
        AudioRoute.SYSTEM -> "跟随系统"
    }

    /** Called on the protocol thread: copy, enqueue, return immediately. */
    fun feed(data: ByteArray) {
        if (!running || data.isEmpty()) return
        // 只在第一帧判一次格式：PCM 里随机出现 0xFF 0xF? 的概率不低，逐帧判断会把正常
        // 音频当 AAC 丢掉，听起来就是偶发的一声“咔”。
        if (!formatDecided) {
            formatDecided = true
            if (isAdts(data)) {
                aacStream = true
                report?.invoke("音频：媒体通道是 AAC（ADTS），需要解码播放，先只记录不发声")
            }
        }
        if (aacStream) return
        framesIn++
        bytesIn += data.size
        peak = peakOf(data)
        if (!queue.offer(data)) {
            // 队列满说明播放跟不上；丢最旧的一帧，保持“最新优先”，不阻塞协议线程。
            if (queue.poll() != null) dropped++
            queue.offer(data)
        }
    }

    private fun pump() {
        while (running) {
            val chunk = try {
                // 短视频场景音块很小，等待时间给得长一点，攒够一批再写，减少 AudioTrack
                // 被反复抽干的机会；新块一到就立刻返回，不额外增加延迟。
                queue.poll(120, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                break
            }
            if (!running) break
            if (rebuild) {
                rebuild = false
                release()
                pending = ByteArray(0)
            }
            if (chunk != null) {
                pending = append(pending, chunk)
            } else if (pending.size < FRAME_BYTES) {
                continue
            }
            val usable = pending.size / FRAME_BYTES * FRAME_BYTES
            if (usable == 0) continue
            // 队列空了才把不足 40ms 的尾巴送出去，避免长期攒着造成明显延迟。
            val force = chunk == null || queue.isEmpty()
            if (!force && usable < WRITE_TARGET_BYTES) continue
            val out = track ?: create()
            if (out == null) continue
            val written = runCatching {
                out.write(pending, 0, usable, AudioTrack.WRITE_NON_BLOCKING)
            }.getOrDefault(-1)
            if (written < 0) {
                if (!failureReported) {
                    failureReported = true
                    report?.invoke("音频：写入播放器失败（$written），媒体声音没有出口")
                }
                continue
            }
            framesOut++
            bytesOut += written
            pending = if (written < pending.size) pending.copyOfRange(written, pending.size) else ByteArray(0)
            reportIfDue()
        }
    }

    private fun append(head: ByteArray, tail: ByteArray): ByteArray {
        if (head.isEmpty()) return tail
        val result = ByteArray(head.size + tail.size)
        System.arraycopy(head, 0, result, 0, head.size)
        System.arraycopy(tail, 0, result, head.size, tail.size)
        return result
    }

    private fun reportIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastReportAt >= 20_000) {
            lastReportAt = now
            val out = track
            val head = runCatching { out?.playbackHeadPosition?.toLong() ?: -1L }.getOrDefault(-1L)
            val playing = runCatching { out?.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
            val underruns = runCatching { out?.underrunCount ?: -1 }.getOrDefault(-1)
            val elapsed = if (lastHeadAt > 0) (now - lastHeadAt) / 1000.0 else 0.0
            val advanced = if (lastHeadFrames >= 0 && head >= 0) head - lastHeadFrames else -1
            lastHeadFrames = head
            lastHeadAt = now
            report?.invoke(
                "音频：播出 $framesOut 批 / ${bytesOut / 1024} KiB 到" + actualSinkName() +
                    "（收到 $framesIn 块，丢弃 $dropped 块）" +
                    " · 播放头 $head" +
                    (if (advanced >= 0 && elapsed > 0)
                        "（${"%.0f".format(advanced / elapsed)} 帧/秒）" else "") +
                    " · 状态" + (if (playing) "播放中" else "已暂停") +
                    " · 欠载 $underruns · 峰值 $peak"
            )
        }
    }

    /** 16bit PCM 的峰值绝对值，静音流会一直是 0（用来区分“没放出去”和“本来就是静音”）。 */
    private fun peakOf(data: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < data.size) {
            val value = (data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)
            val magnitude = if (value >= 0) value else -value
            if (magnitude > max) {
                max = magnitude
                if (max >= 32767) break
            }
            i += 2
        }
        return max
    }

    /**
     * 造一条和媒体通道完全同规格的音轨（同样的 usage、采样率、缓冲、出口）。
     *
     * <p>「试听」和正式播放共用这一条路径，否则试听能响、投屏不响时就没法判断问题在哪一段。
     */
    private fun newTrack(manager: AudioManager, minBuffer: Int, route: AudioRoute): AudioTrack? =
        runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        // CarWith 的媒体抓取是「全量回环」：本机播出去的这一轨如果也被它抓走，
                        // 就会回到 MEDIA 通道再播一次，听起来正是断续与刺啦。禁止被捕获即可断开环路。
                        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                // 4 倍最小缓冲（约 320ms）：媒体帧按 40ms 一块到达，这个深度足够吃抖动，
                // 又不会像之前 24 倍（1.9 秒）那样把声音拖到画面后面一大截。
                .setBufferSizeInBytes(minBuffer * BUFFER_MULTIPLIER)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()?.also { built ->
            pickSink(manager, route)?.let { device ->
                // 每轨的 preferredDevice 是唯一不需要特权的路由覆盖手段；不设就会跟媒体策略一起
                // 被 CarWith 的 remote-submix 改道吃掉。
                runCatching { built.preferredDevice = device }
            }
        }

    private fun create(): AudioTrack? {
        val manager = manager ?: return null
        val minBuffer = runCatching {
            AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }.getOrDefault(0)
        if (minBuffer <= 0) {
            if (!failureReported) {
                failureReported = true
                report?.invoke("音频：这台手机不支持 44.1kHz 立体声 PCM 输出")
            }
            return null
        }
        val built = newTrack(manager, minBuffer, route)
        if (built == null) {
            if (!failureReported) {
                failureReported = true
                report?.invoke("音频：创建播放器失败，媒体声音没有出口")
            }
            return null
        }
        sink = pickSink(manager, route)
        val playing = runCatching { built.play() }.isSuccess &&
            runCatching { built.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
        track = built
        lastHeadFrames = 0
        lastHeadAt = System.currentTimeMillis()
        val routed = runCatching { built.routedDevice }.getOrNull()
        report?.invoke(
            "音频：播放器就绪 ${SAMPLE_RATE}Hz/${CHANNELS}声道/16bit，缓冲 " +
                runCatching { built.bufferSizeInFrames }.getOrDefault(0) + " 帧，输出" +
                (routed?.productName?.toString()?.takeIf { it.isNotBlank() } ?: actualSinkName()) +
                (if (playing) "" else "（未能进入播放状态）")
        )
        return built
    }

    /**
     * 试听一声（1.5 秒 440Hz），走的是和媒体通道一模一样的音轨。
     *
     * <p>它是排查「投屏没声音」最快的分界线：
     * 有声音 → 输出通路没问题，问题在送来的数据（静音/格式）；
     * 没声音 → 手机这一段输出（音量、路由、喇叭）本身就没出声，跟 CarLife 无关。
     */
    fun playTestTone(context: Context, route: AudioRoute, log: (String) -> Unit) {
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
        if (manager == null) {
            log("试听：这台手机没有音频服务")
            return
        }
        Thread({
            val minBuffer = runCatching {
                AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            }.getOrDefault(0)
            val tone = if (minBuffer > 0) newTrack(manager, minBuffer, route) else null
            if (tone == null) {
                log("试听：播放器创建失败，说明手机这边没法输出 " + SAMPLE_RATE + "Hz 立体声")
                return@Thread
            }
            val frames = (SAMPLE_RATE * 1.5f).toInt()
            val fade = (SAMPLE_RATE * 0.04f).toInt().coerceAtLeast(1)
            val pcm = ByteArray(frames * FRAME_BYTES)
            for (i in 0 until frames) {
                // 两头各 40ms 淡入淡出，避免起停的爆音被误当成"没声"。
                val envelope = minOf(1f, i / fade.toFloat(), (frames - 1 - i) / fade.toFloat())
                val value = (kotlin.math.sin(2.0 * Math.PI * 440.0 * i / SAMPLE_RATE) *
                    0.4 * envelope * 32767).toInt()
                pcm[i * 4] = (value and 0xFF).toByte()
                pcm[i * 4 + 1] = ((value shr 8) and 0xFF).toByte()
                pcm[i * 4 + 2] = pcm[i * 4]
                pcm[i * 4 + 3] = pcm[i * 4 + 1]
            }
            val started = runCatching { tone.play() }.isSuccess
            val written = runCatching { tone.write(pcm, 0, pcm.size) }.getOrDefault(-1)
            val routed = runCatching { tone.routedDevice }.getOrNull()
            Thread.sleep(400)
            runCatching { tone.stop() }
            runCatching { tone.release() }
            log(
                "试听：已放 1.5 秒 440Hz（" + targetName(route) + "，出口 " +
                    (routed?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "未知") +
                    "，写入 $written 字节" + (if (started) "" else "，播放器没能启动") + "）" +
                    "；听见了说明本机输出通路正常，听不见就是手机音量/路由/喇叭这一段的问题"
            )
        }, "carlife-tone").apply { isDaemon = true }.start()
    }

    /**
     * 一定要挑到一个真实 sink，绝不因为「目标设备没连」就让声音进黑洞。
     *
     * 这台「车机」是手机模拟的，声音最终必须从手机的某个喇叭出来。蓝牙没连时一律回退
     * 内置扬声器——这正是用户说的「车机端的声音实际还是从手机发出」。
     */
    private fun pickSink(manager: AudioManager, route: AudioRoute = this.route): AudioDeviceInfo? {
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        val speaker = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val bluetooth = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        return when (route) {
            // 「跟随系统」：车机喇叭跟着手机走——有蓝牙音频就给它，没有就外放。
            AudioRoute.SYSTEM, AudioRoute.BLUETOOTH -> bluetooth ?: speaker
            AudioRoute.PHONE -> speaker
        }
    }

    private fun release() {
        val out = track
        track = null
        sink = null
        if (out != null) {
            runCatching { out.pause() }
            runCatching { out.flush() }
            runCatching { out.release() }
        }
    }

    /** AAC in an ADTS wrapper: 12 sync bits. Playing that as PCM is just noise. */
    private fun isAdts(data: ByteArray): Boolean {
        if (data.size < 2) return false
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xF0) == 0xF0
    }

    /** Diagnostics for the settings page and the exported log. */
    fun snapshot(): String = buildString {
        append("媒体通道路由：").append(targetName())
        append("，状态：").append(if (running) "接管中" else "未接管")
        if (framesIn > 0 || framesOut > 0) {
            append("\n媒体通道：收到 ").append(framesIn).append(" 帧 / ").append(bytesIn / 1024).append(" KiB")
            append("，播出 ").append(framesOut).append(" 帧 / ").append(bytesOut / 1024).append(" KiB")
            if (dropped > 0) append("，丢弃 ").append(dropped).append(" 帧")
        }
        sink?.let { append("\n实际输出设备：").append(it.productName) }
    }
}
