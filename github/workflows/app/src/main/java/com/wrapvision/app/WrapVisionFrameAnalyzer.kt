package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * CameraX frame -> RF-DETR-compatible RGB tensor -> ONNX inference.
 * Keeps the framework preprocessing contract: direct bilinear resize to
 * 312x312, RGB [0,1], then ImageNet mean/std normalization.
 */
class WrapVisionFrameAnalyzer(
    private val model: RfdetrOnnxModel,
    private val classNames: List<String>,
    private val modeProvider: () -> String,
    private val selectedPartProvider: () -> String,
    private val onResult: (String) -> Unit,
    private val onMask: (Bitmap?) -> Unit,
    private val filmColorProvider: () -> Int,
    private val finishProvider: () -> String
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
                    val inference = model.run(square.toRgbNchw())
                    val decoded = WrapVisionSegmentationDecoder.decode(
                        inference, classNames, modeProvider(), selectedPartProvider()
                    )
                    if (decoded != null) {
                        try {
                            val filmOverlay = createFilmOverlay(bitmap, decoded.mask)
                            onMask(filmOverlay)
                        } finally {
                            decoded.mask.recycle()
                        }
                        onResult(
                            "РАСПОЗНАНО ДЕТАЛЕЙ: ${decoded.detections} • УВЕРЕННОСТЬ: ${"%.2f".format(decoded.bestScore)}"
                        )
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

    /**
     * Upscale mask probabilities with bilinear filtering first, then apply
     * RF-DETR's 0-logit threshold. This avoids jagged enlarged 78x78 masks.
     */
    private fun createFilmOverlay(source: Bitmap, lowResolutionMask: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val scaledMask = Bitmap.createScaledBitmap(lowResolutionMask, width, height, true)
        try {
            val sourcePixels = IntArray(width * height)
            val maskPixels = IntArray(width * height)
            source.getPixels(sourcePixels, 0, width, 0, 0, width, height)
            scaledMask.getPixels(maskPixels, 0, width, 0, 0, width, height)
            val output = IntArray(width * height)

            val target = filmColorProvider()
            val finish = finishProvider()
            val tr = Color.red(target)
            val tg = Color.green(target)
            val tb = Color.blue(target)

            for (i in sourcePixels.indices) {
                val src = sourcePixels[i]
                // Mask bitmap stores sigmoid probabilities as grayscale.
                // Threshold only after it has been resized to source resolution.
                // Gray 128 represents the raw mask-logit threshold of zero.
                if (Color.red(maskPixels[i]) <= 127) {
                    output[i] = Color.TRANSPARENT
                    continue
                }

                val r = Color.red(src)
                val g = Color.green(src)
                val b = Color.blue(src)
                val luminance = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                val shade = when (finish) {
                    "МАТ" -> 0.62f + luminance * 0.52f
                    "САТИН" -> 0.42f + luminance * 0.78f
                    "МЕТАЛЛИК" -> 0.34f + luminance * 0.96f
                    "ПЕРЛАМУТР" -> 0.40f + luminance * 0.90f
                    "ХРОМ" -> 0.22f + luminance * 1.18f
                    "КАРБОН" -> 0.52f + luminance * 0.48f
                    else -> 0.30f + luminance * 0.90f
                }
                val highlight = when (finish) {
                    "ГЛЯНЕЦ", "ХРОМ" -> max(0f, luminance - 0.68f) * 0.24f
                    "МЕТАЛЛИК", "ПЕРЛАМУТР" -> max(0f, luminance - 0.55f) * 0.13f
                    else -> 0f
                }
                val filmR = (tr * shade + 255f * highlight).toInt().coerceIn(0, 255)
                val filmG = (tg * shade + 255f * highlight).toInt().coerceIn(0, 255)
                val filmB = (tb * shade + 255f * highlight).toInt().coerceIn(0, 255)
                val sourceMix = if (finish == "МАТ") 0.08f else 0.14f

                output[i] = Color.argb(
                    255,
                    (filmR * (1f - sourceMix) + r * sourceMix).toInt().coerceIn(0, 255),
                    (filmG * (1f - sourceMix) + g * sourceMix).toInt().coerceIn(0, 255),
                    (filmB * (1f - sourceMix) + b * sourceMix).toInt().coerceIn(0, 255)
                )
            }
            return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888)
        } finally {
            scaledMask.recycle()
        }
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
            val red = ((pixel shr 16) and 0xFF) / 255f
            val green = ((pixel shr 8) and 0xFF) / 255f
            val blue = (pixel and 0xFF) / 255f

            tensor[index] = (red - 0.485f) / 0.229f
            tensor[planeSize + index] = (green - 0.456f) / 0.224f
            tensor[planeSize * 2 + index] = (blue - 0.406f) / 0.225f
        }
        return tensor
    }

    companion object {
        private const val MIN_INTERVAL_MS = 650L
    }
}
