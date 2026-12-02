package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.OnnxJavaType
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.roundToInt

/** ChessCam v2 supplies geometry only; Nano V6 supplies piece probabilities.
 * Weights: PolyForm Noncommercial 1.0.0, Required Notice: Copyright (c) 2026 Joël Seytre.
 * Contract: third_party/chessq-nano-v6/contract.json. CPU only; never downloads resources.
 */
class NanoChessQEngine(context: Context, private val diagnostics: File? = null) : FrameClassifier {
    private val geometry = ChessQEngine(context, diagnostics?.let { File(it, "geometry") })
    private val visualTracker = VisualBoardTracker()
    private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1)
        options.setInterOpNumThreads(1)
        environment.createSession(context.assets.open("chessq-nano-v6.onnx").use { it.readBytes() }, options)
    }
    private var reads = 0
    private var savedAnchor = false
    init {
        val input = session.inputInfo.getValue("image").info as TensorInfo
        val output = session.outputInfo.getValue("logits").info as TensorInfo
        require(input.type == OnnxJavaType.FLOAT && input.shape.contentEquals(longArrayOf(1, 3, 384, 384)))
        require(output.type == OnnxJavaType.FLOAT && output.shape.contentEquals(longArrayOf(1, 64, 13)))
    }

    override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?): ChessQObservation {
        val totalStarted = System.nanoTime()
        val observation = geometry.classify(bitmap, rotationDegrees, roi)
        var rawFit = BoardGeometry.fitBoard(observation.positions, observation.readRect)
        val upright = if (rotationDegrees == 0) bitmap else Bitmap.createBitmap(bitmap, 0, 0,
            bitmap.width, bitmap.height, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true)
        try {
            var fit = visualTracker.resolve(upright, rawFit)
            var localizationRotation = 0
            // The v2 localizer is not rotation invariant on sparse positions. Search only
            // when fresh LK/model geometry is unavailable, on this same full camera frame.
            // Nano never receives the rotated image or the v2 piece probabilities.
            if (fit == null && roi == null) {
                for (turn in listOf(90, 180, 270)) {
                    val rotated = geometry.classify(upright, turn)
                    val detected = BoardGeometry.fitBoard(rotated.positions, rotated.readRect)
                    if (!BoardGeometry.goodFit(detected)) continue
                    val mapped = GeometryRotation.toUpright(detected!!, turn, upright.width, upright.height)
                    fit = visualTracker.resolve(upright, mapped)
                    if (fit != null) {
                        rawFit = mapped
                        localizationRotation = turn
                        break
                    }
                }
            }
            if (fit == null) return observation.copy(classes = FloatArray(832) { Float.NaN }, geometrySource = "lost",
                localizerSigma = rawFit?.sigma, inferenceMs = (System.nanoTime() - totalStarted) / 1e6)
            // Debug-only, explicitly requested capture of the same fresh image and validated fit.
            val capture = diagnostics?.let { File(it, "capture-frame") }
            if (capture?.exists() == true) {
                File(diagnostics, "fresh.png").outputStream().use { check(upright.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                File(diagnostics, "fresh-fit.json").writeText(org.json.JSONObject().apply {
                    put("sigma", fit.sigma); put("inliers", fit.inliers)
                    put("source", visualTracker.source)
                    put("corners", org.json.JSONArray(fit.corners.map { listOf(it.x, it.y) }))
                }.toString(2))
                reads = 9
                check(capture.delete())
            }
            if (diagnostics != null && !savedAnchor && visualTracker.source == "model-anchor") {
                diagnostics.mkdirs()
                File(diagnostics, "anchor.png").outputStream().use { check(upright.compress(Bitmap.CompressFormat.PNG,100,it)) }
                File(diagnostics, "anchor-fit.json").writeText(org.json.JSONObject().apply {
                    put("sigma",fit.sigma); put("inliers",fit.inliers)
                    put("corners",org.json.JSONArray(fit.corners.map { listOf(it.x,it.y) }))
                }.toString(2))
                savedAnchor = true
            }
            val crop = pieceCrop(upright, fit)
                ?: return observation.copy(classes = FloatArray(832) { Float.NaN })
            try {
                val probabilities = inferPieces(crop, "board-crop")
                return observation.copy(classes = probabilities, inferenceMs = (System.nanoTime() - totalStarted) / 1e6,
                    effectiveFit = fit, geometrySource = visualTracker.source, localizerSigma = rawFit?.sigma,
                    pieceInput = "board-crop", localizationRotation = localizationRotation)
            } finally {
                crop.recycle()
            }
        } finally {
            if (upright !== bitmap) upright.recycle()
        }
    }


    override val alternativeInputs = AlternativePieceInput.entries.toList()

    override fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation) =
        classifyAlternative(bitmap, rotationDegrees, validated, AlternativePieceInput.FULL_FRAME)

    override fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation,
        input: AlternativePieceInput): ChessQObservation? {
        if (!BoardGeometry.goodFit(validated.effectiveFit) || validated.geometrySource == "lost" ||
            validated.classes.any { !it.isFinite() }) return null
        val started = System.nanoTime()
        val upright = if (rotationDegrees == 0) bitmap else Bitmap.createBitmap(bitmap, 0, 0,
            bitmap.width, bitmap.height, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true)
        try {
            if (upright.width != validated.frameWidth || upright.height != validated.frameHeight) return null
            val probabilities = if (input.cropRotation == null) inferPieces(upright, input.label) else {
                val crop = pieceCrop(upright, validated.effectiveFit!!, input.padding) ?: return null
                try {
                    val rotated = Bitmap.createBitmap(crop,0,0,crop.width,crop.height,
                        Matrix().apply { postRotate(input.cropRotation.toFloat()) },true)
                    try { inferPieces(rotated, input.label) } finally { if (rotated !== crop) rotated.recycle() }
                } finally { crop.recycle() }
            }
            return validated.copy(classes = probabilities, pieceInput = input.label,
                inferenceMs = (System.nanoTime() - started) / 1e6)
        } finally { if (upright !== bitmap) upright.recycle() }
    }

    private fun pieceCrop(upright: Bitmap, fit: BoardFit, padding: Double = AutoCrop.PAD): Bitmap? {
        val rect = AutoCrop.padBox(BoardGeometry.boundingBox(fit.corners), pad = padding)
        val left = rect.x.roundToInt(); val top = rect.y.roundToInt()
        val width = (rect.x + rect.width).roundToInt() - left
        val height = (rect.y + rect.height).roundToInt() - top
        if (width !in 32..upright.width * 2 || height !in 32..upright.height * 2) return null
        return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also { crop ->
            Canvas(crop).apply { drawColor(Color.BLACK); drawBitmap(upright,-left.toFloat(),-top.toFloat(),null) }
        }
    }

    private fun inferPieces(inputImage: Bitmap, kind: String): FloatArray {
        val width = inputImage.width
        val height = inputImage.height
        val pixels = IntArray(width * height)
        inputImage.getPixels(pixels, 0, width, 0, 0, width, height)
        val input = NanoInput.prepare(pixels, width, height)
        val started = System.nanoTime()
        val logits = OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), longArrayOf(1, 3, 384, 384)).use { tensor ->
            session.run(mapOf("image" to tensor)).use { result ->
                val output = result.get("logits").get() as OnnxTensor
                FloatArray(832).also { output.floatBuffer.get(it) }
            }
        }
        val inferenceMs = (System.nanoTime() - started) / 1e6
        val probabilities = FloatArray(832)
        for (square in 0 until 64) {
            val offset = square * 13
            val max = (0 until 13).maxOf { logits[offset + it] }
            var sum = 0.0
            for (label in 0 until 13) { probabilities[offset + label] = exp((logits[offset + label] - max).toDouble()).toFloat(); sum += probabilities[offset + label] }
            for (label in 0 until 13) probabilities[offset + label] = (probabilities[offset + label] / sum).toFloat()
        }
        if (diagnostics != null && ++reads == 10) {
            diagnostics.mkdirs()
            File(diagnostics, "crop.png").outputStream().use { check(inputImage.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val bytes = ByteBuffer.allocate(input.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asFloatBuffer().put(input)
            File(diagnostics, "input.f32").writeBytes(bytes.array())
            File(diagnostics, "probabilities.json").writeText(org.json.JSONArray(probabilities.toList()).toString())
            android.util.Log.i("ChessVision", "NANO_CAPTURE_COMPLETE inferenceMs=$inferenceMs crop=${width}x$height pieceInput=$kind")
        }
        return probabilities
    }

    override fun close() { session.close(); geometry.close(); visualTracker.close() }
}
