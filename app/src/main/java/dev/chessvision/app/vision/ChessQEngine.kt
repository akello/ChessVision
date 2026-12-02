package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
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
    val readRect: Roi,
    val frameWidth: Int,
    val frameHeight: Int,
    // Validated geometry actually used for Nano's crop; raw positions remain diagnostic data.
    val effectiveFit: BoardFit? = null,
    val geometrySource: String = "model",
    val localizerSigma: Double? = null,
    val pieceInput: String = "model",
    val localizationRotation: Int = 0,
)

enum class AlternativePieceInput(val label: String, val cropRotation: Int?, val padding: Double = AutoCrop.PAD) {
    FULL_FRAME("full-frame", null),
    CROP_90("board-crop-90", 90),
    CROP_180("board-crop-180", 180),
    CROP_270("board-crop-270", 270),
    COMPACT_0("compact-crop-0", 0, .05),
    COMPACT_90("compact-crop-90", 90, .05),
    COMPACT_180("compact-crop-180", 180, .05),
    COMPACT_270("compact-crop-270", 270, .05),
    WIDE_0("wide-crop-0", 0, .20),
    WIDE_90("wide-crop-90", 90, .20),
    WIDE_180("wide-crop-180", 180, .20),
    WIDE_270("wide-crop-270", 270, .20),
}

interface FrameClassifier : AutoCloseable {
    fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi? = null): ChessQObservation
    /** Optional fresh alternative, on the SAME bitmap whose geometry was just validated.
     * Call only within this frame's analysis; never reuse the observation on a later frame.
     */
    fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation): ChessQObservation? = null
    val alternativeInputs: List<AlternativePieceInput> get() = listOf(AlternativePieceInput.FULL_FRAME)
    fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation,
        input: AlternativePieceInput): ChessQObservation? =
        if (input == AlternativePieceInput.FULL_FRAME) classifyAlternative(bitmap, rotationDegrees, validated) else null
}

/**
 * Raw ChessQ v2 inference; crop preprocessing follows ChessCamRecorder v0.4.2 model.ts.
 * MIT, Copyright (c) 2026 ChessCam.
 */
class ChessQEngine(context: Context, private val diagnosticDirectory: java.io.File? = null) : FrameClassifier {
    private var diagnosticReads = 0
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

    override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?): ChessQObservation {
        val upright = if (rotationDegrees == 0) bitmap else {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
        val rect = roi ?: Roi(0.0, 0.0, upright.width.toDouble(), upright.height.toDouble())
        require(rect.width > 0 && rect.height > 0)
        val scaled = if (roi == null) Bitmap.createScaledBitmap(upright, 320, 320, true) else {
            Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).also { output ->
                val canvas = Canvas(output)
                canvas.drawColor(Color.BLACK)
                val sx = 320.0 / roi.width
                val sy = 320.0 / roi.height
                canvas.drawBitmap(
                    upright, null,
                    RectF(
                        (-roi.x * sx).toFloat(),
                        (-roi.y * sy).toFloat(),
                        ((upright.width - roi.x) * sx).toFloat(),
                        ((upright.height - roi.y) * sy).toFloat(),
                    ),
                    Paint(Paint.FILTER_BITMAP_FLAG),
                )
            }
        }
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
            val observation = ChessQObservation(result(13), result(2), result(3), elapsedMs, rect, upright.width, upright.height)
            if (diagnosticDirectory != null && ++diagnosticReads == 10) {
                diagnosticDirectory.mkdirs()
                fun save(name: String, image: Bitmap) {
                    java.io.File(diagnosticDirectory, name).outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
                save("sensor.png", bitmap)
                save("upright.png", upright)
                save("input.png", scaled)
                val bytes = ByteArray(input.capacity())
                input.duplicate().apply { rewind() }.get(bytes)
                java.io.File(diagnosticDirectory, "input.rgba").writeBytes(bytes)
                val metadata = org.json.JSONObject().apply {
                    put("rotationDegrees", rotationDegrees)
                    put("frameWidth", upright.width)
                    put("frameHeight", upright.height)
                    put("roi", org.json.JSONArray(listOf(rect.x, rect.y, rect.width, rect.height)))
                    put("classes", org.json.JSONArray(observation.classes.toList()))
                    put("positions", org.json.JSONArray(observation.positions.toList()))
                }
                java.io.File(diagnosticDirectory, "metadata.json").writeText(metadata.toString())
                android.util.Log.i("ChessVision", "INPUT_CAPTURE_COMPLETE")
            }
            return observation
        } finally {
            if (scaled !== upright) scaled.recycle()
            if (upright !== bitmap) upright.recycle()
        }
    }

    override fun close() = interpreter.close()
}
