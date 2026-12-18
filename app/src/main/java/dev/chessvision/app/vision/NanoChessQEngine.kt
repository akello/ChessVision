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
class NanoChessQEngine(context: Context, private val diagnostics: File? = null, historical:Boolean=false) : FrameClassifier {
    private val geometry = ChessQEngine(context, diagnostics?.let { File(it, "geometry") })
    private val visualTracker = VisualBoardTracker(historical)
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

    /** Revalidate the grid in the archived reference image; this seeds geometry only. */
    fun seedArchivedAnchor(upright: Bitmap, fit: BoardFit): Boolean {
        val tracking = trackingImage(upright)
        try {
            val scaledFit = fit.scaled(tracking.width.toDouble() / upright.width,
                tracking.height.toDouble() / upright.height)
            return visualTracker.resolve(tracking, scaledFit) != null && visualTracker.source == "model-anchor"
        } finally { if (tracking !== upright) tracking.recycle() }
    }

    override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?): ChessQObservation =
        classifyFrame(bitmap,rotationDegrees,roi,true)

    /** Checked board geometry for historical Lite. A fresh LK/ORB match avoids
     * both model calls on ordinary frames; lost matches fall back to v2 capture. */
    fun locate(bitmap: Bitmap, rotationDegrees: Int): ChessQObservation {
        val started=System.nanoTime()
        val upright=if(rotationDegrees==0) bitmap else Bitmap.createBitmap(bitmap,0,0,
            bitmap.width,bitmap.height,Matrix().apply { postRotate(rotationDegrees.toFloat()) },true)
        val tracking=trackingImage(upright)
        try {
            val tracked=visualTracker.resolve(tracking,null)?.scaled(
                upright.width.toDouble() / tracking.width, upright.height.toDouble() / tracking.height)
            if(tracked!=null) return ChessQObservation(FloatArray(832) { Float.NaN },
                FloatArray(0),FloatArray(0),(System.nanoTime()-started)/1e6,
                Roi(0.0,0.0,upright.width.toDouble(),upright.height.toDouble()),
                upright.width,upright.height,effectiveFit=tracked,
                geometrySource=visualTracker.source)
        } finally {
            if(tracking!==upright) tracking.recycle()
            if(upright!==bitmap) upright.recycle()
        }
        return classifyFrame(bitmap,rotationDegrees,null,false)
    }

    private fun classifyFrame(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?, includePieces:Boolean): ChessQObservation {
        val totalStarted = System.nanoTime()
        val upright = if (rotationDegrees == 0) bitmap else Bitmap.createBitmap(bitmap, 0, 0,
            bitmap.width, bitmap.height, Matrix().apply { postRotate(rotationDegrees.toFloat()) }, true)
        val tracking = trackingImage(upright)
        try {
            val xScale = upright.width.toDouble() / tracking.width
            val yScale = upright.height.toDouble() / tracking.height
            val trackingRoi = roi?.let { Roi(it.x / xScale, it.y / yScale,
                it.width / xScale, it.height / yScale) }
            val detected = geometry.classify(tracking, 0, trackingRoi)
            val rect = detected.readRect
            val observation = detected.copy(readRect = Roi(rect.x * xScale, rect.y * yScale,
                rect.width * xScale, rect.height * yScale),
                frameWidth = upright.width, frameHeight = upright.height)
            var rawFit = BoardGeometry.fitBoard(detected.positions, detected.readRect)
            var fit = visualTracker.resolve(tracking, rawFit)
            var localizationRotation = 0
            // The v2 localizer is not rotation invariant on sparse positions. Search only
            // when fresh LK/model geometry is unavailable, on this same camera frame.
            // The fixed small tracking view is revalidated afresh; Nano still sees the full image.
            if (fit == null && roi == null) {
                for (turn in listOf(90, 180, 270)) {
                    val rotated = geometry.classify(tracking, turn)
                    val detected = BoardGeometry.fitBoard(rotated.positions, rotated.readRect)
                    if (!BoardGeometry.goodFit(detected)) continue
                    val mapped = GeometryRotation.toUpright(detected!!, turn, tracking.width, tracking.height)
                    fit = visualTracker.resolve(tracking, mapped)
                    if (fit != null) {
                        rawFit = mapped
                        localizationRotation = turn
                        break
                    }
                }
            }
            if (fit == null) return observation.copy(classes = FloatArray(832) { Float.NaN }, geometrySource = "lost",
                localizerSigma = rawFit?.sigma, inferenceMs = (System.nanoTime() - totalStarted) / 1e6)
            fit = fit.scaled(xScale, yScale)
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
            if(!includePieces) return observation.copy(classes=FloatArray(832) { Float.NaN },
                inferenceMs=(System.nanoTime()-totalStarted)/1e6,effectiveFit=fit,
                geometrySource=visualTracker.source,localizerSigma=rawFit?.sigma,
                localizationRotation=localizationRotation)
            val crop = PieceCrop.create(upright, fit)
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
            if (tracking !== upright) tracking.recycle()
            if (upright !== bitmap) upright.recycle()
        }
    }

    /** Keep LK, ORB and grid verification at the same 640-pixel scale as the
     * validated model capture; high-resolution pixels are retained for pieces. */
    private fun trackingImage(upright: Bitmap): Bitmap {
        val maxEdge = maxOf(upright.width, upright.height)
        if (maxEdge <= 640) return upright
        val scale = 640.0 / maxEdge
        return Bitmap.createScaledBitmap(upright,
            (upright.width * scale).roundToInt().coerceAtLeast(1),
            (upright.height * scale).roundToInt().coerceAtLeast(1), true)
    }

    private fun BoardFit.scaled(xScale: Double, yScale: Double): BoardFit =
        copy(corners = corners.map { Point(it.x * xScale, it.y * yScale) })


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
                val crop = PieceCrop.create(upright, validated.effectiveFit!!, input.padding) ?: return null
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
