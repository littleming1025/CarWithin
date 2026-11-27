package com.example.carwithin

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Optional global hardware-key capture for ZEEHO key discovery.
 *
 * Activity.dispatchKeyEvent only sees keys while CarWithin has window focus. The AE4i joystick
 * may deliver its HID keys to CarWith or the system instead, so this service listens with
 * FLAG_REQUEST_FILTER_KEY_EVENTS while the user is capturing a key. It is strictly opt-in:
 * without the user enabling it in system accessibility settings, nothing is intercepted.
 */
class ZeehoKeyAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val handled = ProjectionService.instance?.onSystemKey(event, viaAccessibility = true)
            ?: run {
                ZeehoKeyCapture.noteKey(event, viaAccessibility = true)
                ZeehoKeyCapture.recordSystemKey(event)
            }
        // While capturing, swallow the key so BACK cannot leave CarWithin or stop projection.
        if (handled) return true
        if (ZeehoKeyCapture.state.value.active) return true
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    companion object {
        /** Real runtime state; the Secure setting alone can be stale. */
        @Volatile
        var connected: Boolean = false
            private set
    }
}
