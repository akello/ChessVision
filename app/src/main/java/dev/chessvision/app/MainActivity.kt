package dev.chessvision.app

import android.content.Intent
import android.widget.Toast
import dev.chessvision.app.export.ExportFiles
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
    private var appliedRecoveryEpoch = 0L
    private var foreground = false
    private var unsubscribe: (() -> Unit)? = null
    private var sessions by mutableStateOf(SessionState())
    private var uiState by mutableStateOf(CameraUiState())
    private var pendingExport: String? = null
    private var preparingExport = false
    private val createDocument = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val source = ExportFiles.pending(this, pendingExport)
        pendingExport = null
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null && source != null) {
            ExportFiles.write(applicationContext, source, uri) { saved ->
                Toast.makeText(applicationContext, if (saved.isSuccess) "Файл сохранён" else
                    "Не удалось сохранить файл: ${saved.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            source?.delete()
            if (result.resultCode == RESULT_OK && source == null) Toast.makeText(applicationContext,
                "Не удалось восстановить экспорт. Повторите сохранение.", Toast.LENGTH_LONG).show()
        }
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) controller.resume() else uiState=uiState.copy(status="Нужен доступ к камере")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExport = savedInstanceState?.getString("pendingExport")
        previewView=PreviewView(this).apply {
            // TextureView stays inside the scrolling Compose layout on foldable devices.
            implementationMode=PreviewView.ImplementationMode.COMPATIBLE
        }
        setContent {
            ChessVisionScreen(previewView,uiState,sessions,
                onNew={controller.create()},onOpen={controller.open(it)},onResume={requestResume()},
                onPause={controller.pause()},onFinish={result, decision, basis -> controller.finish(result, decision, basis)},
                onEdit={edit, discard -> controller.applyEdit(edit, discard)},onExport=::export,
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
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingExport", pendingExport)
        super.onSaveInstanceState(outState)
    }
    private fun export(game: SavedGame, format: ExportFormat, share: Boolean) {
        if (preparingExport || pendingExport != null) return
        preparingExport = true
        ExportFiles.prepare(applicationContext, game, format) { result ->
            preparingExport = false
            if (isDestroyed || isFinishing) { result.getOrNull()?.second?.delete(); return@prepare }
            result.onSuccess { (payload, file) ->
                try {
                    if (share) {
                        file.delete()
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, payload.name)
                            putExtra(Intent.EXTRA_TEXT, payload.text)
                        }, "Поделиться ${format.name}"))
                    } else {
                        pendingExport = file.name
                        createDocument.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = if (format == ExportFormat.PGN) "application/x-chess-pgn" else "application/octet-stream"
                            putExtra(Intent.EXTRA_TITLE, payload.name)
                        })
                    }
                } catch (error: Exception) {
                    pendingExport = null; file.delete()
                    Toast.makeText(this, "Экспорт недоступен: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }.onFailure { Toast.makeText(this, "Ошибка экспорта: ${it.message}", Toast.LENGTH_LONG).show() }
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
        camera?.needsRecoveryEvidence = game?.uncertainties?.any {
            dev.chessvision.app.journal.blocksProtocol(it.state)
        } == true
        state.recovery?.takeIf { it.token == cameraToken && it.epoch > appliedRecoveryEpoch }?.let {
            appliedRecoveryEpoch = it.epoch
            uiState = uiState.copy(aligned=false,status="История восстановлена · сверяем свежие кадры")
            camera?.acceptRecovery(it.epoch,it.moves,it.historical)
        }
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
        appliedRecoveryEpoch=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiState=uiState.copy(ready=false,aligned=false,recording=false,inferences=0,inferenceMs=0.0,
            status="Сверяем позицию · наблюдения сохраняются")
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
                onEvidence={frame -> controller.evidence(token,frame)},
                onReview={batch -> controller.review(token,batch)},
                onRecording={active,file -> update { uiState=uiState.copy(recording=active,savedFile=file ?: uiState.savedFile) }},
                onVideo={clip -> controller.video(game.id,clip)},
            ).also { it.start() }
        } catch(error: Exception) {
            engine?.close()
            camera=null
            controller.evidence(token, dev.chessvision.app.journal.FrameEvidence(1,
                android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis(), 0,
                "CAMERA_ERROR", game.snapshot(), null, emptyList(), -1))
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
