package dev.chessvision.app.camera

import dev.chessvision.app.journal.*
import dev.chessvision.app.vision.BoardGeometry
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
import dev.chessvision.app.session.ResumePositionGate
import dev.chessvision.app.session.SavedVideo
import dev.chessvision.app.session.VideoStatus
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
    private val onEvidence: (FrameEvidence) -> Unit,
    private val onRecording: (Boolean, String?) -> Unit,
    private val diagnosticOutput: File? = null,
    private val roiComparisonOutput: File? = null,
    private val compareFullFrame: Boolean = false,
    initialMoves: String = "",
    initialFen: String = BayesianMoveTracker.START_FEN,
    savedProvisional: String? = null,
    private val onAligned: () -> Unit = {},
    private val onVideo: (SavedVideo) -> Unit = {},
    private val onReview: (ReviewedBatch) -> Unit = {},
    private val previewOnly: Boolean = false,
) : AutoCloseable {
    private val tag = "ChessVision"
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    // Paired diagnostics retain their crop baseline; normal recognition prefers a good full-frame read.
    private val vision = VisionPipeline(classifier,
        roiScale = if (roiComparisonOutput != null && !compareFullFrame) 1.0 else 1.4,
        preferFullFrame = roiComparisonOutput == null)
    private val roiProbe = roiComparisonOutput?.let { dev.chessvision.app.vision.RoiSequenceProbe(classifier, it, compareFullFrame, initialMoves) }
    private val tracker = BeamMoveTracker(requireOccupancyEvidence = true, startFen = initialFen).apply { replaceMoves(initialMoves) }
    private var resumeGate = ResumePositionGate(tracker.snapshot().copy(provisionalSan = savedProvisional))
    private var provisionalFilter = dev.chessvision.app.game.ProvisionalMoveFilter()
    private val legalObservations = dev.chessvision.app.game.LegalObservationMatcher()
    private val reviewer = dev.chessvision.app.vision.AsyncLiteReviewer(activity.applicationContext,onReview)
    private var lastGame = tracker.snapshot()
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private data class VideoClock(val file: String, val elapsed: Long)
    @Volatile private var videoClock: VideoClock? = null
    private var frameSequence = 0L
    @Volatile private var historyEpoch = 0L
    @Volatile private var closed = false
    @Volatile var needsRecoveryEvidence = false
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
                onStatus("Подготовка · дождитесь подтверждения доски")
                Log.i(tag, "CAMERA_READY")
                onReady()
            } catch (error: Exception) {
                Log.e(tag, "CAMERA_FAILED", error)
                onStatus("Не удалось запустить камеру: ${error.message}")
                executor.execute {
                    if (!closed) onEvidence(FrameEvidence(++frameSequence, SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(), 0, "CAMERA_ERROR", tracker.snapshot(), null, emptyList(), -1))
                }
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        if (now - lastAnalyzedAt < 250) { image.close(); return }
        val sequence = ++frameSequence
        val before = tracker.snapshot()
        val measured = mutableListOf<MeasuredInput>()
        val identities = mutableListOf<FloatArray>()
        val clip = videoClock
        try {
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
                    onMeasured = { source, observation ->
                        val fit = observation.effectiveFit
                        val rect = observation.readRect
                        identities += observation.classes
                        measured += MeasuredInput(source, observation.pieceInput, observation.geometrySource,
                            fit?.sigma ?: Double.NaN, fit?.inliers ?: 0, observation.frameWidth, observation.frameHeight,
                            observation.localizationRotation,
                            (listOf(rect.x, rect.y, rect.width, rect.height) + (fit?.corners?.flatMap { listOf(it.x, it.y) } ?: emptyList())).toDoubleArray(),
                            observation.classes.takeIf { p -> p.size == 832 && p.all { it.isFinite() } }?.copyOf())
                    },
                    recoveryKey = if (roiProbe == null) { p -> legalObservations.recoveryKey(fen, p) } else null,
                    journalKey = if (roiProbe == null && needsRecoveryEvidence) { p -> legalObservations.uniquePlacement(fen, p) } else null,
                    acceptsObservation = if (roiProbe == null) { p ->
                        if (!resumeGate.matched) resumeGate.accepts(p) else legalObservations.matches(fen, p)
                    } else null)
                roiProbe?.observe(bitmap, image.imageInfo.rotationDegrees, now, result)
                val wasAligned = resumeGate.matched
                val aligned = resumeGate.observe(result.probabilities, now)
                if (aligned && !wasAligned) {
                    Log.i(tag,"SESSION_BOARD_MATCHED")
                    lastGame = tracker.snapshot() // Saved hints are re-derived only after fresh alignment.
                    val alignedEpoch = historyEpoch
                    main.post { if (!closed && historyEpoch == alignedEpoch) { onAligned(); onStatus(if(previewOnly) "Позиция сверена · можно начинать" else "Камера активна · ходы сохраняются") } }
                }
                if (aligned) {
                    val probabilities = result.probabilities
                    val game = dev.chessvision.app.game.LiveObservationGate.update(
                        tracker, provisionalFilter, legalObservations, probabilities, now)
                    // Explicit debug-only capture: at most 80 probability frames, no camera images.
                    if (diagnosticOutput != null && diagnosticFrames < 80 && probabilities != null) {
                        if (diagnosticFrames == 0) diagnosticOutput.writeText("")
                        diagnosticOutput.appendText("$now\t${probabilities.joinToString(",")}\n")
                        Log.i(tag, "DIAGNOSTIC_FRAME now=$now interval=$frameInterval raw=${tracker.snapshot().provisionalSan} shown=${game.provisionalSan}")
                        diagnosticFrames++
                        if (diagnosticFrames == 80) Log.i(tag, "DIAGNOSTIC_COMPLETE frames=80")
                    }
                    publishGame(game)
                }
                val kind = when {
                    !BoardGeometry.goodFit(result.fit) -> "NO_GEOMETRY"
                    result.probabilities == null -> "NO_OBSERVATION"
                    !aligned && resumeGate.accepts(result.probabilities) -> "ALIGNING"
                    !aligned -> "UNALIGNED"
                    !legalObservations.matches(before.fen, result.probabilities) -> "CONFLICT"
                    else -> "CONSISTENT"
                }
                onEvidence(FrameEvidence(sequence, now, wall, image.imageInfo.timestamp, kind, before,
                    if (aligned) lastGame else null, measured,
                    identities.indexOfLast { it === result.probabilities }, clip?.file,
                    clip?.let { (now - it.elapsed).takeIf { offset -> offset >= 0 } }, historyEpoch=historyEpoch))
                if (roiProbe == null && !previewOnly) reviewer.offer(sequence,now,image.imageInfo.timestamp,historyEpoch,
                    kind in setOf("CONFLICT","UNALIGNED"),result.fit,result.observation?.geometrySource ?: "unknown") {
                    val rotation=image.imageInfo.rotationDegrees
                    if(rotation==0) bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888,false)
                    else android.graphics.Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,
                        android.graphics.Matrix().apply { postRotate(rotation.toFloat()) },true)
                }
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
            onEvidence(FrameEvidence(sequence, now, wall, image.imageInfo.timestamp, "ANALYSIS_ERROR", before,
                null, measured, -1, clip?.file, clip?.let { (now - it.elapsed).coerceAtLeast(0) }, historyEpoch=historyEpoch))
            main.post { if (!closed) onStatus("Ошибка анализа кадра: ${error.message}") }
        } finally {
            image.close()
        }
    }

    private fun publishGame(game: BayesianMoveTracker.Snapshot) {
        if (game != lastGame) {
            Log.i(tag, "GAME moves=${game.moves} provisional=${game.provisionalSan} fen=${game.fen}")
            lastGame = game
            // The enclosing frame is handed to the serial persistence worker.
        }
    }

    /** Rebase the tracker on its analysis executor; keep CameraX/video and measured geometry alive. */
    fun acceptRecovery(epoch: Long, moves: String, historical: Boolean = false) {
        if (closed) return
        executor.execute {
            if (closed || epoch <= historyEpoch) return@execute
            reviewer.invalidate()
            lastGame = tracker.replaceMoves(moves)
            resumeGate = ResumePositionGate(lastGame,allowLegalContinuation=historical)
            provisionalFilter = dev.chessvision.app.game.ProvisionalMoveFilter()
            historyEpoch = epoch
            Log.i(tag,"RECOVERY_CAMERA_REBASED epoch=$epoch")
        }
    }

    fun startRecording() {
        if (closed || recording != null) return
        val capture = videoCapture ?: return
        val directory = File(activity.filesDir, "recordings").apply { mkdirs() }
        val started = System.currentTimeMillis()
        val file = File(directory, "chessvision-${java.util.UUID.randomUUID()}.mp4")
        onVideo(SavedVideo(file.name, started, VideoStatus.RECORDING))
        try {
        recording = capture.output.prepareRecording(
            activity, FileOutputOptions.Builder(file).build()
        ).start(ContextCompat.getMainExecutor(activity)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    videoClock = VideoClock(file.name, SystemClock.elapsedRealtime())
                    Log.i(tag, "VIDEO_STARTED")
                    onRecording(true, null)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (videoClock?.file == file.name) videoClock = null
                    Log.i(tag, "VIDEO_FINALIZED error=${event.error} bytes=${file.length()}")
                    val hasFrames = file.length() > 0 && event.recordingStats.numBytesRecorded > 0
                    val status = when {
                        !hasFrames -> VideoStatus.FAILED
                        event.error == VideoRecordEvent.Finalize.ERROR_NONE -> VideoStatus.READY
                        // Lifecycle stop produces a finalized fragment, not a normal completion.
                        event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> VideoStatus.INTERRUPTED
                        else -> VideoStatus.FAILED
                    }
                    val reason = when(status) {
                        VideoStatus.READY -> null
                        VideoStatus.INTERRUPTED -> "Камера остановлена; записанный фрагмент сохранён"
                        else -> "CameraX: ${event.error}; записано байт: ${event.recordingStats.numBytesRecorded}"
                    }
                    onVideo(SavedVideo(file.name,started,status,reason))
                    onRecording(false, if(status == VideoStatus.READY) file.name else null)
                    if(reason != null) onStatus(reason)
                }
            }
        }
        } catch(error: Exception) {
            onVideo(SavedVideo(file.name,started,VideoStatus.FAILED,error.message))
            onStatus("Не удалось начать видео: ${error.message}")
        }
    }

    fun stopRecording() {
        recording?.stop()
    }

    override fun close() {
        closed = true
        reviewer.close()
        stopRecording()
        analysis?.clearAnalyzer()
        provider?.unbindAll()
        executor.execute { classifier.close() }
        executor.shutdown()
    }
}
