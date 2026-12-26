package com.amgai.core

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Floating draggable robot badge shown over supported apps.
 * Displays live state indicators (control, learning, frame freshness, diagnostics)
 * and lets the user START / STOP real-game autonomous control
 * and toggle online weight training directly while inside a game (e.g., Genshin Impact).
 */
class RobotOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var badgeIcon: ImageView? = null
    private var statusPanel: LinearLayout? = null
    private var statusText: TextView? = null
    private var togglePlayBtn: TextView? = null
    private var toggleTrainBtn: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var expanded = false
    private var transientHint: String? = null
    private var transientHintUntilMs: Long = 0L

    private val statusListener: (RobotStatus) -> Unit = { st ->
        mainHandler.post { renderStatus(st) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        buildOverlay()
        AmgaiRuntime.addStatusListener(statusListener)
    }

    private fun buildOverlay() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val badge = ImageView(this).apply {
            setImageResource(R.drawable.ic_robot_badge)
            val pad = dp(6)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(3), Color.parseColor("#38BDF8"))
            }
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#EE0B1220"))
                setStroke(dp(1), Color.parseColor("#38BDF8"))
            }
        }

        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10.5f
            text = "AMGAI جاهز"
        }

        val btnTogglePlay = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#059669"))
            }
            text = "تشغيل التحكم الحقيقي"
            setOnClickListener {
                if (AmgaiRuntime.isRealGameLoopRunning()) {
                    AmgaiRuntime.stopRealGameLoop()
                } else {
                    val (_, msg) = AmgaiRuntime.startRealGameLoop()
                    transientHint = msg
                    transientHintUntilMs = System.currentTimeMillis() + 3500L
                    renderStatus(AmgaiRuntime.status)
                }
            }
        }

        val btnToggleTrain = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10.5f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#4F46E5"))
            }
            text = "التعلم أثناء اللعب: مفعل"
            setOnClickListener {
                AmgaiRuntime.realGameTrainEnabled = !AmgaiRuntime.realGameTrainEnabled
                AmgaiRuntime.updateStatus { it.copy(isLearning = AmgaiRuntime.realGameTrainEnabled && it.isRunning) }
            }
        }

        val btnOpen = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
            text = "فتح لوحة التحكم"
            setOnClickListener {
                startActivity(Intent(this@RobotOverlayService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }

        panel.addView(tv)
        panel.addView(btnTogglePlay, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        panel.addView(btnToggleTrain, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        panel.addView(btnOpen)

        container.addView(badge, LinearLayout.LayoutParams(dp(54), dp(54)))
        container.addView(panel, LinearLayout.LayoutParams(dp(210), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 220
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        badge.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x; initY = params.y
                    touchX = ev.rawX; touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    runCatching { windowManager?.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expanded = !expanded
                        panel.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }

        rootView = container
        badgeIcon = badge
        statusPanel = panel
        statusText = tv
        togglePlayBtn = btnTogglePlay
        toggleTrainBtn = btnToggleTrain
        runCatching { windowManager?.addView(container, params) }
            .onFailure { err ->
                AmgaiRuntime.updateStatus {
                    it.copy(hasProblem = true, problemMessage = "تعذر إظهار الأيقونة العائمة: ${err.message}")
                }
            }
    }

    private fun renderStatus(st: RobotStatus) {
        val strokeHex = when {
            st.hasProblem -> "#FB7185"     // Red: issue detected
            st.isBuildingApk -> "#FBBF24"  // Amber: APK building
            st.isLearning -> "#A78BFA"     // Violet: training weights
            st.isRunning -> "#34D399"      // Emerald: playing autonomously
            st.engineReady -> "#38BDF8"    // Cyan: ready
            else -> "#64748B"
        }
        (badgeIcon?.background as? GradientDrawable)?.setStroke(dp(3), Color.parseColor(strokeHex))

        val realRunning = AmgaiRuntime.isRealGameLoopRunning()
        togglePlayBtn?.text = if (realRunning) "إيقاف التحكم الحقيقي" else "تشغيل التحكم الحقيقي"
        (togglePlayBtn?.background as? GradientDrawable)?.setColor(
            Color.parseColor(if (realRunning) "#E11D48" else "#059669")
        )
        toggleTrainBtn?.text = if (AmgaiRuntime.realGameTrainEnabled) "التعلم أثناء اللعب: مفعل" else "التعلم أثناء اللعب: متوقف"

        val activeTransient = transientHint?.takeIf { System.currentTimeMillis() < transientHintUntilMs }
        statusText?.text = buildString {
            appendLine("اللعبة: ${st.activeGameName}")
            appendLine("شاشة: ${if (AmgaiRuntime.screenCaptureActive) "✓" else "✗"} | تحكم: ${if (AmgaiRuntime.accessibilityConnected) "✓" else "✗"} | إطار: ${st.lastFrameAgeMs}ms")
            appendLine("إيماءات: ${st.realGesturesDispatched} | دفعات تحديث الأوزان: ${st.realOnlineTrainBatches}")
            appendLine("قرار AMGAI: ${if (st.policyDecisionActive) st.lastPolicyActionAr else "بانتظار إطار وقرار"}")
            appendLine("الفعل المنفذ: ${st.lastActionAr} | مطابق لقرار الشبكة: ${if (st.lastPolicyActionExecuted) "نعم" else "لا/لم ينفذ"}")
            appendLine("آخر دورة: ${if (st.lastWeightUpdate) "تم تحديث أوزان النموذج" else "تجميع خبرة/لا تحديث أوزان في هذه الدورة"}")
            appendLine("مهارات مكتسبة: ${st.learnedSkillCount} | حالات مكتشفة: ${st.discoveredStatesCount} | تسلق تلقائي: ${st.climbAssistsCount}")
            appendLine("Δ بصري: ${"%.3f".format(Locale.US, st.lastVisualDelta)} | مكافأة: ${"%.3f".format(Locale.US, st.lastReward)}")
            when {
                activeTransient != null -> append(activeTransient)
                st.hasProblem -> append("تنبيه: ${st.problemMessage}")
                !realRunning && !AmgaiRuntime.lastControlStopReason.isNullOrBlank() ->
                    append("سبب التوقف: ${AmgaiRuntime.lastControlStopReason}")
                else -> append(st.realLoopHint)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        AmgaiRuntime.removeStatusListener(statusListener)
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }
}
