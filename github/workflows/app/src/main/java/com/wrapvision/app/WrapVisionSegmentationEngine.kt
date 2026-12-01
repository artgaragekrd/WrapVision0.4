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
 * RF-DETR Seg-Nano inference and instance-mask postprocessing.
 * Input: [1,3,312,312], outputs: dets [1,100,4],
 * labels [1,100,24], masks [1,100,78,78].
 */
class WrapVisionSegmentationEngine(modelFile: File) : AutoCloseable {
    companion object {
        private const val INPUT_SIZE = 312
        private const val QUERY_COUNT = 100
        private const val CLASS_COUNT = 23
        private const val OUTPUT_CLASSES = 24
        private const val MASK_SIZE = 78
        private const val SCORE_THRESHOLD = 0.45f
        private const val TOP_K = 300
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

    private data class Candidate(val query: Int, val classId: Int, val score: Float)

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        require(modelFile.isFile) { "Файл модели не найден: ${modelFile.absolutePath}" }
        val options = OrtSession.SessionOptions()
        session = try { env.createSession(modelFile.absolutePath, options) } finally { options.close() }
        val input = session.inputInfo.values.firstOrNull()?.info
            ?: error("У модели отсутствует вход")
        val shape = (input as? ai.onnxruntime.TensorInfo)?.shape
            ?: error("Вход модели не является тензором")
        require(shape.contentEquals(longArrayOf(1, 3, 312, 312))) {
            "Неожиданный размер входа модели: ${shape.contentToString()}"
        }
        require(session.outputNames.containsAll(listOf("dets", "labels", "masks"))) {
            "В ONNX отсутствуют выходы dets/labels/masks: ${session.outputNames}"
        }
    }

