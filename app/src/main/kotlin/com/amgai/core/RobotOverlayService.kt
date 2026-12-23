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

/**
 * Floating draggable robot badge shown over supported apps.
 * Displays live state indicators for:
 *  - Engine ready / Problem detected
 *  - Running / Paused
 *  - Learning / Training active
 *  - Scene analysis active
 *  - APK build active
 */
class RobotOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var badgeIcon: ImageView? = null
    private var statusPanel: LinearLayout? = null
    private var statusText: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var expanded = false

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
            textSize = 11f
            text = "AMGAI جاهز"
        }
        val btnOpen = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setPadding(0, dp(6), 0, 0)
            text = "فتح لوحة التحكم"
            setOnClickListener {
                startActivity(Intent(this@RobotOverlayService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
        panel.addView(tv)
        panel.addView(btnOpen)

        container.addView(badge, LinearLayout.LayoutParams(dp(54), dp(54)))
        container.addView(panel, LinearLayout.LayoutParams(dp(170), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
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
        runCatching { windowManager?.addView(container, params) }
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
        statusText?.text = buildString {
            appendLine(if (st.engineReady) "المحرك: جاهز" else "المحرك: غير محمّل")
            appendLine("التشغيل: ${if (st.isRunning) "يعمل" else "متوقف"} | التعلم: ${if (st.isLearning) "نشط" else "خامل"}")
            appendLine("تحليل المشهد: ${if (st.isAnalyzingScene) "نشط" else "متوقف"}")
            appendLine("بناء APK: ${if (st.isBuildingApk) "قيد التنفيذ" else "لا يوجد"}")
            if (st.hasProblem) append("تنبيه: ${st.problemMessage}")
            else append("آخر فعل: ${st.lastActionAr}")
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        AmgaiRuntime.removeStatusListener(statusListener)
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        super.onDestroy()
    }
}
