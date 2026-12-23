package com.amgai.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.amgai.aicore.ActionType
import com.amgai.gamecore.ControlBinding

/**
 * AccessibilityService providing:
 *  - Automatic foreground game detection routed into GamePluginRegistry & AmgaiRuntime.
 *  - Gesture dispatch (tap/swipe/hold) mapped through learned per-game ControlBindings
 *    with an in-flight guard so overlapping gestures do not cancel each other.
 * Strictly requires explicit user enablement in Android Accessibility settings.
 */
class GameAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GameAccessibilityService? = null
            private set

        @Volatile
        var lastForegroundPackage: String? = null
            private set

        @Volatile
        var isGestureInFlight: Boolean = false
            private set

        @Volatile
        var lastGestureCompleted: Boolean = true
            private set

        @Volatile
        var totalDispatchedGestures: Long = 0L
            private set
    }

    private val callbackHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AmgaiRuntime.accessibilityConnected = true
        AmgaiRuntime.updateStatus { it }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isBlank()) return
        lastForegroundPackage = pkg

        // Ignore system UI, soft keyboards, and launchers for game profile switching
        if (pkg == packageName ||
            pkg.startsWith("com.android.systemui") ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("launcher", ignoreCase = true) ||
            pkg == "com.android.settings"
        ) {
            return
        }

        val plugin = AmgaiRuntime.pluginRegistry.detectOrCreate(pkg)
        AmgaiRuntime.onForegroundGameChanged(plugin, pkg)
    }

    override fun onInterrupt() {
        isGestureInFlight = false
        AmgaiRuntime.accessibilityConnected = false
    }

    override fun onDestroy() {
        instance = null
        isGestureInFlight = false
        AmgaiRuntime.accessibilityConnected = false
        super.onDestroy()
    }

    fun dispatchAction(action: ActionType, binding: ControlBinding): Boolean {
        if (action == ActionType.IDLE) return false
        if (isGestureInFlight) return false

        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(100)
        val h = dm.heightPixels.coerceAtLeast(100)
        val x0 = (binding.normX * w).coerceIn(10f, (w - 10).toFloat())
        val y0 = (binding.normY * h).coerceIn(10f, (h - 10).toFloat())
        val x1 = ((binding.normX + binding.swipeDx) * w).coerceIn(10f, (w - 10).toFloat())
        val y1 = ((binding.normY + binding.swipeDy) * h).coerceIn(10f, (h - 10).toFloat())

        val path = Path().apply {
            moveTo(x0, y0)
            if (x1 != x0 || y1 != y0) lineTo(x1, y1)
        }
        val duration = binding.holdMs.coerceIn(40L, 600L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        isGestureInFlight = true
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                isGestureInFlight = false
                lastGestureCompleted = true
                totalDispatchedGestures++
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                isGestureInFlight = false
                lastGestureCompleted = false
            }
        }, callbackHandler)

        if (!accepted) {
            isGestureInFlight = false
        }
        return accepted
    }
}
