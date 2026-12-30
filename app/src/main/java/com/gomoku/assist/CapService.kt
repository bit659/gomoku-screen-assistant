package com.gomoku.assist

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class CapService : AccessibilityService() {

    companion object {
        @Volatile
        var connected = false
            private set

        @Volatile
        private var inst: CapService? = null

        fun isReady(): Boolean = connected && inst != null

        /** 在屏幕坐标 (x,y) 注入一次短促点击 */
        fun tapAt(x: Float, y: Float): Boolean = strokeAt(listOf(x to y), 40L)

        /** 全局「返回」：误点进广告落地页时退回来（v1.8.7） */
        fun back(): Boolean {
            val s = inst ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) return false
            return try {
                s.performGlobalAction(GLOBAL_ACTION_BACK)
            } catch (t: Throwable) {
                false
            }
        }

        fun strokeAt(points: List<Pair<Float, Float>>, durationMs: Long): Boolean {
            val s = inst ?: return false
            if (points.isEmpty()) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            return try {
                val path = Path().apply {
                    moveTo(points[0].first, points[0].second)
                    for (i in 1 until points.size) lineTo(points[i].first, points[i].second)
                }
                val dur = durationMs.coerceIn(16L, 2000L)
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, dur))
                    .build()
                s.dispatchGesture(g, null, null)
            } catch (t: Throwable) {
                false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        inst = this
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        connected = false
        inst = null
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        inst = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        inst = null
        super.onDestroy()
    }
}