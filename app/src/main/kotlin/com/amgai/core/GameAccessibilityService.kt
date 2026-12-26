package com.amgai.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.amgai.aicore.ActionType
import com.amgai.gamecore.ControlBinding
import kotlin.math.hypot

/**
 * AccessibilityService providing:
 *  - Automatic foreground game detection routed into GamePluginRegistry & AmgaiRuntime.
 *  - Gesture dispatch (tap/swipe/hold) mapped through learned per-game ControlBindings
 *    with an in-flight guard and watchdog timeout so dropped OEM callbacks cannot freeze control.
 * Strictly requires explicit user enablement in Android Accessibility settings.
 */
class GameAccessibilityService : AccessibilityService() {

    companion object {
        private const val GESTURE_WATCHDOG_MS = 1400L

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
        var gestureStartedElapsedMs: Long = 0L
            private set

        @Volatile
        private var gestureGeneration: Long = 0L

        @Volatile
        var lastGestureCompleted: Boolean = true
            private set

        @Volatile
        var lastGestureError: String? = null
            private set

        @Volatile
        var totalDispatchedGestures: Long = 0L
            private set

        fun isBusyWithWatchdog(): Boolean {
            if (!isGestureInFlight) return false
            val elapsed = SystemClock.elapsedRealtime() - gestureStartedElapsedMs
            if (elapsed > GESTURE_WATCHDOG_MS) {
                isGestureInFlight = false
                gestureGeneration++
                lastGestureCompleted = false
                lastGestureError = "تعذر استلام رد الإيماءة خلال ${elapsed}ms — تم التحرير التلقائي"
                return false
            }
            return true
        }
    }

    private val callbackHandler = Handler(Looper.getMainLooper())
    private val ignoredPrefixes = listOf(
        "com.android.systemui",
        "com.android.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.gms",
        "com.miui.securitycenter",
        "com.samsung.android.incallui",
        "android"
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastGestureError = null
        AmgaiRuntime.accessibilityConnected = true
        AmgaiRuntime.updateStatus { it }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isBlank()) return
        // Only switch foreground game on full window state changes to avoid transient popup flapping
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        lastForegroundPackage = pkg

