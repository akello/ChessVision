package dev.chessvision.app.camera

import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.view.PreviewView
import androidx.compose.runtime.*
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.FrameEvidence
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.*
import dev.chessvision.app.ui.*
import dev.chessvision.app.vision.*
import java.util.concurrent.CopyOnWriteArrayList

/** Non-exported debug harness. Synthetic model outputs test lifecycle/UI only;
 * they are never written to a game and say nothing about real recognition quality. */
class SetupHarnessActivity : ComponentActivity() {
    @Volatile var covered = false
    @Volatile var checkState = BoardSetupCheck.State()
    @Volatile var activation: Boolean? = null
    @Volatile var readyCalls = 0
    @Volatile var classifierCloses = 0
    @Volatile var inferenceDelayMs = 0L
    @Volatile var frameWidth = 0
    @Volatile var frameHeight = 0
    val evidence = CopyOnWriteArrayList<FrameEvidence>()
    val clips = CopyOnWriteArrayList<SavedVideo>()
    lateinit var preview: PreviewView; private set
    lateinit var camera: CameraSession; private set
    private var ui by mutableStateOf(CameraUiState())
    private var preparing by mutableStateOf(true)
    private var state by mutableStateOf(SessionState(loaded=true,current=SavedGame("setup-harness",0,0)))
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview=PreviewView(this).apply { implementationMode=PreviewView.ImplementationMode.COMPATIBLE }
        setContent {
            ChessVisionScreen(preview,ui,state,preparing,onNew={},onOpen={},onPrepare={},
                onCancelPreparation={},onStart={activate()},onPause={},onFinish={_,_,_->},
                onEdit={_,_->},onExport={_,_,_->},onReview={},onHint={},onCheckOcclusion={camera.checkPreparedOcclusion()})
        }
        val labels=HistoryRecovery.labels(BayesianMoveTracker.START_FEN)
        val classifier=object:FrameClassifier {
            override val alternativeInputs=emptyList<AlternativePieceInput>()
            override fun classify(bitmap:Bitmap,rotationDegrees:Int,roi:Roi?):ChessQObservation {
                frameWidth=bitmap.width;frameHeight=bitmap.height
                if(inferenceDelayMs>0) Thread.sleep(inferenceDelayMs)
                val w=if(rotationDegrees%180==0) bitmap.width else bitmap.height
                val h=if(rotationDegrees%180==0) bitmap.height else bitmap.width
                val fit=if(covered) null else BoardFit(listOf(Point(w*.2,h*.2),Point(w*.8,h*.2),Point(w*.8,h*.8),Point(w*.2,h*.8)),64,.2)
                val p=FloatArray(832) { if(covered) Float.NaN else if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
                return ChessQObservation(p,FloatArray(128),FloatArray(192){Float.NaN},1.0,
                    Roi(0.0,0.0,w.toDouble(),h.toDouble()),w,h,fit)
            }
            override fun close() { classifierCloses++ }
        }
        camera=CameraSession(this,preview,classifier,onStatus={ui=ui.copy(status=it)},
            onReady={readyCalls++;ui=ui.copy(ready=true)},onInference={_,_->},
            onPosition={ui=ui.copy(position=it,lastFrameAtMs=SystemClock.elapsedRealtime())},
            onEvidence={evidence+=it},onRecording={active,_->ui=ui.copy(recording=active)},
            onAligned={ui=ui.copy(aligned=true)},onVideo={clips+=it},previewOnly=true,
            onSetup={checkState=it;ui=ui.copy(setup=it)},gameId="setup-harness")
        camera.start()
    }
    fun activate() {
        camera.activatePrepared { allowed ->
            activation=allowed
            if(allowed) {
                preparing=false
                state=state.copy(runToken="setup-harness-run")
                camera.startRecording()
            }
        }
    }
    override fun onDestroy() { camera.close();super.onDestroy() }
}
