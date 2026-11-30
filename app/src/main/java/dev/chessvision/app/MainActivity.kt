package dev.chessvision.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.chessvision.app.camera.CameraSession
import dev.chessvision.app.ui.CameraUiState
import dev.chessvision.app.ui.ChessVisionScreen
import dev.chessvision.app.vision.NanoChessQEngine

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private var session: CameraSession? = null
    private var uiState by mutableStateOf(CameraUiState())
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else uiState = uiState.copy(status = "Нужен доступ к камере")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewView = PreviewView(this)
        setContent {
            ChessVisionScreen(
                previewView = previewView,
                state = uiState,
                onRecord = { session?.startRecording() },
                onStop = { session?.stopRecording() },
                onCorrect = { session?.correctMoves(it) },
            )
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        if (session != null) return
        try {
            val debug = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            val engine = NanoChessQEngine(this, if (debug && intent.getBooleanExtra("captureInput", false))
                java.io.File(filesDir, "nano-diagnostic") else null)
            session = CameraSession(
                activity = this,
                previewView = previewView,
                classifier = engine,
                roiComparisonOutput = if (debug && (intent.getBooleanExtra("compareRoi", false) || intent.getBooleanExtra("compareFullFrame", false)))
                    java.io.File(filesDir, "roi-sequence.jsonl") else null,
                compareFullFrame = debug && intent.getBooleanExtra("compareFullFrame", false),
                initialMoves = if (debug) intent.getStringExtra("initialMoves") ?: "" else "",
                diagnosticOutput = if (
                    applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                    intent.getBooleanExtra("captureProbabilities", false)
                ) java.io.File(filesDir, "tracker-probabilities.tsv") else null,
                onStatus = { uiState = uiState.copy(status = it) },
                onReady = { uiState = uiState.copy(ready = true) },
                onInference = { count, ms ->
                    uiState = uiState.copy(inferences = count, inferenceMs = ms)
                },
                onPosition = { candidate -> uiState = uiState.copy(position = candidate) },
                onGame = { game -> uiState = uiState.copy(game = game) },
                onRecording = { active, file ->
                    uiState = uiState.copy(recording = active, savedFile = file ?: uiState.savedFile)
                },
            ).also { it.start() }
        } catch (error: Exception) {
            uiState = uiState.copy(status = "Модель не загрузилась: ${error.message}")
        }
    }

    override fun onDestroy() {
        session?.close()
        session = null
        super.onDestroy()
    }
}
