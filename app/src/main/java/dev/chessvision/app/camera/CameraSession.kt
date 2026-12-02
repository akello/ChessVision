package dev.chessvision.app.camera

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import dev.chessvision.app.vision.FrameClassifier
import dev.chessvision.app.vision.PositionCandidate
import dev.chessvision.app.vision.VisionPipeline
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.game.BeamMoveTracker
import java.io.File
import java.util.concurrent.Executors

/** Owns CameraX use cases and serializes all LiteRT calls on one analysis thread. */
class CameraSession(
    private val activity: ComponentActivity,
    private val previewView: PreviewView,
    private val classifier: FrameClassifier,
    private val onStatus: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onInference: (Int, Double) -> Unit,
    private val onPosition: (PositionCandidate?) -> Unit,
    private val onGame: (BayesianMoveTracker.Snapshot) -> Unit,
    private val onRecording: (Boolean, String?) -> Unit,
    private val diagnosticOutput: File? = null,
    private val roiComparisonOutput: File? = null,
    private val compareFullFrame: Boolean = false,
    initialMoves: String = "",
) : AutoCloseable {
    private val tag = "ChessVision"
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    // Paired diagnostics retain their crop baseline; normal recognition prefers a good full-frame read.
    private val vision = VisionPipeline(classifier,
        roiScale = if (roiComparisonOutput != null && !compareFullFrame) 1.0 else 1.4,
        preferFullFrame = roiComparisonOutput == null)
    private val roiProbe = roiComparisonOutput?.let { dev.chessvision.app.vision.RoiSequenceProbe(classifier, it, compareFullFrame, initialMoves) }
    private val tracker = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(initialMoves) }
    private val provisionalFilter = dev.chessvision.app.game.ProvisionalMoveFilter()
    private val legalObservations = dev.chessvision.app.game.LegalObservationMatcher()
    private var lastGame = tracker.snapshot()
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var closed = false
    private var lastAnalyzedAt = 0L
    private var inferenceCount = 0
    private var analyzedFrames = 0
    private var lastReportedInferenceCount = 0
    private var diagnosticFrames = 0
    // Only present in explicitly enabled debug sessions. ADB can rearm capture without
    // restarting the camera and losing its visually validated reference.
    private val diagnosticTrigger = diagnosticOutput?.let { File(it.parentFile, "capture-tracker") }

    fun start() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (closed) return@addListener
            try {
                val cameraProvider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                imageAnalysis.setAnalyzer(executor, ::analyze)
                val capture = VideoCapture.withOutput(
                    Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build()
                )
                cameraProvider.bindToLifecycle(
                    activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis, capture
                )
                provider = cameraProvider
                analysis = imageAnalysis
                videoCapture = capture
                onStatus("Камера активна · анализ кадров")
                onGame(tracker.snapshot())
                Log.i(tag, "CAMERA_READY")
                onReady()
            } catch (error: Exception) {
                Log.e(tag, "CAMERA_FAILED", error)
                onStatus("Не удалось запустить камеру: ${error.message}")
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalyzedAt < 250) return
            val frameInterval = now - lastAnalyzedAt
            lastAnalyzedAt = now
            if (diagnosticTrigger?.delete() == true) {
                diagnosticFrames = 0
                Log.i(tag, "DIAGNOSTIC_REARMED")
            }
            val bitmap = image.toBitmap()
            try {
                val fen = tracker.snapshot().fen
                val result = vision.analyze(bitmap, image.imageInfo.rotationDegrees, now,
                    recoveryKey = if (roiProbe == null) { p -> legalObservations.recoveryKey(fen, p) } else null,
                    acceptsObservation = if (roiProbe == null) { p -> legalObservations.matches(fen, p) } else null)
                roiProbe?.observe(bitmap, image.imageInfo.rotationDegrees, now, result)
                result.probabilities?.let { probabilities ->
                    val raw = tracker.update(probabilities, now)
                    val game = provisionalFilter.apply(raw, probabilities, now)
                    // Explicit debug-only capture: at most 80 probability frames, no camera images.
                    if (diagnosticOutput != null && diagnosticFrames < 80) {
                        if (diagnosticFrames == 0) diagnosticOutput.writeText("")
                        diagnosticOutput.appendText("$now\t${probabilities.joinToString(",")}\n")
                        Log.i(tag, "DIAGNOSTIC_FRAME now=$now interval=$frameInterval raw=${raw.provisionalSan} shown=${game.provisionalSan}")
                        diagnosticFrames++
                        if (diagnosticFrames == 80) Log.i(tag, "DIAGNOSTIC_COMPLETE frames=80")
                    }
                    publishGame(game)
                } ?: publishGame(provisionalFilter.missing(tracker.snapshot(), now))
                inferenceCount += result.inferenceCount
                analyzedFrames++
                if (analyzedFrames == 1 || inferenceCount - lastReportedInferenceCount >= 40) {
                    lastReportedInferenceCount = inferenceCount
                    Log.i(tag, "INFERENCE count=$inferenceCount ms=${result.inferenceMs} crop=${result.cropActive} fit=${result.fit?.inliers}/${result.fit?.sigma} geometry=${result.observation?.geometrySource} localizerSigma=${result.observation?.localizerSigma} pieceInput=${result.observation?.pieceInput} alternative=${result.alternativeAttempted} localizationRotation=${result.observation?.localizationRotation}")
                }
                if (analyzedFrames % 4 == 0 || analyzedFrames == 1) {
                    val count = inferenceCount
                    main.post { if (!closed) onInference(count, result.inferenceMs) }
                }
                main.post { if (!closed) onPosition(result.candidate) }
            } finally {
                bitmap.recycle()
            }
        } catch (error: Throwable) {
            Log.e(tag, "ANALYSIS_FAILED", error)
            main.post { if (!closed) onStatus("Ошибка анализа кадра: ${error.message}") }
        } finally {
            image.close()
        }
    }

    private fun publishGame(game: BayesianMoveTracker.Snapshot) {
        if (game != lastGame) {
            Log.i(tag, "GAME moves=${game.moves} provisional=${game.provisionalSan} fen=${game.fen}")
            lastGame = game
            main.post { if (!closed) onGame(game) }
        }
    }

    fun startRecording() {
        if (closed || recording != null) return
        val capture = videoCapture ?: return
        val directory = File(activity.filesDir, "recordings").apply { mkdirs() }
        val file = File(directory, "chessvision-${System.currentTimeMillis()}.mp4")
        recording = capture.output.prepareRecording(
            activity, FileOutputOptions.Builder(file).build()
        ).start(ContextCompat.getMainExecutor(activity)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    Log.i(tag, "VIDEO_STARTED")
                    onRecording(true, null)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    Log.i(tag, "VIDEO_FINALIZED error=${event.error} bytes=${file.length()}")
                    if (event.error == 0) onRecording(false, file.name)
                    else {
                        file.delete()
                        onStatus("Ошибка записи видео: ${event.error}")
                        onRecording(false, null)
                    }
                }
            }
        }
    }

    fun stopRecording() {
        recording?.stop()
        recording = null
    }

    fun correctMoves(sanText: String) {
        if (closed) return
        executor.execute {
            try {
                val corrected = tracker.replaceMoves(sanText)
                provisionalFilter.reset()
                lastGame = corrected
                Log.i(tag, "GAME_CORRECTED moves=${corrected.moves} fen=${corrected.fen}")
                main.post {
                    if (!closed) {
                        onGame(corrected)
                        onStatus("Ходы исправлены")
                    }
                }
            } catch (error: Exception) {
                main.post { if (!closed) onStatus("Не удалось исправить ходы: ${error.message}") }
            }
        }
    }

    override fun close() {
        closed = true
        stopRecording()
        analysis?.clearAnalyzer()
        provider?.unbindAll()
        executor.execute { classifier.close() }
        executor.shutdown()
    }
}
