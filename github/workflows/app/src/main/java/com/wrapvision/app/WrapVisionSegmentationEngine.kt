package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.Color
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Bitmap-to-mask inference for the exported WrapVision RF-DETR Seg-Nano model.
 *
 * Expected export: input [1,3,312,312], dets [1,100,4],
 * labels [1,100,24] (23 foreground classes + final no-object slot),
 * masks [1,100,78,78].
 */
class WrapVisionSegmentationEngine(
    modelFile: File
) : AutoCloseable {
    companion object {
        private const val INPUT_SIZE = 312
        private const val QUERY_COUNT = 100
        private const val CLASS_COUNT = 23
        private const val MASK_SIZE = 78
        private const val SCORE_THRESHOLD = 0.45f
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    data class DetectionMask(
        val classId: Int,
        val className: String,
        val confidence: Float,
        val mask: ByteArray,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    )

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        require(modelFile.isFile) { "Файл модели не найден: ${modelFile.absolutePath}" }
        val options = OrtSession.SessionOptions()
        session = try {
            env.createSession(modelFile.absolutePath, options)
        } finally {
            options.close()
        }
        val input = session.inputInfo.values.firstOrNull()?.info
            ?: error("У модели отсутствует вход")
        val shape = (input as? ai.onnxruntime.TensorInfo)?.shape
            ?: error("Вход модели не является тензором")
        require(shape.contentEquals(longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()))) {
            "Неожиданный размер входа модели: ${shape.contentToString()}"
        }
        require(session.outputNames.containsAll(listOf("dets", "labels", "masks"))) {
            "В ONNX отсутствуют ожидаемые выходы dets/labels/masks: ${session.outputNames}"
        }
    }

    @Synchronized
    fun infer(
        source: Bitmap,
        wholeBodyMode: Boolean,
        wrapColor: Int,
        selectedPartClass: String? = null
    ): List<DetectionMask> {
        // Letterbox instead of stretching the camera frame into a square.
        // This keeps vehicle proportions and lets us invert the transform exactly.
        val scale = min(INPUT_SIZE.toFloat() / source.width, INPUT_SIZE.toFloat() / source.height)
        val scaledWidth = (source.width * scale).toInt().coerceIn(1, INPUT_SIZE)
        val scaledHeight = (source.height * scale).toInt().coerceIn(1, INPUT_SIZE)
        val padLeft = (INPUT_SIZE - scaledWidth) / 2
        val padTop = (INPUT_SIZE - scaledHeight) / 2
        val resized = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
        val pixels = IntArray(scaledWidth * scaledHeight)
        resized.getPixels(pixels, 0, scaledWidth, 0, 0, scaledWidth, scaledHeight)
        if (resized !== source) resized.recycle()

        // Padding is the ImageNet mean, so normalized padding is exactly zero.
        val planeSize = INPUT_SIZE * INPUT_SIZE
        val inputValues = FloatArray(3 * planeSize)
        for (y in 0 until scaledHeight) {
            for (x in 0 until scaledWidth) {
                val pixel = pixels[y * scaledWidth + x]
                val index = (y + padTop) * INPUT_SIZE + x + padLeft
                inputValues[index] = (Color.red(pixel) / 255f - MEAN[0]) / STD[0]
                inputValues[planeSize + index] = (Color.green(pixel) / 255f - MEAN[1]) / STD[1]
                inputValues[2 * planeSize + index] = (Color.blue(pixel) / 255f - MEAN[2]) / STD[2]
            }
        }

        val inputTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(inputValues),
            longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        )
        try {
            session.run(mapOf(session.inputNames.first() to inputTensor)).use { result ->
                val boxes = tensorFloats(result.get("dets").get() as OnnxTensor)
                val logits = tensorFloats(result.get("labels").get() as OnnxTensor)
                val maskLogits = tensorFloats(result.get("masks").get() as OnnxTensor)

                require(boxes.size == QUERY_COUNT * 4) { "Неверная форма dets: ${boxes.size}" }
                require(logits.size == QUERY_COUNT * (CLASS_COUNT + 1)) {
                    "Неверная форма labels: ${logits.size}"
                }
                require(maskLogits.size == QUERY_COUNT * MASK_SIZE * MASK_SIZE) {
                    "Неверная форма masks: ${maskLogits.size}"
                }

                val detections = ArrayList<DetectionMask>()
                for (query in 0 until QUERY_COUNT) {
                    // RF-DETR DETR classification head is mutually exclusive:
                    // apply softmax over all 23 classes plus the no-object channel.
                    val classOffset = query * (CLASS_COUNT + 1)
                    var maxLogit = Float.NEGATIVE_INFINITY
                    for (classId in 0..CLASS_COUNT) {
                        maxLogit = max(maxLogit, logits[classOffset + classId])
                    }
                    var denominator = 0.0
                    for (classId in 0..CLASS_COUNT) {
                        denominator += exp((logits[classOffset + classId] - maxLogit).toDouble())
                    }
                    var bestClass = -1
                    var bestScore = 0f
                    for (classId in 0 until CLASS_COUNT) {
                        val score = (exp((logits[classOffset + classId] - maxLogit).toDouble()) / denominator).toFloat()
                        if (score > bestScore) {
                            bestScore = score
                            bestClass = classId
                        }
                    }
                    if (bestClass < 0 || bestScore < SCORE_THRESHOLD) continue
                    if (!WrapVisionClassMap.shouldApplyWrap(bestClass, wholeBodyMode, selectedPartClass)) continue

                    // Exported boxes are normalized center-x/center-y/width/height.
                    // Convert their model-space coordinates back to the original frame.
                    val boxOffset = query * 4
                    val cx = boxes[boxOffset].coerceIn(0f, 1f) * INPUT_SIZE
                    val cy = boxes[boxOffset + 1].coerceIn(0f, 1f) * INPUT_SIZE
                    val bw = boxes[boxOffset + 2].coerceIn(0f, 1f) * INPUT_SIZE
                    val bh = boxes[boxOffset + 3].coerceIn(0f, 1f) * INPUT_SIZE
                    if (bw <= 0f || bh <= 0f) continue
                    val left = (((cx - bw / 2f - padLeft) / scale).toInt()).coerceIn(0, source.width)
                    val top = (((cy - bh / 2f - padTop) / scale).toInt()).coerceIn(0, source.height)
                    val right = (((cx + bw / 2f - padLeft) / scale).toInt()).coerceIn(0, source.width)
                    val bottom = (((cy + bh / 2f - padTop) / scale).toInt()).coerceIn(0, source.height)
                    if (right <= left || bottom <= top) continue

                    val offset = query * MASK_SIZE * MASK_SIZE
                    val smallMask = maskLogits.copyOfRange(offset, offset + MASK_SIZE * MASK_SIZE)
                    val fullMask = ByteArray(source.width * source.height)

                    // Sample the low-resolution mask in letterboxed model coordinates.
                    // This avoids stretching the 78x78 mask over the wrong aspect ratio.
                    for (y in top until bottom) {
                        val my = (((y + 0.5f) * scale + padTop) / INPUT_SIZE * MASK_SIZE)
                            .coerceIn(0f, (MASK_SIZE - 1).toFloat())
                        val y0 = my.toInt()
                        val y1 = min(y0 + 1, MASK_SIZE - 1)
                        val wy = my - y0
                        for (x in left until right) {
                            val mx = (((x + 0.5f) * scale + padLeft) / INPUT_SIZE * MASK_SIZE)
                                .coerceIn(0f, (MASK_SIZE - 1).toFloat())
                            val x0 = mx.toInt()
                            val x1 = min(x0 + 1, MASK_SIZE - 1)
                            val wx = mx - x0
                            val v00 = smallMask[y0 * MASK_SIZE + x0]
                            val v01 = smallMask[y0 * MASK_SIZE + x1]
                            val v10 = smallMask[y1 * MASK_SIZE + x0]
                            val v11 = smallMask[y1 * MASK_SIZE + x1]
                            val topValue = v00 * (1f - wx) + v01 * wx
                            val bottomValue = v10 * (1f - wx) + v11 * wx
                            val value = topValue * (1f - wy) + bottomValue * wy
                            // RF-DETR mask output is a logit; zero is sigmoid(0.5).
                            if (value > 0f) fullMask[y * source.width + x] = 1
                        }
                    }

                    if (fullMask.any { it.toInt() != 0 }) {
                        detections.add(
                            DetectionMask(
                                bestClass,
                                WrapVisionClassMap.classNames[bestClass],
                                bestScore,
                                fullMask,
                                left, top, right, bottom
                            )
                        )
                    }
                }
                return detections.sortedByDescending { it.confidence }
            }
        } finally {
            inputTensor.close()
        }
    }

    /** Creates a transparent ARGB overlay from the selected instance masks. */
    fun renderOverlay(
        source: Bitmap,
        detections: List<DetectionMask>,
        wrapColor: Int,
        finish: String = "ГЛЯНЕЦ",
        alpha: Int = 255
    ): Bitmap {
        val width = source.width
        val height = source.height
        val sourcePixels = IntArray(width * height)
        source.getPixels(sourcePixels, 0, width, 0, 0, width, height)
        val output = IntArray(width * height)
        val painted = BooleanArray(width * height)
        val baseR = Color.red(wrapColor)
        val baseG = Color.green(wrapColor)
        val baseB = Color.blue(wrapColor)
        val a = alpha.coerceIn(0, 255)

        // Detections arrive confidence-sorted. The first mask owns overlapping
        // pixels, preventing duplicate panels from repeatedly painting the same area.
        for (detection in detections) {
            val mask = detection.mask
            if (mask.size != width * height) continue
            for (i in mask.indices) {
                if (mask[i].toInt() == 0 || painted[i]) continue
                painted[i] = true
                val original = sourcePixels[i]
                val x = i % width
                val y = i / width
                val luminance = (0.2126f * Color.red(original) +
                    0.7152f * Color.green(original) +
                    0.0722f * Color.blue(original)) / 255f
                val highlight = max(0f, luminance - 0.58f)
                var shade = when (finish) {
                    "МАТ" -> (0.68f + luminance * 0.42f).coerceIn(0.62f, 1.08f)
                    "САТИН" -> (0.50f + luminance * 0.68f + highlight * 0.10f).coerceIn(0.48f, 1.20f)
                    "МЕТАЛЛИК" -> (0.40f + luminance * 0.82f + highlight * 0.32f).coerceIn(0.38f, 1.34f)
                    "ПЕРЛАМУТР" -> (0.42f + luminance * 0.80f + highlight * 0.28f).coerceIn(0.40f, 1.34f)
                    "ХРОМ" -> (0.28f + luminance * 1.05f + highlight * 0.48f).coerceIn(0.25f, 1.48f)
                    "КАРБОН" -> (0.34f + luminance * 0.68f).coerceIn(0.32f, 1.08f)
                    else -> (0.38f + luminance * 0.92f + highlight * 0.26f).coerceIn(0.36f, 1.36f)
                }

                // A restrained directional sheen makes finishes visibly distinct
                // without replacing the original panel's light and shadow structure.
                if (finish == "МЕТАЛЛИК" || finish == "ПЕРЛАМУТР") {
                    val grain = if (((x * 13 + y * 7) and 7) == 0) 0.035f else 0f
                    shade = (shade + grain).coerceIn(0.25f, 1.5f)
                } else if (finish == "КАРБОН") {
                    val weave = if (((x / 3 + y / 3) and 1) == 0) 0.92f else 1.06f
                    shade = (shade * weave).coerceIn(0.25f, 1.25f)
                }

                output[i] = Color.argb(
                    a,
                    (baseR * shade).toInt().coerceIn(0, 255),
                    (baseG * shade).toInt().coerceIn(0, 255),
                    (baseB * shade).toInt().coerceIn(0, 255)
                )
            }
        }
        return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun tensorFloats(tensor: OnnxTensor): FloatArray {
        val buffer = tensor.floatBuffer
        val copy = buffer.duplicate()
        copy.rewind()
        val values = FloatArray(copy.remaining())
        copy.get(values)
        return values
    }

    private fun resizeMaskBilinear(input: FloatArray, outWidth: Int, outHeight: Int): ByteArray {
        val output = ByteArray(outWidth * outHeight)
        val scaleX = MASK_SIZE.toFloat() / outWidth
        val scaleY = MASK_SIZE.toFloat() / outHeight
        for (y in 0 until outHeight) {
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (MASK_SIZE - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, MASK_SIZE - 1)
            val wy = fy - y0
            for (x in 0 until outWidth) {
                val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (MASK_SIZE - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, MASK_SIZE - 1)
                val wx = fx - x0
                val v00 = input[y0 * MASK_SIZE + x0]
                val v01 = input[y0 * MASK_SIZE + x1]
                val v10 = input[y1 * MASK_SIZE + x0]
                val v11 = input[y1 * MASK_SIZE + x1]
                val top = v00 * (1f - wx) + v01 * wx
                val bottom = v10 * (1f - wx) + v11 * wx
                val value = top * (1f - wy) + bottom * wy
                if (value > 0f) output[y * outWidth + x] = 1
            }
        }
        return output
    }

    override fun close() {
        session.close()
    }
}
