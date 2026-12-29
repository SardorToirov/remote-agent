package uz.remote.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null

        fun isEnabled(ctx: Context): Boolean {
            val expected = ComponentName(ctx, RemoteAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Maxsus event o'qish shart emas
    }

    override fun onInterrupt() {
        // Hech narsa qilinmaydi
    }

    fun performTap(normX: Float, normY: Float): Boolean {
        val dm = resources.displayMetrics
        val x = normX.coerceIn(0f, 1f) * dm.widthPixels
        val y = normY.coerceIn(0f, 1f) * dm.heightPixels

        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val dm = resources.displayMetrics
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * dm.widthPixels, y1.coerceIn(0f, 1f) * dm.heightPixels)
            lineTo(x2.coerceIn(0f, 1f) * dm.widthPixels, y2.coerceIn(0f, 1f) * dm.heightPixels)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(80L, 2000L))
            )
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun performKey(action: String): Boolean = when (action) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        else -> false
    }
}
