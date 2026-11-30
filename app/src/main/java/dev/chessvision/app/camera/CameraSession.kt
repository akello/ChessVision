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
    private val onRecording: (Boolean, String?) -> Unit,
) : AutoCloseable {
    private val tag = "ChessVision"
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var closed = false
    private var lastAnalyzedAt = 0L
    private var inferenceCount = 0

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
            lastAnalyzedAt = now
            val bitmap = image.toBitmap()
            try {
                val observation = classifier.classify(bitmap, image.imageInfo.rotationDegrees)
                inferenceCount++
                if (inferenceCount == 1 || inferenceCount % 40 == 0) {
                    Log.i(tag, "INFERENCE count=$inferenceCount ms=${observation.inferenceMs}")
                }
                if (inferenceCount % 4 == 0 || inferenceCount == 1) {
                    val count = inferenceCount
                    main.post { if (!closed) onInference(count, observation.inferenceMs) }
                }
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

    override fun close() {
        closed = true
        stopRecording()
        analysis?.clearAnalyzer()
        provider?.unbindAll()
        executor.execute { classifier.close() }
        executor.shutdown()
    }
}
