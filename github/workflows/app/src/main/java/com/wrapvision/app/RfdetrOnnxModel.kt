package com.wrapvision.app

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer

/**
 * Thin Android wrapper for the exported WrapVision RF-DETR segmentation model.
 *
 * Model contract from the Colab export:
 * input  : [1, 3, 312, 312]
 * outputs: dets [1,100,4], labels [1,100,24], masks [1,100,78,78]
 *
 * This class deliberately exposes raw named tensors. Decoding class scores and
 * mask geometry belongs in the post-processor, where it can be validated
 * against the exact exported graph rather than guessed here.
 */
class RfdetrOnnxModel(context: Context) : AutoCloseable {

    data class TensorOutput(
        val name: String,
        val shape: LongArray,
        val values: FloatArray
    )

    data class Inference(
        val outputs: Map<String, TensorOutput>
    )

    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        val modelFile = File(context.filesDir, MODEL_FILE)
        if (!modelFile.exists() || modelFile.length() == 0L) {
            context.assets.open(MODEL_FILE).use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        require(modelFile.exists() && modelFile.length() > 0L) {
            "ONNX model file is missing or empty"
        }
        session = environment.createSession(modelFile.absolutePath, OrtSession.SessionOptions())
        val inputShape = (session.inputInfo.values.firstOrNull()?.info as? TensorInfo)?.shape
        require(inputShape != null && inputShape.contentEquals(EXPECTED_INPUT_SHAPE)) {
            "Unexpected RF-DETR input shape: ${inputShape?.contentToString()}"
        }
    }

    /**
     * Accepts RGB float data in NCHW order. Caller owns resizing and
     * normalization; no implicit image transform is applied here.
     */
    @Synchronized
    fun run(rgbNchw: FloatArray): Inference {
        require(rgbNchw.size == INPUT_ELEMENTS) {
            "Expected $INPUT_ELEMENTS input floats, got ${rgbNchw.size}"
        }
        val inputName = session.inputNames.first()
        val tensor = OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(rgbNchw),
            EXPECTED_INPUT_SHAPE
        )
        try {
            session.run(mapOf(inputName to tensor)).use { result ->
                val decoded = LinkedHashMap<String, TensorOutput>()
                for (name in session.outputNames) {
                    val value = result.get(name).orElseThrow {
                        IllegalStateException("ONNX output '$name' is missing")
                    }
                    val outputTensor = value as? OnnxTensor
                        ?: throw IllegalStateException("ONNX output '$name' is not a tensor")
                    val shape = outputTensor.info.shape
                    val buffer = outputTensor.floatBuffer
                    val values = FloatArray(buffer.remaining())
                    buffer.get(values)
                    decoded[name] = TensorOutput(name, shape, values)
                }
                return Inference(decoded)
            }
        } finally {
            tensor.close()
        }
    }

    override fun close() {
        session.close()
    }

    companion object {
        const val MODEL_FILE = "wrapvision_seg_nano_fp32.onnx"
        const val INPUT_SIZE = 312
        private const val INPUT_ELEMENTS = 3 * INPUT_SIZE * INPUT_SIZE
        private val EXPECTED_INPUT_SHAPE = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
    }
}
