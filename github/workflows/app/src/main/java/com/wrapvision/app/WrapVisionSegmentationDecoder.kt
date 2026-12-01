package com.wrapvision.app

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Decodes the exported RF-DETR segmentation tensors into a single binary mask.
 * Output contract: boxes [1,100,4], class scores [1,100,24], masks [1,100,78,78].
 */
object WrapVisionSegmentationDecoder {
    data class Result(val mask: Bitmap, val detections: Int, val bestScore: Float)

    private const val DETECTIONS = 100
    private const val CLASS_COUNT = 23
    private const val MASK_SIZE = 78
    private const val SCORE_THRESHOLD = 0.45f
    private const val MASK_THRESHOLD = 0.50f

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
        val dets = inference.outputs.values.firstOrNull { it.shape.contentEquals(longArrayOf(1, 100, 4)) } ?: return null
        val scores = inference.outputs.values.firstOrNull { it.shape.contentEquals(longArrayOf(1, 100, 24)) } ?: return null
        val masks = inference.outputs.values.firstOrNull { it.shape.contentEquals(longArrayOf(1, 100, 78, 78)) } ?: return null
        if (classNames.size != CLASS_COUNT) return null

        val alpha = ByteArray(MASK_SIZE * MASK_SIZE)
        var used = 0
        var best = 0f
        for (detection in 0 until DETECTIONS) {
            val scoreOffset = detection * 24
            var bestClass = -1
            var bestScore = 0f
            for (classIndex in 0 until CLASS_COUNT) {
                val score = probability(scores.values[scoreOffset + classIndex])
                if (score > bestScore) {
                    bestScore = score
                    bestClass = classIndex
                }
            }
            if (bestClass < 0 || bestScore < SCORE_THRESHOLD) continue
            val className = classNames[bestClass]
            val allowed = if (mode == MODE_PARTS) {
                classMatchesPart(className, selectedPart)
            } else {
                className in paintableBodyParts
            }
            if (!allowed) continue

            // Boxes are retained in the output contract and checked for finite values.
            val boxOffset = detection * 4
            if ((0..3).any { !dets.values[boxOffset + it].isFinite() }) continue

            val maskOffset = detection * MASK_SIZE * MASK_SIZE
            var contributes = false
            for (pixel in 0 until MASK_SIZE * MASK_SIZE) {
                val value = probability(masks.values[maskOffset + pixel])
                if (value >= MASK_THRESHOLD) {
                    alpha[pixel] = 0xFF.toByte()
                    contributes = true
                }
            }
            if (contributes) {
                used++
                best = max(best, bestScore)
            }
        }
        if (used == 0) return null

        val pixels = IntArray(MASK_SIZE * MASK_SIZE)
        for (i in pixels.indices) {
            val a = alpha[i].toInt() and 0xFF
            pixels[i] = Color.argb(a, 255, 255, 255)
        }
        return Result(
            Bitmap.createBitmap(pixels, MASK_SIZE, MASK_SIZE, Bitmap.Config.ARGB_8888),
            used,
            best
        )
    }

    private fun probability(value: Float): Float {
        if (!value.isFinite()) return 0f
        return if (value in 0f..1f) value else (1f / (1f + kotlin.math.exp(-value)))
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
