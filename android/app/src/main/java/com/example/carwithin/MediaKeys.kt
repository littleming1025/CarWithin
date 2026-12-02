package com.example.carwithin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.media.session.MediaSession
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent

/**
 * The channel that normal key capture cannot see.
 *
 * A Bluetooth remote that declares consumer-control usages (play/pause, next/prev, volume) never
 * produces a KeyEvent for an Activity, and accessibility services do not get them either: Android
 * routes them to the media session stack and to the audio service. Both of our counters were
 * exactly 0, which is what this looks like. Holding an active MediaSession makes us the receiver
 * for those keys, and a volume observer catches the volume pair.
 */
internal object MediaKeys {
    private var session: MediaSession? = null
    private var observer: ContentObserver? = null
    private var context: Context? = null
    private var volumes: IntArray? = null

    private val streams = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_RING,
        AudioManager.STREAM_ALARM,
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_SYSTEM,
        AudioManager.STREAM_VOICE_CALL,
    )

    fun isRunning(): Boolean = session != null

    fun start(context: Context) {
        if (session != null) return
        val app = context.applicationContext
        this.context = app
        val media = MediaSession(app, "CarWithinKeyCapture")
        media.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val event = mediaButtonIntent.keyEvent()
                if (event == null) return super.onMediaButtonEvent(mediaButtonIntent)
                ZeehoKeyCapture.noteMediaKey(event, "媒体会话")
                // 采集按键时吞掉；平时让媒体键继续控制当前播放器。
                if (ZeehoKeyCapture.state.value.active) return true
                return MediaControl.handle(app, event)
            }
        }, Handler(Looper.getMainLooper()))
        media.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        media.isActive = true
        session = media
        watchVolume(app)
    }

    fun stop() {
        session?.isActive = false
        session?.release()
        session = null
        observer?.let { runCatching { context?.contentResolver?.unregisterContentObserver(it) } }
        observer = null
        volumes = null
    }

    fun toggle(context: Context): Boolean {
        if (isRunning()) stop() else start(context)
        return isRunning()
    }

    private fun watchVolume(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        volumes = snapshot(audio)
        val watcher = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                val before = volumes ?: return
                val now = snapshot(audio)
                before.indices.forEach { index ->
                    val from = before[index]
                    val to = now.getOrNull(index) ?: from
                    if (from != to) {
                        ZeehoKeyCapture.noteVolumeChange(streamName(streams[index]), from, to)
                    }
                }
                volumes = now
            }
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, watcher)
        observer = watcher
    }

    private fun streamName(stream: Int): String = when (stream) {
        AudioManager.STREAM_MUSIC -> "媒体"
        AudioManager.STREAM_RING -> "铃声"
        AudioManager.STREAM_ALARM -> "闹钟"
        AudioManager.STREAM_NOTIFICATION -> "通知"
        AudioManager.STREAM_SYSTEM -> "系统"
        AudioManager.STREAM_VOICE_CALL -> "通话"
        else -> "流$stream"
    }

    private fun snapshot(audio: AudioManager): IntArray =
        IntArray(streams.size) { index ->
            runCatching { audio.getStreamVolume(streams[index]) }.getOrDefault(0)
        }
}

/** Fallback path: some stacks deliver the media key as the legacy ordered broadcast. */
class MediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val event = intent.keyEvent() ?: return
        ZeehoKeyCapture.noteMediaKey(event, "媒体广播")
    }
}

internal fun Intent.keyEvent(): KeyEvent? =
    if (Build.VERSION.SDK_INT >= 33) {
        getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(Intent.EXTRA_KEY_EVENT)
    }
