package dev.chessvision.app

import android.content.Intent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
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
    private var previewView by mutableStateOf<PreviewView?>(null)
    private val controller get() = (application as ChessVisionApplication).sessions
    private var camera: CameraSession? = null
    @Volatile private var cameraToken: String? = null
    @Volatile private var cameraIdentity: String? = null
    private var appliedRecoveryEpoch = 0L
    private var foreground = false
    private var unsubscribe: (() -> Unit)? = null
    private var sessions by mutableStateOf(SessionState())
    private var uiState by mutableStateOf(CameraUiState())
    private var pendingExport: String? = null
    private var preparingExport by mutableStateOf(false)
    private var preparingGameId by mutableStateOf<String?>(null)
    private var autoVideo = false
    private var showStorage by mutableStateOf(false)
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
        if (granted) prepareCamera() else uiState=uiState.copy(status="Для подготовки нужен доступ к камере")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle=SystemBarStyle.light(0,0),navigationBarStyle=SystemBarStyle.light(0,0))
        pendingExport = savedInstanceState?.getString("pendingExport")
        previewView=newPreview()
        setContent {
            ChessVisionScreen(requireNotNull(previewView),uiState,sessions,
                preparing=preparingGameId!=null,
                onStorage={showStorage=true},
                exportingFile=preparingExport,
                onNew={cancelPreparation();controller.create()},onOpen={cancelPreparation();controller.open(it)},onPrepare={requestPrepare()},
                onCancelPreparation=::cancelPreparation,onStart=::beginRecording,onPause=::stopAutonomous,
                onCheckOcclusion={camera?.checkPreparedOcclusion()},
                onStopAnalysis=controller::stopPostGameAnalysis,onResumeAnalysis=controller::resumePostGameAnalysis,
                onLoadWorking={game,callback->ExportFiles.workingCandidates(applicationContext,game,callback)},
                onFinish={result, decision, basis -> controller.finish(result, decision, basis)},
                onEdit={edit, discard -> controller.applyEdit(edit, discard)},onExport=::export,
                onReview={controller.resolveReview(it)},onHint=controller::recalculate)
            if(showStorage) androidx.compose.material3.MaterialTheme(colorScheme=dev.chessvision.app.ui.ChessColors) {
                dev.chessvision.app.ui.StorageDialog(
                onClose={showStorage=false},onLoad=controller::storageSnapshot,
                onLimits=controller::storageLimits,onDelete=controller::deleteStoredGame)
            }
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
                            type = if (format != ExportFormat.FEN) "application/x-chess-pgn" else "application/octet-stream"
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
        if(state.error!=null) preparingGameId=null
        if(preparingGameId!=null && state.runToken==null && state.error==null && preparingGameId==game?.id) return
        val handoff = state.runToken != null && preparingGameId == game?.id &&
            cameraToken?.startsWith("preview:") == true && camera != null
        if(state.runToken!=null) preparingGameId=null
        if(state.runToken==null || state.error!=null) {
            stopCamera()
            uiState=uiState.copy(ready=false,aligned=false,recording=false,position=null,
                status=state.error ?: when {
                    !state.loaded -> "Открываем локальные партии…"
                    game==null -> "Создайте новую партию"
                    game.status==SessionStatus.FINISHED -> "Партия завершена и сохранена"
                    else -> "Партия сохранена · пауза"
                })
        } else if (foreground && handoff) {
            val token = requireNotNull(state.runToken)
            cameraToken = token
            uiState = uiState.copy(aligned=false,startedAtMs=android.os.SystemClock.elapsedRealtime(),status="Начинаем запись в проверенном ракурсе")
            camera?.activatePrepared { allowed ->
                if (cameraToken == token) {
                    if (allowed) {
                        if (autoVideo) { autoVideo=false;camera?.startRecording() }
                    } else {
                        autoVideo=false;stopCamera();controller.pause(token)
                        uiState=uiState.copy(status="Доска изменилась перед стартом. Повторите подготовку.",ready=false)
                    }
                }
            }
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
    private fun requestPrepare() {
        if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) prepareCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }
    private fun prepareCamera() {
        val game=sessions.current ?: return
        if(sessions.runToken!=null || game.status==SessionStatus.FINISHED) return
        preparingGameId=game.id
        startCamera(sessions,previewOnly=true)
    }
    private fun cancelPreparation() {
        if(preparingGameId!=null) {
            preparingGameId=null;stopCamera();controller.pause()
            uiState=uiState.copy(ready=false,position=null,status="Партия сохранена")
        }
    }
    private fun beginRecording(withVideo: Boolean) {
        if(preparingGameId!=sessions.current?.id || !uiState.ready || uiState.position==null ||
            !uiState.setup.canStart(android.os.SystemClock.elapsedRealtime())) return
        if(filesDir.usableSpace < (if(withVideo) dev.chessvision.app.storage.StoragePolicy.RESERVE else 64L*1024*1024)) {
            uiState=uiState.copy(status="Недостаточно свободного места. Освободите память перед записью.");return
        }
        autoVideo=withVideo
        uiState=uiState.copy(videoExpected=withVideo)
        controller.resume()
    }
    private fun stopAutonomous() {
        val token=sessions.runToken
        autoVideo=false
        stopCamera()
        controller.pause(token)
    }
    private fun newPreview() = PreviewView(this).apply {
        implementationMode=PreviewView.ImplementationMode.COMPATIBLE
        scaleType=PreviewView.ScaleType.FIT_CENTER
    }
    private fun startCamera(state: SessionState, previewOnly: Boolean = false) {
        val game=state.current ?: return
        val token=if(previewOnly) "preview:${java.util.UUID.randomUUID()}" else state.runToken ?: return
        stopCamera()
        // A CameraX session owns a distinct view. Compose may still be disposing the
        // preparation branch when the recording branch is inserted.
        previewView=newPreview()
        cameraToken=token
        val identity=java.util.UUID.randomUUID().toString()
        cameraIdentity=identity
        appliedRecoveryEpoch=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiState=uiState.copy(ready=false,aligned=false,recording=false,inferences=0,inferenceMs=0.0,
            position=null,lastFrameAtMs=0,setup=dev.chessvision.app.camera.BoardSetupCheck.State(),startedAtMs=android.os.SystemClock.elapsedRealtime(),
            status=if(previewOnly) "Расположите всю доску в кадре" else "Запускаем автономную запись…")
        var engine: NanoChessQEngine?=null
        try {
            val debug=applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            engine=NanoChessQEngine(this,if(debug && intent.getBooleanExtra("captureInput",false))
                java.io.File(filesDir,"nano-diagnostic") else null)
            fun update(action: () -> Unit) { if(foreground && cameraIdentity==identity) action() }
            fun activeToken() = cameraToken?.takeIf { cameraIdentity==identity && !it.startsWith("preview:") }
            camera=CameraSession(this,requireNotNull(previewView),engine,
                roiComparisonOutput=if(debug && (intent.getBooleanExtra("compareRoi",false) || intent.getBooleanExtra("compareFullFrame",false)))
                    java.io.File(filesDir,"roi-sequence.jsonl") else null,
                compareFullFrame=debug && intent.getBooleanExtra("compareFullFrame",false),
                initialMoves=game.snapshot().moves,initialFen=game.startFen,savedProvisional=game.provisionalSan,
                diagnosticOutput=if(debug && intent.getBooleanExtra("captureProbabilities",false))
                    java.io.File(filesDir,"tracker-probabilities.tsv") else null,
                onStatus={value -> update { uiState=uiState.copy(status=value) }},
                onReady={update {
                    uiState=uiState.copy(ready=true)
                    if(activeToken()!=null && autoVideo) { autoVideo=false;window.decorView.post { if(cameraIdentity==identity) camera?.startRecording() } }
                }},
                onAligned={update { uiState=uiState.copy(aligned=true) }},
                onInference={count,ms -> update { uiState=uiState.copy(inferences=count,inferenceMs=ms) }},
                onPosition={value -> update { uiState=uiState.copy(position=value,lastFrameAtMs=android.os.SystemClock.elapsedRealtime()) }},
                onSetup={value -> update { uiState=uiState.copy(setup=value) }},
                onEvidence={frame -> activeToken()?.let { controller.evidence(it,frame) }},
                onReview={batch -> activeToken()?.let { controller.review(it,batch) }},
                onRecording={active,file -> update { uiState=uiState.copy(recording=active,savedFile=file ?: uiState.savedFile) }},
                onVideo={clip -> controller.video(game.id,clip)},previewOnly=previewOnly,gameId=game.id,
            ).also { it.start() }
        } catch(error: Exception) {
            engine?.close()
            camera=null
            if(!previewOnly) controller.evidence(token, dev.chessvision.app.journal.FrameEvidence(1,
                android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis(), 0,
                "CAMERA_ERROR", game.snapshot(), null, emptyList(), -1))
            if(!previewOnly) controller.pause(token)
            uiState=uiState.copy(status="Не удалось открыть камеру: ${error.message}")
        }
    }
    private fun stopCamera() {
        cameraToken=null
        cameraIdentity=null
        camera?.close();camera=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onStop() {
        foreground=false
        val token=cameraToken ?: sessions.runToken
        val wasPreparing=preparingGameId!=null
        preparingGameId=null;autoVideo=false
        unsubscribe?.invoke();unsubscribe=null
        stopCamera()
        // Also cancel a resume command queued just before leaving preparation.
        // On an idle preview this is a no-op; it creates neither a run nor an issue.
        if(wasPreparing || token!=null) controller.pause(if(wasPreparing) null else token)
        super.onStop()
    }
}