    @Synchronized
    fun infer(
        source: Bitmap,
        wholeBodyMode: Boolean,
        wrapColor: Int,
        selectedPartClass: String? = null
    ): List<DetectionMask> {
        require(source.width > 0 && source.height > 0)
        // Letterbox to preserve aspect ratio. Padding is ImageNet mean -> zero after normalization.
        val scale = min(INPUT_SIZE.toFloat() / source.width, INPUT_SIZE.toFloat() / source.height)
        val scaledWidth = (source.width * scale).toInt().coerceIn(1, INPUT_SIZE)
        val scaledHeight = (source.height * scale).toInt().coerceIn(1, INPUT_SIZE)
        val padLeft = (INPUT_SIZE - scaledWidth) / 2
        val padTop = (INPUT_SIZE - scaledHeight) / 2
        val resized = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
        val pixels = IntArray(scaledWidth * scaledHeight)
        resized.getPixels(pixels, 0, scaledWidth, 0, 0, scaledWidth, scaledHeight)
        if (resized !== source) resized.recycle()

        val plane = INPUT_SIZE * INPUT_SIZE
        val inputValues = FloatArray(3 * plane)
        for (y in 0 until scaledHeight) for (x in 0 until scaledWidth) {
            val p = pixels[y * scaledWidth + x]
            val i = (y + padTop) * INPUT_SIZE + x + padLeft
            inputValues[i] = (Color.red(p) / 255f - MEAN[0]) / STD[0]
            inputValues[plane + i] = (Color.green(p) / 255f - MEAN[1]) / STD[1]
            inputValues[2 * plane + i] = (Color.blue(p) / 255f - MEAN[2]) / STD[2]
        }

        val inputTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(inputValues), longArrayOf(1, 3, 312, 312)
        )
        try {
            session.run(mapOf(session.inputNames.first() to inputTensor)).use { result ->
                val boxes = tensorFloats(result.get("dets").get() as OnnxTensor)
                val logits = tensorFloats(result.get("labels").get() as OnnxTensor)
                val maskLogits = tensorFloats(result.get("masks").get() as OnnxTensor)
                require(boxes.size == QUERY_COUNT * 4) { "Неверная форма dets: ${boxes.size}" }
                require(logits.size == QUERY_COUNT * OUTPUT_CLASSES) { "Неверная форма labels: ${logits.size}" }
                require(maskLogits.size == QUERY_COUNT * MASK_SIZE * MASK_SIZE) { "Неверная форма masks: ${maskLogits.size}" }

                // RF-DETR uses independent sigmoid class scores. Rank query/class
                // pairs globally (top-300), rather than softmaxing classes per query.
                val candidates = ArrayList<Candidate>(QUERY_COUNT * CLASS_COUNT)
                for (q in 0 until QUERY_COUNT) {
                    val base = q * OUTPUT_CLASSES
                    for (c in 0 until CLASS_COUNT) {
                        val logit = logits[base + c]
                        if (!logit.isFinite()) continue
                        val score = sigmoid(logit)
                        if (score > SCORE_THRESHOLD) candidates.add(Candidate(q, c, score))
                    }
                }
                candidates.sortWith(
                    compareByDescending<Candidate> { it.score }
                        .thenBy { it.query * CLASS_COUNT + it.classId }
                )

                val selected = candidates.asSequence().take(TOP_K).filter {
                    WrapVisionClassMap.shouldApplyWrap(it.classId, wholeBodyMode, selectedPartClass)
                }.toList()

                val output = ArrayList<DetectionMask>(selected.size)
                for (candidate in selected) {
                    val q = candidate.query
                    val bi = q * 4
                    val cx = boxes[bi]
                    val cy = boxes[bi + 1]
                    val bw = boxes[bi + 2]
                    val bh = boxes[bi + 3]
                    if (!cx.isFinite() || !cy.isFinite() || !bw.isFinite() || !bh.isFinite() || bw <= 0f || bh <= 0f) continue

                    // Boxes are normalized cxcywh in model coordinates; invert letterbox.
                    val left = (((cx - bw / 2f) * INPUT_SIZE - padLeft) / scale).toInt().coerceIn(0, source.width)
                    val top = (((cy - bh / 2f) * INPUT_SIZE - padTop) / scale).toInt().coerceIn(0, source.height)
                    val right = (((cx + bw / 2f) * INPUT_SIZE - padLeft) / scale).toInt().coerceIn(0, source.width)
                    val bottom = (((cy + bh / 2f) * INPUT_SIZE - padTop) / scale).toInt().coerceIn(0, source.height)
                    if (right <= left || bottom <= top) continue

                    // IMPORTANT: RF-DETR segmentation masks are full-frame query masks.
                    // Do NOT crop them to the predicted detection box. Sample each output
                    // mask at its corresponding letterboxed source pixel and threshold
                    // interpolated logits at zero, matching the model's mask postprocess.
                    val maskOffset = q * MASK_SIZE * MASK_SIZE
                    val fullMask = ByteArray(source.width * source.height)
                    var foreground = false
                    for (y in 0 until source.height) {
                        val modelY = (y + 0.5f) * scale + padTop
                        if (modelY < 0f || modelY >= INPUT_SIZE) continue
                        val my = (modelY / INPUT_SIZE * MASK_SIZE - 0.5f)
                            .coerceIn(0f, (MASK_SIZE - 1).toFloat())
                        val y0 = my.toInt()
                        val y1 = min(y0 + 1, MASK_SIZE - 1)
                        val wy = my - y0
                        for (x in 0 until source.width) {
                            val modelX = (x + 0.5f) * scale + padLeft
                            if (modelX < 0f || modelX >= INPUT_SIZE) continue
                            val mx = (modelX / INPUT_SIZE * MASK_SIZE - 0.5f)
                                .coerceIn(0f, (MASK_SIZE - 1).toFloat())
                            val x0 = mx.toInt()
                            val x1 = min(x0 + 1, MASK_SIZE - 1)
                            val wx = mx - x0
                            val v00 = maskLogits[maskOffset + y0 * MASK_SIZE + x0]
                            val v01 = maskLogits[maskOffset + y0 * MASK_SIZE + x1]
                            val v10 = maskLogits[maskOffset + y1 * MASK_SIZE + x0]
                            val v11 = maskLogits[maskOffset + y1 * MASK_SIZE + x1]
                            val topValue = v00 * (1f - wx) + v01 * wx
                            val bottomValue = v10 * (1f - wx) + v11 * wx
                            if (topValue * (1f - wy) + bottomValue * wy > 0f) {
                                fullMask[y * source.width + x] = 1
                                foreground = true
                            }
                        }
                    }
                    if (foreground) output.add(
                        DetectionMask(
                            candidate.classId,
                            WrapVisionClassMap.classNames[candidate.classId],
                            candidate.score,
                            fullMask, left, top, right, bottom
                        )
                    )
                }
                return output.sortedByDescending { it.confidence }
            }
        } finally {
            inputTensor.close()
        }
    }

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

        // Confidence order gives deterministic ownership of overlapping pixels.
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
                    0.7152f * Color.green(original) + 0.0722f * Color.blue(original)) / 255f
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

    private fun sigmoid(value: Float): Float =
        if (value >= 0f) 1f / (1f + exp(-value))
        else {
            val e = exp(value)
            e / (1f + e)
        }

    private fun tensorFloats(tensor: OnnxTensor): FloatArray {
        val copy = tensor.floatBuffer.duplicate()
        copy.rewind()
        return FloatArray(copy.remaining()).also { copy.get(it) }
    }

    override fun close() {
        session.close()
    }
}
