package com.sonarsense

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * Performs swipes on behalf of the sonar so air gestures can scroll any app.
 * It never reads screen content (canRetrieveWindowContent = false).
 */
class ScrollAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() { instance = this }
    override fun onUnbind(intent: Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /**
     * Scrolls content by roughly [px] pixels. Positive = reveal content further down
     * (finger swipes up). [fling] uses a fast swipe so lists keep gliding.
     */
    fun scroll(px: Float, fling: Boolean) {
        val dm = resources.displayMetrics
        val h = dm.heightPixels.toFloat()
        val len = px.coerceIn(-h * 0.6f, h * 0.6f)
        if (kotlin.math.abs(len) < 4f) return
        val x = dm.widthPixels / 2f
        val path = Path().apply {
            moveTo(x, h / 2 + len / 2)
            lineTo(x, h / 2 - len / 2)
        }
        // Slow strokes scroll exactly by their length; fast strokes fling.
        val duration = if (fling) 90L else 260L
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        dispatchGesture(g, null, null)
    }

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

    companion object {
        @Volatile var instance: ScrollAccessibilityService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.endsWith(ScrollAccessibilityService::class.java.name) }
        }

        fun openSettings(ctx: Context) =
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
