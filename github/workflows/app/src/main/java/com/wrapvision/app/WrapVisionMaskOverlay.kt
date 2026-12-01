package com.wrapvision.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Draws a decoded segmentation mask over the live camera preview. */
class WrapVisionMaskOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    @Volatile private var maskBitmap: Bitmap? = null
    @Volatile private var filmColor: Int = Color.rgb(40, 45, 55)

    fun setFilmColor(color: Int) {
        filmColor = color
        invalidate()
    }

    fun setMask(bitmap: Bitmap?) {
        val previous = maskBitmap
        maskBitmap = bitmap
        if (previous !== bitmap && previous?.isRecycled == false) previous.recycle()
        postInvalidate()
    }

    fun clearMask() {
        setMask(null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val mask = maskBitmap ?: return
        if (mask.isRecycled || width == 0 || height == 0) return
        val color = filmColor
        paint.color = Color.argb(150, Color.red(color), Color.green(color), Color.blue(color))
        paint.alpha = 150
        canvas.drawBitmap(mask, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
    }

    override fun onDetachedFromWindow() {
        clearMask()
        super.onDetachedFromWindow()
    }
}
