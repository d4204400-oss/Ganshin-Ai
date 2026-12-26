package com.amgai.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.amgai.gamecore.FrameBuffer

/**
 * Foreground MediaProjection service capturing downsampled frames for real-time SceneAnalyzer
 * and RealGameController vision input.
 *
 * Compliant with Android 14+ (API 34):
 *  - Promotes to foreground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION inside onStartCommand
 *    before calling getMediaProjection().
 *  - Registers MediaProjection.Callback before createVirtualDisplay().
 */
class ScreenCaptureService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA_INTENT = "data_intent"
        const val ACTION_STOP = "com.amgai.core.ACTION_STOP_CAPTURE"
        private const val CHANNEL_ID = "amgai_capture"
        private const val NOTIF_ID = 1042

        @Volatile
        var latestFrame: FrameBuffer? = null
            private set

        @Volatile
        var latestFrameTimestampMs: Long = 0L
            private set

        @Volatile
        var framesCapturedCount: Long = 0L
            private set

        @Volatile
        var lastError: String? = null
            private set

        fun latestFrameAgeMs(): Long {
            val ts = latestFrameTimestampMs
            if (ts <= 0L) return Long.MAX_VALUE
            return (System.currentTimeMillis() - ts).coerceAtLeast(0L)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var lastCapturedAtElapsedMs: Long = 0L
    @Volatile
    private var captureGeneration: Long = 0L
    private val captureStateLock = Any()
    private val minimumCaptureIntervalMs = 100L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCaptureResources()
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA_INTENT)
        }

        if (code == 0 || data == null) {
            lastError = "لم تصل صلاحية MediaProjection صالحة."
            AmgaiRuntime.updateStatus {
                it.copy(hasProblem = true, problemMessage = lastError ?: "", isAnalyzingScene = false)
            }
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (t: Throwable) {
            lastError = "فشل بدء خدمة التقاط الشاشة: ${t.message}"
            AmgaiRuntime.updateStatus {
                it.copy(hasProblem = true, problemMessage = lastError ?: "", isAnalyzingScene = false)
            }
            stopSelf()
            return START_NOT_STICKY
        }

        if (projection == null) {
            startCapture(code, data)
        }
        return START_NOT_STICKY
    }

    private fun computeCaptureSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val dw = dm.widthPixels.coerceAtLeast(1)
        val dh = dm.heightPixels.coerceAtLeast(1)
        // Keep enough source detail for bundled on-device OCR; SceneAnalyzer still reduces
        // the image to its fixed network grid, so checkpoint dimensions remain unchanged.
        val maxDim = 640f
        val scale = maxDim / maxOf(dw, dh).toFloat()
        // Keep even dimensions >= 64 preserving screen aspect ratio for accurate normalized coordinates
        val w = (((dw * scale).toInt() / 2) * 2).coerceIn(64, 640)
        val h = (((dh * scale).toInt() / 2) * 2).coerceIn(64, 640)
        return w to h
    }

    @Synchronized
    private fun startCapture(resultCode: Int, data: Intent) {
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mgr.getMediaProjection(resultCode, data) ?: run {
                lastError = "تعذر الحصول على جلسة MediaProjection."
                AmgaiRuntime.screenCaptureActive = false
                AmgaiRuntime.updateStatus {
                    it.copy(hasProblem = true, problemMessage = lastError ?: "", isAnalyzingScene = false)
                }
                stopSelf()
                return
            }
            projection = proj
            val captureToken = synchronized(captureStateLock) {
                captureGeneration++
                captureGeneration
            }
            lastError = null
            framesCapturedCount = 0L
            lastCapturedAtElapsedMs = 0L

            val (capW, capH) = computeCaptureSize()
            val thread = HandlerThread("AmgaiScreenCap").apply { start() }
            handlerThread = thread
            val handler = Handler(thread.looper)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    lastError = "توقفت جلسة التقاط الشاشة من النظام."
                    stopCaptureResources()
                    stopSelf()
                }
            }
            projectionCallback = callback
            proj.registerCallback(callback, handler)

            var rowBytes = ByteArray(0)
            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ ir ->
                val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (captureToken != captureGeneration) return@setOnImageAvailableListener
                    // Keep the newest frame while bounding per-frame IntArray allocation and
                    // conversion work on mid-range phones. Skipped Image objects are still closed.
                    val captureNow = SystemClock.elapsedRealtime()
                    if (captureNow - lastCapturedAtElapsedMs < minimumCaptureIntervalMs) {
                        return@setOnImageAvailableListener
                    }
                    lastCapturedAtElapsedMs = captureNow
                    val plane = img.planes[0]
                    val buf = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    if (rowBytes.size < rowStride) rowBytes = ByteArray(rowStride)
                    val out = IntArray(capW * capH)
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
                    val published = synchronized(captureStateLock) {
                        if (captureToken != captureGeneration) {
                            false
                        } else {
                            latestFrame = FrameBuffer(capW, capH, out)
                            latestFrameTimestampMs = System.currentTimeMillis()
                            framesCapturedCount++
                            AmgaiRuntime.screenCaptureActive = true
                            AmgaiRuntime.lastFramePixels = out
                            AmgaiRuntime.lastFrameWidth = capW
                            AmgaiRuntime.lastFrameHeight = capH
                            true
                        }
                    }
                    if (published) {
                        // Teardown may invalidate this generation immediately after frame
                        // publication. Recheck while holding the same lock so a late
                        // callback cannot turn the UI back to "analyzing" after stop.
                        synchronized(captureStateLock) {
                            if (captureToken == captureGeneration &&
                                !AmgaiRuntime.status.isAnalyzingScene
                            ) {
                                AmgaiRuntime.updateStatus { it.copy(isAnalyzingScene = true) }
                            }
                        }
                    }
                } finally {
                    img.close()
                }
            }, handler)

            // Reset status before creating the display: its listener may publish the
            // first frame immediately, and must not be overwritten by a later reset.
            AmgaiRuntime.screenCaptureActive = false
            AmgaiRuntime.updateStatus { st ->
                val clearProblem = AmgaiRuntime.lastModelLoadError == null
                st.copy(
                    isAnalyzingScene = false,
                    realLoopHint = "بانتظار أول إطار صالح من الشاشة…",
                    hasProblem = if (clearProblem) false else st.hasProblem,
                    problemMessage = if (clearProblem) "" else st.problemMessage
                )
            }
            virtualDisplay = proj.createVirtualDisplay(
                "AmgaiVisionCapture",
                capW, capH, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            )
        } catch (t: Throwable) {
            lastError = "خطأ أثناء إعداد التقاط الشاشة: ${t.message}"
            AmgaiRuntime.screenCaptureActive = false
            AmgaiRuntime.updateStatus {
                it.copy(hasProblem = true, problemMessage = lastError ?: "", isAnalyzingScene = false)
            }
            stopCaptureResources()
            stopSelf()
        }
    }

    @Synchronized
    private fun stopCaptureResources() {
        // Invalidate the active listener before releasing resources. A callback already
        // converting an image must not republish a frame after capture has stopped.
        synchronized(captureStateLock) {
            captureGeneration++
            AmgaiRuntime.screenCaptureActive = false
            AmgaiRuntime.lastFramePixels = null
            AmgaiRuntime.lastFrameWidth = 0
            AmgaiRuntime.lastFrameHeight = 0
            latestFrame = null
            latestFrameTimestampMs = 0L
        }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        projectionCallback?.let { cb -> runCatching { projection?.unregisterCallback(cb) } }
        projectionCallback = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        AmgaiRuntime.updateStatus { it.copy(isAnalyzingScene = false) }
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
            .setContentText("التقاط شاشة منخفض الدقة لتغذية نموذج الرؤية المحلي والتحكم المستقل")
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        stopCaptureResources()
        super.onDestroy()
    }
}
