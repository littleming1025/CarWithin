package com.example.carwithin

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent

/**
 * 非 root 的媒体播放控制。
 *
 * 微信/QQ 音乐等 App 都会注册媒体会话，系统把 MEDIA_BUTTON 按键交给当前活跃的播放器。
 * `AudioManager.dispatchMediaKeyEvent()` 是公开 API，等价于按了一下蓝牙耳机上的播放键，
 * 不需要 root、不需要无障碍，也不需要我们自己拿到播放器的 Binder。
 */
internal object MediaControl {
    private var lastDispatchAt = 0L
    private var lastDispatchKey = 0

    fun playPause(context: Context) = send(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    fun next(context: Context) = send(context, KeyEvent.KEYCODE_MEDIA_NEXT)
    fun previous(context: Context) = send(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)

    /** 把仪表发来的媒体键转交给当前播放器；返回 true 表示已经处理。 */
    fun handle(context: Context, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> KeyEvent.KEYCODE_MEDIA_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        // dispatchMediaKeyEvent 可能让本机活跃会话再次收到同一个键；短时间内忽略回声即可。
        if (key == lastDispatchKey && System.currentTimeMillis() - lastDispatchAt < 350) return true
        send(context, key)
        return true
    }

    private fun send(context: Context, keyCode: Int) {
        val audio = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return
        lastDispatchKey = keyCode
        lastDispatchAt = System.currentTimeMillis()
        val now = android.os.SystemClock.uptimeMillis()
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }
}
