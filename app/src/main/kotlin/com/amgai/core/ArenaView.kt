package com.amgai.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View

/**
 * Live 2D Canvas rendering the simulated multi-game arena frame generated directly from game-core pixels.
 */
class ArenaView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#38BDF8")
    }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private var bitmap: Bitmap? = null

    fun renderFrame(pixels: IntArray, frameW: Int, frameH: Int) {
        if (bitmap == null || bitmap?.width != frameW || bitmap?.height != frameH) {
            bitmap = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
        }
        bitmap?.setPixels(pixels, 0, frameW, 0, 0, frameW, frameH)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#0F172A"))
        val bmp = bitmap ?: return
        srcRect.set(0, 0, bmp.width, bmp.height)
        dstRect.set(0, 0, width, height)
        canvas.drawBitmap(bmp, srcRect, dstRect, paint)
        canvas.drawRect(1.5f, 1.5f, width - 1.5f, height - 1.5f, borderPaint)
    }
}
