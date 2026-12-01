package com.wrapvision.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/** Draws the recolored frame overlay using the same center-crop geometry as PreviewView.FILL_CENTER. */
class WrapVisionMaskOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    @Volatile private var overlayBitmap: Bitmap? = null

    fun setMask(bitmap: Bitmap?) {
        val previous = overlayBitmap
        overlayBitmap = bitmap
        if (previous !== bitmap && previous?.isRecycled == false) previous.recycle()
        postInvalidate()
    }

    fun clearMask() = setMask(null)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = overlayBitmap ?: return
        if (frame.isRecycled || width == 0 || height == 0) return
        val scale = max(width.toFloat() / frame.width, height.toFloat() / frame.height)
        val drawWidth = frame.width * scale
        val drawHeight = frame.height * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        canvas.drawBitmap(frame, null, RectF(left, top, left + drawWidth, top + drawHeight), paint)
    }

    override fun onDetachedFromWindow() {
        clearMask()
        super.onDetachedFromWindow()
    }
}
