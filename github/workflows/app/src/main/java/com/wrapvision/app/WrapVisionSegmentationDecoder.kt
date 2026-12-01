package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.exp

/**
 * RF-DETR post-processing matching rfdetr.models.postprocess.PostProcess.
 * dets [1,100,4] = normalized cxcywh; labels [1,100,24] = raw logits;
 * masks [1,100,78,78] = raw full-frame mask logits.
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
    private const val OUTPUT_CLASS_COUNT = 24
    private const val MASK_SIZE = 78
    private const val SCORE_THRESHOLD = 0.45f
    private const val NUM_SELECT = 300
    private const val LOGIT_CLAMP = 8f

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
        require(labels.shape.contentEquals(longArrayOf(1, QUERY_COUNT.toLong(), OUTPUT_CLASS_COUNT.toLong()))) {
            "Unexpected labels shape: ${labels.shape.contentToString()}"
        }
        require(masks.shape.contentEquals(longArrayOf(1, QUERY_COUNT.toLong(), MASK_SIZE.toLong(), MASK_SIZE.toLong()))) {
            "Unexpected masks shape: ${masks.shape.contentToString()}"
        }
        require(classNames.size == CLASS_COUNT) {
            "Expected $CLASS_COUNT active classes, got ${classNames.size}"
        }

        // Match upstream RF-DETR: sigmoid all 23 class logits, flatten the
        // query x class grid, rank globally, and keep the top 300 pairs.
        // The 24th output slot is not in class_names.json and is excluded.
        val all = ArrayList<Candidate>(QUERY_COUNT * CLASS_COUNT)
        for (query in 0 until QUERY_COUNT) {
            val offset = query * OUTPUT_CLASS_COUNT
            for (classIndex in 0 until CLASS_COUNT) {
                val logit = labels.values[offset + classIndex]
                if (!logit.isFinite()) continue
                all.add(Candidate(query, classIndex, sigmoid(logit), classNames[classIndex]))
            }
        }
        if (all.isEmpty()) return null

        all.sortWith(
            compareByDescending<Candidate> { it.score }
                .thenBy { it.query * CLASS_COUNT + it.classIndex }
        )
        val selected = all.take(NUM_SELECT).filter { candidate ->
            if (candidate.score <= SCORE_THRESHOLD) return@filter false
            if (mode == MODE_PARTS) {
                classMatchesPart(candidate.className, selectedPart)
            } else {
                candidate.className in paintableBodyParts
            }
        }
        if (selected.isEmpty()) return null

        // Upstream PostProcess gathers the selected query mask logits, then
        // bilinearly upsamples logits and thresholds at 0.0. Preserve the
        // raw-logit boundary through Android bitmap resizing by encoding a
        // linear [-8,+8] logit ramp into grayscale (128 == logit 0).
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

        val pixels = IntArray(combined.size)
        var hasForeground = false
        for (i in combined.indices) {
            val logit = combined[i]
            if (logit > 0f) hasForeground = true
            val normalized = ((logit.coerceIn(-LOGIT_CLAMP, LOGIT_CLAMP) + LOGIT_CLAMP) /
                (2f * LOGIT_CLAMP))
            val gray = (normalized * 255f).toInt().coerceIn(0, 255)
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
    ): RfdetrOnnxModel.TensorOutput =
        inference.outputs[expectedName]
            ?: inference.outputs.entries.firstOrNull {
                it.key.equals(expectedName, ignoreCase = true) ||
                    it.key.contains(expectedName, ignoreCase = true)
            }?.value
            ?: throw IllegalStateException("ONNX output '$expectedName' is missing")

    private fun sigmoid(value: Float): Float =
        if (value >= 0f) 1f / (1f + exp(-value))
        else {
            val e = exp(value)
            e / (1f + e)
        }

    private fun classMatchesPart(className: String, part: String): Boolean {
        val key = part.lowercase()
        return when {
            key.contains("капот") -> className == "hood"
            key.contains("бампер") && key.contains("перед") -> className == "front_bumper"
            key.contains("бампер") && key.contains("зад") -> className == "back_bumper"
            key.contains("двер") && key.contains("перед") &&
                (key.contains("лев") || key.contains("прав")) ->
                className == "front_door" || className == "front_left_door" || className == "front_right_door"
            key.contains("двер") && key.contains("зад") &&
                (key.contains("лев") || key.contains("прав")) ->
                className == "back_door" || className == "back_left_door" || className == "back_right_door"
            key.contains("багаж") -> className == "trunk" || className == "tailgate"
            key.contains("зеркал") && key.contains("лев") -> className == "left_mirror"
            key.contains("зеркал") && key.contains("прав") -> className == "right_mirror"
            else -> false
        }
    }

    private const val MODE_PARTS = "parts"
}
