package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class ChessQObservation(
    val classes: FloatArray,
    val attention: FloatArray,
    val positions: FloatArray,
    val inferenceMs: Double,
)

interface FrameClassifier : AutoCloseable {
    fun classify(bitmap: Bitmap, rotationDegrees: Int): ChessQObservation
}

/** Raw ChessQ v2 inference; board localization and move tracking are separate stages. */
class ChessQEngine(context: Context) : FrameClassifier {
    private val interpreter: Interpreter
    private val outputIndices: Map<Int, Int>

    init {
        val descriptor = context.assets.openFd("chessq-v2.tflite")
        val model = descriptor.createInputStream().channel.use { channel ->
            channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.length)
        }
        descriptor.close()
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(1))
        val input = interpreter.getInputTensor(0)
        require(input.dataType() == DataType.UINT8 && input.shape().contentEquals(intArrayOf(1, 320, 320, 4))) {
            "Unexpected ChessQ input: ${input.dataType()} ${input.shape().contentToString()}"
        }
        val expected = mapOf(13 to 64 * 13, 2 to 64 * 2, 3 to 64 * 3)
        outputIndices = (0 until interpreter.outputTensorCount).associateBy { index ->
            val tensor = interpreter.getOutputTensor(index)
            val shape = tensor.shape()
            require(tensor.dataType() == DataType.FLOAT32 && shape.size == 3 &&
                    shape[0] == 1 && shape[1] == 64 && expected[shape[2]] == 64 * shape[2]) {
                "Unexpected ChessQ output: ${tensor.dataType()} ${shape.contentToString()}"
            }
            shape[2]
        }
        require(outputIndices.keys == expected.keys) { "ChessQ must have 13, 2 and 3 channel outputs" }
    }

    override fun classify(bitmap: Bitmap, rotationDegrees: Int): ChessQObservation {
        val upright = if (rotationDegrees == 0) bitmap else {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
        val scaled = Bitmap.createScaledBitmap(upright, 320, 320, true)
        try {
            val colors = IntArray(320 * 320)
            scaled.getPixels(colors, 0, 320, 0, 0, 320, 320)
            val input = ByteBuffer.allocateDirect(320 * 320 * 4).order(ByteOrder.nativeOrder())
            for (color in colors) {
                input.put((color shr 16).toByte())
                input.put((color shr 8).toByte())
                input.put(color.toByte())
                input.put((color ushr 24).toByte())
            }
            input.rewind()
            val outputs = outputIndices.mapValues { (_, index) ->
                ByteBuffer.allocateDirect(interpreter.getOutputTensor(index).numBytes())
                    .order(ByteOrder.nativeOrder())
            }
            val outputsByIndex: MutableMap<Int, Any> = outputIndices.map { (width, index) ->
                index to outputs.getValue(width)
            }.toMap().toMutableMap()
            val started = System.nanoTime()
            interpreter.runForMultipleInputsOutputs(arrayOf(input), outputsByIndex)
            val elapsedMs = (System.nanoTime() - started) / 1e6
            fun result(width: Int): FloatArray = FloatArray(64 * width).also { values ->
                outputs.getValue(width).rewind()
                outputs.getValue(width).asFloatBuffer().get(values)
            }
            return ChessQObservation(result(13), result(2), result(3), elapsedMs)
        } finally {
            if (scaled !== upright) scaled.recycle()
            if (upright !== bitmap) upright.recycle()
        }
    }

    override fun close() = interpreter.close()
}
