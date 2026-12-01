package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/**
 * Converts CameraX YUV_420_888 frames directly to upright RGB.
 * Avoids JPEG round-tripping, which softened panel edges and wasted CPU per frame.
 */
class CameraMaskAnalyzer(
    private val engine: WrapVisionSegmentationEngine,
    private val isWholeBodyMode: () -> Boolean,
    private val selectedPartClass: () -> String?,
    private val selectedWrapColor: () -> Int,
    private val selectedFinish: () -> String,
    private val onMaskReady: (Bitmap?) -> Unit
) : ImageAnalysis.Analyzer {

    override fun analyze(image: ImageProxy) {
        var bitmap: Bitmap? = null
        var upright: Bitmap? = null
        try {
            bitmap = imageProxyToBitmap(image) ?: return
            val rotation = image.imageInfo.rotationDegrees
            upright = if (rotation == 0) bitmap else {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    .also { if (bitmap !== it) bitmap.recycle() }
            }
            val masks = engine.infer(
                upright,
                isWholeBodyMode(),
                selectedWrapColor(),
                selectedPartClass()
            )
            val overlay = engine.renderOverlay(
                upright, masks, selectedWrapColor(), selectedFinish()
            )
            onMaskReady(overlay)
        } catch (_: Exception) {
            onMaskReady(null)
        } finally {
            if (upright != null && upright !== bitmap && !upright.isRecycled) upright.recycle()
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            image.close()
        }
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || image.planes.size < 3) return null

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()
        val pixels = IntArray(width * height)

        for (row in 0 until height) {
            val yRow = yBase + row * yPlane.rowStride
            val uvRow = row / 2
            val uRow = uBase + uvRow * uPlane.rowStride
            val vRow = vBase + uvRow * vPlane.rowStride
            for (col in 0 until width) {
                val yValue = (yBuffer.get(yRow + col * yPlane.pixelStride).toInt() and 0xFF) - 16
                val uvCol = col / 2
                val uValue = (uBuffer.get(uRow + uvCol * uPlane.pixelStride).toInt() and 0xFF) - 128
                val vValue = (vBuffer.get(vRow + uvCol * vPlane.pixelStride).toInt() and 0xFF) - 128
                val c = maxOf(0, yValue)
                val r = ((298 * c + 409 * vValue + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * uValue - 208 * vValue + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * uValue + 128) shr 8).coerceIn(0, 255)
                pixels[row * width + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }
}
