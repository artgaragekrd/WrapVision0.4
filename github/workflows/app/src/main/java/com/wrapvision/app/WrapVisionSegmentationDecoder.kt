package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.exp

/**
 * RF-DETR raw-output decoder.
 *
 * dets:   [1,100,4] normalized cxcywh boxes
 * labels: [1,100,24] raw class logits (23 active classes + background)
 * masks:  [1,100,78,78] raw per-query mask logits
 *
 * RF-DETR masks are full-frame masks. They must be resized to the source
 * image, not placed inside each detection box. The box tensor is validated
 * but is not used to crop the masks.
 */
object WrapVisionSegmentationDecoder {
    data class Result(val mask: Bitmap, val detections: Int, val bestScore: Float)

    private data class Candidate(
        val query: Int,
        val classIndex: Int,
        val score: Float,
        val className: String
    )

    private const val QUERY_COUNT = 100
    private const val CLASS_COUNT = 23
    private const val MASK_SIZE = 78
    private const val SCORE_THRESHOLD = 0.45f
    private const val MAX_CANDIDATES = 300

    private val paintableBodyParts = setOf(
        "back_bumper", "back_door", "back_left_door", "back_right_door",
        "front_bumper", "front_door", "front_left_door", "front_right_door",
        "hood", "tailgate", "trunk", "left_mirror", "right_mirror"
    )

    fun decode(
        inference: RfdetrOnnxModel.Inference,
        classNames: List<String>,
        mode: String,
        selectedPart: String
    ): Result? {
        val dets = findOutput(inference, "dets")
        val labels = findOutput(inference, "labels")
        val masks = findOutput(inference, "masks")

        require(dets.shape.contentEquals(longArrayOf(1, QUERY_COUNT.toLong(), 4L))) {
            "Unexpected dets shape: ${dets.shape.contentToString()}"
        }
        require(labels.shape.contentEquals(longArrayOf(1, QUERY_COUNT.toLong(), 24L))) {
            "Unexpected labels shape: ${labels.shape.contentToString()}"
        }
        require(masks.shape.contentEquals(longArrayOf(1, QUERY_COUNT.toLong(), MASK_SIZE.toLong(), MASK_SIZE.toLong()))) {
            "Unexpected masks shape: ${masks.shape.contentToString()}"
        }
        require(classNames.size == CLASS_COUNT) {
            "Expected $CLASS_COUNT active classes, got ${classNames.size}"
        }

        // RF-DETR exports boxes as normalized cxcywh. Validate them and keep
        // their query association intact; segmentation masks themselves are
        // full-frame and are not cropped to these boxes.
        for (query in 0 until QUERY_COUNT) {
            val offset = query * 4
            if ((0..3).any { !dets.values[offset + it].isFinite() }) continue
        }

        // Match RF-DETR PostProcess: sigmoid every active class logit,
        // flatten query/class pairs, threshold, then keep the highest scores.
        // The last output class is the background slot and is excluded.
        val candidates = ArrayList<Candidate>()
        for (query in 0 until QUERY_COUNT) {
            val offset = query * 24
            for (classIndex in 0 until CLASS_COUNT) {
                val className = classNames[classIndex]
                val allowed = if (mode == MODE_PARTS) {
                    classMatchesPart(className, selectedPart)
                } else {
                    className in paintableBodyParts
                }
                if (!allowed) continue

                val logit = labels.values[offset + classIndex]
                if (!logit.isFinite()) continue
                val score = sigmoid(logit)
                if (score > SCORE_THRESHOLD) {
                    candidates.add(Candidate(query, classIndex, score, className))
                }
            }
        }

        if (candidates.isEmpty()) return null
        candidates.sortByDescending { it.score }
        val selected = candidates.take(MAX_CANDIDATES)
        if (selected.isEmpty()) return null

        // Combine selected per-instance logits using pixelwise maximum.
        // Keep logits until after interpolation: RF-DETR thresholds masks
        // after bilinear upsampling (logit > 0, equivalent to probability > .5).
        val combined = FloatArray(MASK_SIZE * MASK_SIZE) { Float.NEGATIVE_INFINITY }
        for (candidate in selected) {
            val offset = candidate.query * MASK_SIZE * MASK_SIZE
            for (pixel in combined.indices) {
                val value = masks.values[offset + pixel]
                if (value.isFinite() && value > combined[pixel]) {
                    combined[pixel] = value
                }
            }
        }

        // Encode sigmoid(mask logits) as grayscale. The analyzer bilinearly
        // resizes this bitmap to the original frame and thresholds afterwards.
        val pixels = IntArray(combined.size)
        var hasForeground = false
        for (i in combined.indices) {
            val logit = combined[i]
            val probability = if (logit.isFinite()) sigmoid(logit) else 0f
            val gray = (probability * 255f).toInt().coerceIn(0, 255)
            if (logit > 0f) hasForeground = true
            pixels[i] = Color.rgb(gray, gray, gray)
        }
        if (!hasForeground) return null

        return Result(
            Bitmap.createBitmap(pixels, MASK_SIZE, MASK_SIZE, Bitmap.Config.ARGB_8888),
            selected.size,
            selected.maxOf { it.score }
        )
    }

    private fun findOutput(
        inference: RfdetrOnnxModel.Inference,
        expectedName: String
    ): RfdetrOnnxModel.TensorOutput {
        return inference.outputs[expectedName]
            ?: inference.outputs.entries.firstOrNull {
                it.key.equals(expectedName, ignoreCase = true) ||
                    it.key.contains(expectedName, ignoreCase = true)
            }?.value
            ?: throw IllegalStateException("ONNX output '$expectedName' is missing")
    }

    private fun sigmoid(value: Float): Float {
        return if (value >= 0f) {
            1f / (1f + exp(-value))
        } else {
            val e = exp(value)
            e / (1f + e)
        }
    }

    private fun classMatchesPart(className: String, part: String): Boolean {
        val key = part.lowercase()
        return when {
            key.contains("капот") -> className == "hood"
            key.contains("бампер") && key.contains("перед") -> className == "front_bumper"
            key.contains("бампер") && key.contains("зад") -> className == "back_bumper"
            key.contains("двер") && key.contains("перед") && key.contains("лев") -> className == "front_left_door"
            key.contains("двер") && key.contains("перед") && key.contains("прав") -> className == "front_right_door"
            key.contains("двер") && key.contains("зад") && key.contains("лев") -> className == "back_left_door"
            key.contains("двер") && key.contains("зад") && key.contains("прав") -> className == "back_right_door"
            key.contains("багаж") -> className == "trunk" || className == "tailgate"
            key.contains("зеркал") && key.contains("лев") -> className == "left_mirror"
            key.contains("зеркал") && key.contains("прав") -> className == "right_mirror"
            else -> false
        }
    }

    private const val MODE_PARTS = "parts"
}
