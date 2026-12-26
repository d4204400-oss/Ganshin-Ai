package com.amgai.core

import android.graphics.Bitmap
import com.amgai.gamecore.FrameBuffer
import com.amgai.gamecore.NormalizedBox
import com.amgai.gamecore.RecognizedText
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Bundled, on-device Latin OCR. Recognition is throttled by AmgaiRuntime rather than
 * running on every control tick. Coordinates are normalized to the captured frame.
 *
 * The bitmap remains alive until ML Kit's Task completes, even if the calling coroutine
 * is cancelled. Cancelling a coroutine does not cancel ML Kit's underlying Task.
 */
object OnDeviceTextRecognizer {
    private const val MAX_FRAME_PIXELS = 1_000_000L

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognize(frame: FrameBuffer): List<RecognizedText> {
        if (frame.width <= 0 || frame.height <= 0) return emptyList()
        val pixelCount = frame.width.toLong() * frame.height.toLong()
        if (pixelCount > MAX_FRAME_PIXELS || frame.pixelsArgb.size.toLong() != pixelCount) {
            return emptyList()
        }

        val bitmap = try {
            Bitmap.createBitmap(
                frame.pixelsArgb, 0, frame.width, frame.width, frame.height, Bitmap.Config.ARGB_8888
            )
        } catch (_: IllegalArgumentException) {
            return emptyList()
        } catch (_: OutOfMemoryError) {
            return emptyList()
        }

        return suspendCancellableCoroutine { continuation ->
            val recycled = AtomicBoolean(false)
            fun recycleAfterTask() {
                if (recycled.compareAndSet(false, true) && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }

            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(image)
                    .addOnSuccessListener { result ->
                        try {
                            if (continuation.isActive) {
                                val lines = result.textBlocks.flatMap { block ->
                                    block.lines.mapNotNull { line ->
                                        val bounds = line.boundingBox ?: return@mapNotNull null
                                        val box = NormalizedBox(
                                            x = (bounds.left.toFloat() / frame.width).coerceIn(0f, 1f),
                                            y = (bounds.top.toFloat() / frame.height).coerceIn(0f, 1f),
                                            w = (bounds.width().toFloat() / frame.width).coerceIn(0f, 1f),
                                            h = (bounds.height().toFloat() / frame.height).coerceIn(0f, 1f),
                                            label = "recognized_text",
                                            confidence = line.confidence.coerceIn(0f, 1f)
                                        )
                                        RecognizedText(line.text, box, line.confidence.coerceIn(0f, 1f))
                                    }
                                }
                                // Cancellation can race the isActive check. Do not let
                                // a late ML Kit callback throw on its worker thread.
                                runCatching { continuation.resume(lines) }
                            }
                        } finally {
                            recycleAfterTask()
                        }
                    }
                    .addOnFailureListener { error ->
                        try {
                            if (continuation.isActive) {
                                runCatching { continuation.resumeWithException(error) }
                            }
                        } finally {
                            recycleAfterTask()
                        }
                    }
            } catch (error: Throwable) {
                recycleAfterTask()
                if (continuation.isActive) {
                    runCatching { continuation.resumeWithException(error) }
                }
            }
        }
    }
}
