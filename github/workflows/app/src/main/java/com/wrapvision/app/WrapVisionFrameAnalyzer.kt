package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * CameraX frame -> RGB tensor -> RF-DETR ONNX inference.
 * Analysis is throttled so inference does not queue stale camera frames.
 */
class WrapVisionFrameAnalyzer(
    private val model: RfdetrOnnxModel,
    private val classNames: List<String>,
    private val modeProvider: () -> String,
    private val selectedPartProvider: () -> String,
    private val onResult: (String) -> Unit,
    private val onMask: (Bitmap?) -> Unit,
    private val filmColorProvider: () -> Int
) : ImageAnalysis.Analyzer {

    @Volatile private var lastInferenceAt = 0L

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastInferenceAt < MIN_INTERVAL_MS) return
            lastInferenceAt = now

            val bitmap = image.toUprightBitmap() ?: return
            try {
                val square = Bitmap.createScaledBitmap(
                    bitmap, RfdetrOnnxModel.INPUT_SIZE, RfdetrOnnxModel.INPUT_SIZE, true
                )
                try {
                    val tensor = square.toRgbNchw()
                    val inference = model.run(tensor)
                    val decoded = WrapVisionSegmentationDecoder.decode(
                        inference, classNames, modeProvider(), selectedPartProvider()
                    )
                    if (decoded != null) {
                        val frameMask = Bitmap.createScaledBitmap(
                            decoded.mask, bitmap.width, bitmap.height, true
                        )
                        decoded.mask.recycle()
                        val filmOverlay = createFilmOverlay(bitmap, frameMask)
                        frameMask.recycle()
                        onMask(filmOverlay)
                        onResult("РАСПОЗНАНО ДЕТАЛЕЙ: ${decoded.detections} • УВЕРЕННОСТЬ: ${"%.2f".format(decoded.bestScore)}")
                    } else {
                        onMask(null)
                        onResult("АВТОМОБИЛЬНЫЕ ДЕТАЛИ НЕ ОБНАРУЖЕНЫ")
                    }
                } finally {
                    if (square !== bitmap) square.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        } catch (error: Exception) {
            onMask(null)
            onResult("ОШИБКА ONNX: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            image.close()
        }
    }


    private fun createFilmOverlay(source: Bitmap, mask: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val sourcePixels = IntArray(width * height)
        val maskPixels = IntArray(width * height)
        source.getPixels(sourcePixels, 0, width, 0, 0, width, height)
        mask.getPixels(maskPixels, 0, width, 0, 0, width, height)
        val output = IntArray(width * height)
        val target = filmColorProvider()
        val tr = android.graphics.Color.red(target)
        val tg = android.graphics.Color.green(target)
        val tb = android.graphics.Color.blue(target)
        for (i in sourcePixels.indices) {
            val src = sourcePixels[i]
            val active = android.graphics.Color.alpha(maskPixels[i]) > 80
            if (!active) {
                output[i] = android.graphics.Color.TRANSPARENT
                continue
            }
            val r = android.graphics.Color.red(src)
            val g = android.graphics.Color.green(src)
            val b = android.graphics.Color.blue(src)
            val luminance = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
            val shade = 0.30f + 0.90f * luminance
            val filmR = (tr * shade).toInt().coerceIn(0, 255)
            val filmG = (tg * shade).toInt().coerceIn(0, 255)
            val filmB = (tb * shade).toInt().coerceIn(0, 255)
            output[i] = android.graphics.Color.argb(
                225,
                (filmR * 0.86f + r * 0.14f).toInt().coerceIn(0, 255),
                (filmG * 0.86f + g * 0.14f).toInt().coerceIn(0, 255),
                (filmB * 0.86f + b * 0.14f).toInt().coerceIn(0, 255)
            )
        }
        return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun ImageProxy.toUprightBitmap(): Bitmap? {
        if (format != ImageFormat.YUV_420_888 || planes.size < 3) return null
        val width = this.width
        val height = this.height
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        val nv21 = ByteArray(width * height * 3 / 2)

        var outputIndex = 0
        val yBuffer = y.buffer.duplicate()
        for (row in 0 until height) {
            val rowStart = row * y.rowStride
            for (column in 0 until width) {
                nv21[outputIndex++] = yBuffer.get(rowStart + column * y.pixelStride)
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val uBuffer = u.buffer.duplicate()
        val vBuffer = v.buffer.duplicate()
        for (row in 0 until chromaHeight) {
            for (column in 0 until chromaWidth) {
                val uIndex = row * u.rowStride + column * u.pixelStride
                val vIndex = row * v.rowStride + column * v.pixelStride
                nv21[outputIndex++] = vBuffer.get(vIndex)
                nv21[outputIndex++] = uBuffer.get(uIndex)
            }
        }

        val jpeg = ByteArrayOutputStream()
        if (!YuvImage(nv21, ImageFormat.NV21, width, height, null)
                .compressToJpeg(Rect(0, 0, width, height), 88, jpeg)
        ) return null

        val decoded = BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size()) ?: return null
        val rotation = imageInfo.rotationDegrees
        if (rotation == 0) return decoded
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }

    private fun Bitmap.toRgbNchw(): FloatArray {
        val size = RfdetrOnnxModel.INPUT_SIZE
        val pixels = IntArray(size * size)
        getPixels(pixels, 0, size, 0, 0, size, size)
        val planeSize = size * size
        val tensor = FloatArray(planeSize * 3)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            tensor[index] = ((pixel shr 16) and 0xFF) / 255f
            tensor[planeSize + index] = ((pixel shr 8) and 0xFF) / 255f
            tensor[planeSize * 2 + index] = (pixel and 0xFF) / 255f
        }
        return tensor
    }

    companion object {
        private const val MIN_INTERVAL_MS = 650L
    }
}
