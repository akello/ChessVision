package dev.chessvision.app.camera

import dev.chessvision.app.journal.*
import dev.chessvision.app.vision.BoardGeometry
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
    previewOnly: Boolean = false,
    private val onSetup: (BoardSetupCheck.State) -> Unit = {},
    private val gameId: String? = null,
) : AutoCloseable {
    private val tag = "ChessVision"
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val processing = java.util.concurrent.atomic.AtomicBoolean(false)
    // Paired diagnostics retain their crop baseline; normal recognition prefers a good full-frame read.
    private val vision = VisionPipeline(classifier,
        roiScale = if (roiComparisonOutput != null && !compareFullFrame) 1.0 else 1.4,
        preferFullFrame = roiComparisonOutput == null)
    private val roiProbe = roiComparisonOutput?.let { dev.chessvision.app.vision.RoiSequenceProbe(classifier, it, compareFullFrame, initialMoves) }
    private val tracker = BeamMoveTracker(requireOccupancyEvidence = true, startFen = initialFen).apply { replaceMoves(initialMoves) }
    @Volatile private var previewOnly = previewOnly
    private val setup = BoardSetupCheck()
    private val preparedSnapshot = tracker.snapshot().copy(provisionalSan = savedProvisional)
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
    @Volatile private var frameArchive: FrameArchive? = null
    private var lastCapturedAt = 0L // captureExecutor only
    private var frameSequence = 0L
    @Volatile private var historyEpoch = 0L
    @Volatile private var closed = false
    @Volatile var needsRecoveryEvidence = false
    @Volatile private var lastAnalyzedAt = 0L
    private var inferenceCount = 0
    private var analyzedFrames = 0
    private var lastReportedInferenceCount = 0
    private var diagnosticFrames = 0
    private var reportedCaptureSize = false // captureExecutor only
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
                    .setResolutionSelector(ResolutionSelector.Builder()
                        .setResolutionStrategy(ResolutionStrategy(Size(1280, 960),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                        .build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                imageAnalysis.setAnalyzer(captureExecutor, ::capture)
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
                    if (!closed && !previewOnly) onEvidence(FrameEvidence(++frameSequence, SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(), 0, "CAMERA_ERROR", tracker.snapshot(), null, emptyList(), -1))
                }
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private data class CapturedFrame(val bitmap: android.graphics.Bitmap, val now: Long,
        val wall: Long, val timestampNs: Long, val rotation: Int)

    /** Close CameraX images promptly. Nano runs on a separate serial executor, while
     * the archive can receive additional images between its inferences. */
    private fun capture(image: ImageProxy) {
        if (!reportedCaptureSize) {
            Log.i(tag, "CAMERA_ANALYSIS_SIZE ${image.width}x${image.height}")
            reportedCaptureSize = true
        }
        val now=SystemClock.elapsedRealtime()
        if (closed || now-lastCapturedAt<100) { image.close();return }
        lastCapturedAt=now
        val frame=try { CapturedFrame(image.toBitmap(),now,System.currentTimeMillis(),
            image.imageInfo.timestamp,image.imageInfo.rotationDegrees) }
        catch(error: Exception) { Log.w(tag,"CAMERA_COPY_FAILED",error);return }
        finally { image.close() }
        val clock=videoClock
        val analyzeNow=now-lastAnalyzedAt>=250 && processing.compareAndSet(false,true)
        try { if(clock!=null) frameArchive?.offer(frame.bitmap,now-clock.elapsed,frame.timestampNs,frame.rotation,now,
            measured=analyzeNow) }
        catch(error: Exception) { Log.w(tag,"FRAME_ARCHIVE_OFFER_FAILED",error) }
        if (!analyzeNow) { frame.bitmap.recycle();return }
        try { executor.execute {
            try { analyze(frame) } finally { processing.set(false) }
        } } catch(error: java.util.concurrent.RejectedExecutionException) {
            processing.set(false);frame.bitmap.recycle()
        }
    }

    private fun analyze(frame: CapturedFrame) {
        val now = frame.now
        val wall = frame.wall
        val sequence = ++frameSequence
        val before = tracker.snapshot()
        val chainContext = tracker.observedContextStart()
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
            val bitmap = frame.bitmap
                val fen = tracker.snapshot().fen
                val result = vision.analyze(bitmap, frame.rotation, now,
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
                    recoveryKey = if (roiProbe == null) { p -> legalObservations.recoveryKey(fen, p) ?: tracker.observedContinuationRecoveryKey(p, now) } else null,
                    journalKey = if (roiProbe == null && needsRecoveryEvidence) { p -> legalObservations.uniquePlacement(fen, p) } else null,
                    acceptsObservation = if (roiProbe == null) { p ->
                        if (!resumeGate.matched) resumeGate.accepts(p) else legalObservations.matches(fen, p) || tracker.acceptsObservedContinuation(p, now)
                    } else null)
                if(clip != null && result.observation?.geometrySource in setOf("model-anchor","optical-flow","orb-grid")) {
                    result.observation?.effectiveFit?.let { fit ->
                        frameArchive?.offerAnchor(bitmap,frame.rotation,fit)
                    }
                }
                roiProbe?.observe(bitmap, frame.rotation, now, result)
                val wasAligned = resumeGate.matched
                val aligned = resumeGate.observe(result.probabilities, now)
                if (aligned && !wasAligned) {
                    Log.i(tag,"SESSION_BOARD_MATCHED")
                    lastGame = tracker.snapshot() // Saved hints are re-derived only after fresh alignment.
                    val alignedEpoch = historyEpoch
                    main.post { if (!closed && historyEpoch == alignedEpoch) { onAligned(); onStatus(if(previewOnly) "Позиция сверена · проверяем устойчивость" else "Камера активна · ходы сохраняются") } }
                }
                if (previewOnly) {
                    val observation = result.observation
                    val check = setup.observe(now, frame.timestampNs, observation?.effectiveFit ?: result.fit,
                        observation?.frameWidth ?: 0, observation?.frameHeight ?: 0,
                        result.probabilities?.let(resumeGate::accepts) == true)
                    main.post { if (!closed) onSetup(check) }
                }
                if (aligned && !previewOnly) {
                    val probabilities = result.probabilities
                    val game = dev.chessvision.app.game.LiveObservationGate.update(
                        tracker, provisionalFilter, legalObservations, probabilities, now,
                        result.twoPlyCorroborated, result.temporalRecoveryCorroborated)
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
                    !tracker.sequenceConsistent(now) && !legalObservations.matches(before.fen, result.probabilities) -> "CONFLICT"
                    else -> "CONSISTENT"
                }
                if (!previewOnly) onEvidence(FrameEvidence(sequence, now, wall, frame.timestampNs, kind, before,
                    if (aligned) lastGame else null, measured,
                    identities.indexOfLast { it === result.probabilities }, clip?.file,
                    clip?.let { (now - it.elapsed).takeIf { offset -> offset >= 0 } }, historyEpoch=historyEpoch,
                    chainContextElapsedMs=chainContext))
                if (roiProbe == null && !previewOnly) reviewer.offer(sequence,now,frame.timestampNs,historyEpoch,
                    kind in setOf("CONFLICT","UNALIGNED"),result.fit,result.observation?.geometrySource ?: "unknown") {
                    val rotation=frame.rotation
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
        } catch (error: Throwable) {
            Log.e(tag, "ANALYSIS_FAILED", error)
            if (!previewOnly) onEvidence(FrameEvidence(sequence, now, wall, frame.timestampNs, "ANALYSIS_ERROR", before,
                null, measured, -1, clip?.file, clip?.let { (now - it.elapsed).coerceAtLeast(0) }, historyEpoch=historyEpoch,
                chainContextElapsedMs=chainContext))
            if (previewOnly) {
                val check = setup.observe(now, frame.timestampNs, null, 0, 0, false)
                main.post { if (!closed) onSetup(check) }
            }
            main.post { if (!closed) onStatus("Ошибка анализа кадра: ${error.message}") }
        } finally {
            frame.bitmap.recycle()
        }
    }

    private fun publishGame(game: BayesianMoveTracker.Snapshot) {
        if (game != lastGame) {
            Log.i(tag, "GAME moves=${game.moves} provisional=${game.provisionalSan} fen=${game.fen}")
            lastGame = game
            // The enclosing frame is handed to the serial persistence worker.
        }
    }

    fun checkPreparedOcclusion() {
        executor.execute {
            if (closed || !previewOnly) return@execute
            val check = setup.beginOcclusion(SystemClock.elapsedRealtime())
            main.post { if (!closed) onSetup(check) }
        }
    }

    /** Keep the tested CameraX stream and visual anchor. Preview observations never
     * enter the journal; activation is serialized after any in-flight preview frame. */
    fun activatePrepared(onActivated: (Boolean) -> Unit) {
        executor.execute {
            if (closed) return@execute
            val allowed = previewOnly && setup.state.canStart(SystemClock.elapsedRealtime())
            if (allowed) {
                lastGame = tracker.replaceMoves(preparedSnapshot.moves)
                // New run still needs new matching frames. A legal first move/reply is
                // allowed during this handoff; alignment itself never confirms SAN.
                resumeGate = ResumePositionGate.afterRecovery(preparedSnapshot)
                provisionalFilter = dev.chessvision.app.game.ProvisionalMoveFilter()
                frameSequence = 0
                historyEpoch = 0
                previewOnly = false
                Log.i(tag, "PREPARED_CAMERA_ACTIVATED")
            }
            main.post { if (!closed) onActivated(allowed) }
        }
    }

    /** Rebase the tracker on its analysis executor; keep CameraX/video and measured geometry alive. */
    fun acceptRecovery(epoch: Long, moves: String, historical: Boolean = false) {
        if (closed) return
        executor.execute {
            if (closed || epoch <= historyEpoch) return@execute
            reviewer.invalidate()
            lastGame = tracker.replaceMoves(moves)
            resumeGate = ResumePositionGate.afterRecovery(lastGame)
            provisionalFilter = dev.chessvision.app.game.ProvisionalMoveFilter()
            historyEpoch = epoch
            Log.i(tag,"RECOVERY_CAMERA_REBASED epoch=$epoch historical=$historical")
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
            activity, FileOutputOptions.Builder(file).apply {
                val limit=dev.chessvision.app.storage.StoragePolicy.read(activity).videoBytes
                if(limit>0) setFileSizeLimit(limit)
            }.build()
        ).start(ContextCompat.getMainExecutor(activity)) { event ->
            when (event) {
                is VideoRecordEvent.Status -> {
                    if(directory.usableSpace<dev.chessvision.app.storage.StoragePolicy.RESERVE) {
                        onStatus("Мало свободного места · видео сохранено, протокол продолжается")
                        recording?.stop()
                    }
                }
                is VideoRecordEvent.Start -> {
                    videoClock = VideoClock(file.name, SystemClock.elapsedRealtime())
                    gameId?.let { id -> runCatching { FrameArchive(activity,id,file.name) }
                        .onSuccess { frameArchive=it }
                        .onFailure { Log.w(tag,"FRAME_ARCHIVE_START_FAILED",it) } }
                    Log.i(tag, "VIDEO_STARTED")
                    onRecording(true, null)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (videoClock?.file == file.name) videoClock = null
                    frameArchive?.close();frameArchive=null
                    Log.i(tag, "VIDEO_FINALIZED error=${event.error} bytes=${file.length()}")
                    val hasFrames = file.length() > 0 && event.recordingStats.numBytesRecorded > 0
                    val status = when {
                        !hasFrames -> VideoStatus.FAILED
                        event.error == VideoRecordEvent.Finalize.ERROR_NONE ||
                            event.error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> VideoStatus.READY
                        // Lifecycle stop produces a finalized fragment, not a normal completion.
                        event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> VideoStatus.INTERRUPTED
                        else -> VideoStatus.FAILED
                    }
                    val reason = when(status) {
                        VideoStatus.READY -> if(event.error==VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED)
                            "Достигнут лимит видео · фрагмент сохранён, протокол продолжается" else null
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
        frameArchive?.close();frameArchive=null
        stopRecording()
        analysis?.clearAnalyzer()
        provider?.unbindAll()
        executor.execute { classifier.close() }
        captureExecutor.shutdown()
        executor.shutdown()
    }
}
