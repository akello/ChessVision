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
import dev.chessvision.app.session.*
import dev.chessvision.app.ui.CameraUiState
import dev.chessvision.app.ui.ChessVisionScreen
import dev.chessvision.app.vision.NanoChessQEngine

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private val controller get() = (application as ChessVisionApplication).sessions
    private var camera: CameraSession? = null
    private var cameraToken: String? = null
    private var foreground = false
    private var unsubscribe: (() -> Unit)? = null
    private var sessions by mutableStateOf(SessionState())
    private var uiState by mutableStateOf(CameraUiState())
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) controller.resume() else uiState=uiState.copy(status="Нужен доступ к камере")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        previewView=PreviewView(this).apply {
            // TextureView stays inside the scrolling Compose layout on foldable devices.
            implementationMode=PreviewView.ImplementationMode.COMPATIBLE
        }
        setContent {
            ChessVisionScreen(previewView,uiState,sessions,
                onNew={controller.create()},onOpen={controller.open(it)},onResume={requestResume()},
                onPause={controller.pause()},onFinish={controller.finish(it)},
                onRecord={camera?.startRecording()},onStop={camera?.stopRecording()},
                onCorrect={controller.correct(it)})
        }
        // Deliberate debug-only fixture import, distinct from normal launch/restore.
        val debug=applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debug && savedInstanceState==null) intent.getStringExtra("importSessionMoves")?.let {
            controller.importDebug(it)
            intent.removeExtra("importSessionMoves")
        }
    }
    override fun onStart() {
        super.onStart()
        foreground=true
        unsubscribe=controller.subscribe(::render)
    }
    private fun render(state: SessionState) {
        if(sessions.current?.id != state.current?.id) uiState=CameraUiState()
        sessions=state
        val game=state.current
        if(game!=null) uiState=uiState.copy(game=game.snapshot())
        if(state.runToken==null || state.error!=null) {
            stopCamera()
            uiState=uiState.copy(ready=false,aligned=false,recording=false,position=null,
                status=state.error ?: when {
                    !state.loaded -> "Открываем локальные партии…"
                    game==null -> "Создайте новую партию"
                    game.status==SessionStatus.FINISHED -> "Партия завершена и сохранена"
                    else -> "Партия сохранена · пауза"
                })
        } else if(foreground && cameraToken!=state.runToken) startCamera(state)
    }
    private fun requestResume() {
        if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) controller.resume()
        else permission.launch(Manifest.permission.CAMERA)
    }
    private fun startCamera(state: SessionState) {
        val game=state.current ?: return
        val token=state.runToken ?: return
        stopCamera()
        cameraToken=token
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiState=uiState.copy(ready=false,aligned=false,recording=false,inferences=0,inferenceMs=0.0,
            status="Сверяем доску. Оставьте сохранённую позицию или сохранённый предварительный ход")
        var engine: NanoChessQEngine?=null
        try {
            val debug=applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            engine=NanoChessQEngine(this,if(debug && intent.getBooleanExtra("captureInput",false))
                java.io.File(filesDir,"nano-diagnostic") else null)
            fun update(action: () -> Unit) { if(foreground && cameraToken==token) action() }
            camera=CameraSession(this,previewView,engine,
                roiComparisonOutput=if(debug && (intent.getBooleanExtra("compareRoi",false) || intent.getBooleanExtra("compareFullFrame",false)))
                    java.io.File(filesDir,"roi-sequence.jsonl") else null,
                compareFullFrame=debug && intent.getBooleanExtra("compareFullFrame",false),
                initialMoves=game.snapshot().moves,initialFen=game.startFen,savedProvisional=game.provisionalSan,
                diagnosticOutput=if(debug && intent.getBooleanExtra("captureProbabilities",false))
                    java.io.File(filesDir,"tracker-probabilities.tsv") else null,
                onStatus={value -> update { uiState=uiState.copy(status=value) }},
                onReady={update { uiState=uiState.copy(ready=true) }},
                onAligned={update { uiState=uiState.copy(aligned=true) }},
                onInference={count,ms -> update { uiState=uiState.copy(inferences=count,inferenceMs=ms) }},
                onPosition={value -> update { uiState=uiState.copy(position=value) }},
                onGame={value -> controller.observe(token,value)},
                onRecording={active,file -> update { uiState=uiState.copy(recording=active,savedFile=file ?: uiState.savedFile) }},
                onVideo={clip -> controller.video(game.id,clip)},
            ).also { it.start() }
        } catch(error: Exception) {
            engine?.close()
            camera=null
            controller.pause(token)
            uiState=uiState.copy(status="Не удалось открыть камеру: ${error.message}")
        }
    }
    private fun stopCamera() {
        cameraToken=null
        camera?.close();camera=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onStop() {
        foreground=false
        val token=cameraToken ?: sessions.runToken
        unsubscribe?.invoke();unsubscribe=null
        stopCamera()
        if(token!=null) controller.pause(token)
        super.onStop()
    }
}
