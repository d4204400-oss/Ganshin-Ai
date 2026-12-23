package com.amgai.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.amgai.gamecore.FrameBuffer

/**
 * Foreground MediaProjection service capturing downsampled frames for real-time SceneAnalyzer vision input.
 */
class ScreenCaptureService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA_INTENT = "data_intent"
        private const val CHANNEL_ID = "amgai_capture"
        private const val NOTIF_ID = 1042
        @Volatile var latestFrame: FrameBuffer? = null
            private set
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA_INTENT)
        if (code != 0 && data != null && projection == null) {
            startCapture(code, data)
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(resultCode, data) ?: return
        projection = proj

        val capW = 192
        val capH = 128
        val thread = HandlerThread("AmgaiScreenCap").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val buf = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val out = IntArray(capW * capH)
                val rowBytes = ByteArray(rowStride)
                for (y in 0 until capH) {
                    buf.position(y * rowStride)
                    val toRead = minOf(rowStride, buf.remaining())
                    buf.get(rowBytes, 0, toRead)
                    for (x in 0 until capW) {
                        val i = x * pixelStride
                        if (i + 3 < toRead) {
                            val r = rowBytes[i].toInt() and 0xFF
                            val g = rowBytes[i + 1].toInt() and 0xFF
                            val b = rowBytes[i + 2].toInt() and 0xFF
                            out[y * capW + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                }
                latestFrame = FrameBuffer(capW, capH, out)
                AmgaiRuntime.screenCaptureActive = true
                AmgaiRuntime.updateStatus { it.copy(isAnalyzingScene = true) }
            } finally {
                img.close()
            }
        }, handler)

        virtualDisplay = proj.createVirtualDisplay(
            "AmgaiVisionCapture",
            capW, capH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "التقاط الشاشة للتحليل", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_robot_badge)
            .setContentTitle("AMGAI يحلل المشهد")
            .setContentText("التقاط شاشة منخفض الدقة لتغذية نموذج الرؤية المحلي")
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        AmgaiRuntime.screenCaptureActive = false
        AmgaiRuntime.updateStatus { it.copy(isAnalyzingScene = false) }
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        handlerThread?.quitSafely()
        super.onDestroy()
    }
}
