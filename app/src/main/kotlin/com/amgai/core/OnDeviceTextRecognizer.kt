package com.amgai.core

import android.graphics.Bitmap
import com.amgai.gamecore.FrameBuffer
import com.amgai.gamecore.NormalizedBox
import com.amgai.gamecore.RecognizedText
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Bundled, on-device Latin OCR. Recognition is throttled by AmgaiRuntime rather than
 * running on every control tick. Coordinates are normalized to the captured frame.
 */
object OnDeviceTextRecognizer {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognize(frame: FrameBuffer): List<RecognizedText> {
        if (frame.width <= 0 || frame.height <= 0) return emptyList()
        val bitmap = Bitmap.createBitmap(
            frame.pixelsArgb, 0, frame.width, frame.width, frame.height, Bitmap.Config.ARGB_8888
        )
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            suspendCancellableCoroutine { continuation ->
                recognizer.process(image)
                    .addOnSuccessListener { result ->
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
                                        confidence = 1f
                                    )
                                    RecognizedText(line.text, box)
                                }
                            }
                            continuation.resume(lines)
                        }
                    }
                    .addOnFailureListener { error ->
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
            }
        } finally {
            bitmap.recycle()
        }
    }
}