        // Ignore self, system UI, soft keyboards, permission dialogs, and launchers for game profile switching
        if (pkg == packageName ||
            ignoredPrefixes.any { pkg == it || pkg.startsWith("$it.") } ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true) ||
            pkg.contains("launcher", ignoreCase = true)
        ) {
            return
        }

        // Do not tear down an active real-game session for an unknown transient popup package
        if (AmgaiRuntime.isRealGameLoopRunning()) {
            val matchedKnown = AmgaiRuntime.pluginRegistry.listAll()
                .firstOrNull { !it.gameId.startsWith("auto_") && it.matchesPackage(pkg) }
            if (matchedKnown != null) {
                AmgaiRuntime.onForegroundGameChanged(matchedKnown, pkg)
            } else {
                AmgaiRuntime.updateStatus { it.copy(detectedPackage = pkg) }
            }
            return
        }

        val plugin = AmgaiRuntime.pluginRegistry.detectOrCreate(pkg)
        AmgaiRuntime.onForegroundGameChanged(plugin, pkg)
    }

    override fun onInterrupt() {
        gestureGeneration++
        isGestureInFlight = false
        lastGestureError = "تمت مقاطعة خدمة إمكانية الوصول من النظام"
        AmgaiRuntime.accessibilityConnected = false
        AmgaiRuntime.updateStatus {
            it.copy(realLoopHint = lastGestureError ?: "")
        }
    }

    override fun onDestroy() {
        instance = null
        gestureGeneration++
        isGestureInFlight = false
        AmgaiRuntime.accessibilityConnected = false
        super.onDestroy()
    }

    private fun screenSizePx(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() >= 100 && bounds.height() >= 100) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(100) to dm.heightPixels.coerceAtLeast(100)
    }

    @Synchronized
    fun dispatchAction(
        action: ActionType,
        binding: ControlBinding,
        continuousAction: FloatArray = FloatArray(4)
    ): Boolean {
        if (action == ActionType.IDLE) return false
        if (isBusyWithWatchdog()) return false

        val (w, h) = screenSizePx()
        // Persisted calibration and model outputs are external numeric inputs. Reject
        // an invalid touch origin rather than guessing a coordinate that could press an
        // unrelated on-screen control; sanitize only the optional steering vectors.
        if (!binding.normX.isFinite() || !binding.normY.isFinite()) {
            lastGestureError = "إحداثيات التحكم غير صالحة (${action.labelAr})"
            return false
        }
        val normalizedX = binding.normX.coerceIn(0.05f, 0.95f)
        val normalizedY = binding.normY.coerceIn(0.05f, 0.95f)
        var swipeDx = binding.swipeDx.takeIf { it.isFinite() }?.coerceIn(-0.24f, 0.24f) ?: 0f
        var swipeDy = binding.swipeDy.takeIf { it.isFinite() }?.coerceIn(-0.24f, 0.24f) ?: 0f
        val safeContinuous = FloatArray(continuousAction.size) { index ->
            continuousAction[index].takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
        }

        // Guarantee usable swipe vector for directional movement/climb actions even if fallback had 0 swipe
        if (hypot(swipeDx.toDouble(), swipeDy.toDouble()) < 0.01) {
            when (action) {
                ActionType.MOVE_NORTH, ActionType.CLIMB_VAULT -> swipeDy = -0.10f
                ActionType.MOVE_SOUTH -> swipeDy = 0.10f
                ActionType.MOVE_WEST -> swipeDx = -0.10f
                ActionType.MOVE_EAST -> swipeDx = 0.10f
                ActionType.EXPLORE_BURST -> {
                    swipeDx = (safeContinuous.getOrElse(0) { 0f } * 0.08f).coerceIn(-0.10f, 0.10f)
                    swipeDy = -0.10f
                }
                ActionType.CAM_LEFT -> swipeDx = -0.12f
                ActionType.CAM_RIGHT -> swipeDx = 0.12f
                ActionType.CAM_UP -> swipeDy = -0.09f
                ActionType.CAM_DOWN -> swipeDy = 0.09f
                else -> {}
            }
        }

        val x0 = (normalizedX * w).coerceIn(10f, (w - 10).toFloat())
        val y0 = (normalizedY * h).coerceIn(10f, (h - 10).toFloat())
        val x1 = ((normalizedX + swipeDx) * w).coerceIn(10f, (w - 10).toFloat())
        val y1 = ((normalizedY + swipeDy) * h).coerceIn(10f, (h - 10).toFloat())

        val path = Path().apply {
            moveTo(x0, y0)
            if (x1 != x0 || y1 != y0) lineTo(x1, y1)
        }
        val duration = binding.holdMs.coerceIn(40L, 650L)
        val gestureBuilder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))

        // Continuous outputs 0-1 steer movement; outputs 2-3 steer the camera.
        // Android Accessibility dispatches both strokes together for simultaneous movement and view control.
        val movementAction = action in setOf(
            ActionType.MOVE_NORTH, ActionType.MOVE_SOUTH, ActionType.MOVE_WEST,
            ActionType.MOVE_EAST, ActionType.CLIMB_VAULT, ActionType.EXPLORE_BURST
        )
        val cameraX = safeContinuous.getOrElse(2) { 0f }
        val cameraY = safeContinuous.getOrElse(3) { 0f }
        if (movementAction && kotlin.math.abs(cameraX) + kotlin.math.abs(cameraY) > 0.20f) {
            val cameraAction = if (kotlin.math.abs(cameraX) >= kotlin.math.abs(cameraY)) {
                if (cameraX < 0f) ActionType.CAM_LEFT else ActionType.CAM_RIGHT
            } else {
                if (cameraY < 0f) ActionType.CAM_UP else ActionType.CAM_DOWN
            }
            val cameraBinding = runCatching {
                AmgaiRuntime.controlTracker.getBinding(cameraAction)
            }.getOrNull()
            if (cameraBinding != null &&
                cameraBinding.normX.isFinite() &&
                cameraBinding.normY.isFinite() &&
                cameraBinding.swipeDx.isFinite() &&
                cameraBinding.swipeDy.isFinite()
            ) {
                // A broken camera calibration must not fall back to a guessed screen
                // location. Keep the primary movement stroke, and omit only camera input.
                val cameraNormX = cameraBinding.normX.coerceIn(0.05f, 0.95f)
                val cameraNormY = cameraBinding.normY.coerceIn(0.05f, 0.95f)
                val cx = (cameraNormX * w).coerceIn(10f, (w - 10).toFloat())
                val cy = (cameraNormY * h).coerceIn(10f, (h - 10).toFloat())
                val dx = (cameraBinding.swipeDx + cameraX * 0.10f).coerceIn(-0.24f, 0.24f)
                val dy = (cameraBinding.swipeDy + cameraY * 0.10f).coerceIn(-0.24f, 0.24f)
                val cameraPath = Path().apply {
                    moveTo(cx, cy)
                    lineTo(
                        (cx + dx * w).coerceIn(10f, (w - 10).toFloat()),
                        (cy + dy * h).coerceIn(10f, (h - 10).toFloat())
                    )
                }
                // Camera calibration has its own hold duration. Reusing the longer
                // joystick duration can over-rotate the view during sustained movement.
                val cameraDuration = cameraBinding.holdMs.coerceIn(40L, 650L)
                gestureBuilder.addStroke(
                    GestureDescription.StrokeDescription(cameraPath, 0L, cameraDuration)
                )
            }
        }
        val gesture = gestureBuilder.build()

        isGestureInFlight = true
        lastGestureCompleted = false
        gestureStartedElapsedMs = SystemClock.elapsedRealtime()
        val gestureToken = ++gestureGeneration
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (gestureToken != gestureGeneration) return
                isGestureInFlight = false
                lastGestureCompleted = true
                lastGestureError = null
                totalDispatchedGestures++
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (gestureToken != gestureGeneration) return
                isGestureInFlight = false
                lastGestureCompleted = false
                lastGestureError = "تم إلغاء الإيماءة (${action.labelAr}) من نظام Android أو اللعبة"
            }
        }, callbackHandler)

        if (!accepted && gestureToken == gestureGeneration) {
            isGestureInFlight = false
            lastGestureCompleted = false
            lastGestureError = "رفض النظام إرسال الإيماءة (${action.labelAr})"
        }
        return accepted
    }
}
