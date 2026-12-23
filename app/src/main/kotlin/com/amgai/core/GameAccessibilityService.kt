package com.amgai.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.amgai.aicore.ActionType
import com.amgai.gamecore.ControlBinding

/**
 * AccessibilityService providing:
 *  - Automatic foreground game detection routed into GamePluginRegistry.
 *  - Gesture dispatch (tap/swipe/hold) mapped through learned per-game ControlBindings.
 * Strictly requires explicit user enablement in Android Accessibility settings.
 */
class GameAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GameAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AmgaiRuntime.accessibilityConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName || pkg.startsWith("com.android.systemui")) return
        val plugin = AmgaiRuntime.pluginRegistry.detectOrCreate(pkg)
        if (AmgaiRuntime.status.activeGameId != plugin.gameId) {
            AmgaiRuntime.updateStatus {
                it.copy(
                    activeGameId = plugin.gameId,
                    activeGameName = plugin.displayName
                )
            }
        }
    }

    override fun onInterrupt() {
        AmgaiRuntime.accessibilityConnected = false
    }

    override fun onDestroy() {
        instance = null
        AmgaiRuntime.accessibilityConnected = false
        super.onDestroy()
    }

    fun dispatchAction(action: ActionType, binding: ControlBinding): Boolean {
        val dm = resources.displayMetrics
        val x0 = (binding.normX * dm.widthPixels).coerceIn(10f, (dm.widthPixels - 10).toFloat())
        val y0 = (binding.normY * dm.heightPixels).coerceIn(10f, (dm.heightPixels - 10).toFloat())
        val x1 = ((binding.normX + binding.swipeDx) * dm.widthPixels).coerceIn(10f, (dm.widthPixels - 10).toFloat())
        val y1 = ((binding.normY + binding.swipeDy) * dm.heightPixels).coerceIn(10f, (dm.heightPixels - 10).toFloat())

        val path = Path().apply {
            moveTo(x0, y0)
            if (x1 != x0 || y1 != y0) lineTo(x1, y1)
        }
        val duration = binding.holdMs.coerceIn(40L, 600L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }
}
