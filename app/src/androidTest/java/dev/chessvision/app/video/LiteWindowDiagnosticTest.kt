package dev.chessvision.app.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.LiteReviewEngine
import dev.chessvision.app.vision.NanoChessQEngine
import dev.chessvision.app.vision.PieceCrop
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.DataOutputStream

/** Opt-in, read-only diagnostic of the saved game; never runs in normal test suites. */
class LiteWindowDiagnosticTest {
    @Test fun archiveLiteReaderOpening() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("archiveLiteDiagnostic")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game="a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip="chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val file=File(context.filesDir,"recordings/$clip")
        val reader=ArchiveLiteObservations(context)
        check(reader.covers(game,clip,file))
        var count=0;var measured=0
        val end=reader.read(game,clip,"archive-lite-test",{false},endMs=10_000) { frame ->
            count++
            if(frame.inputs.size==2) measured++
        }
        check(!end.complete && count>=2 && measured>=2) { "count=$count measured=$measured end=$end" }
    }

    @Test fun productionLiteReaderOpening() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("productionLiteDiagnostic")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(context.filesDir,"recordings/chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4")
        check(file.isFile)
        var count=0;var measured=0
        val end=VideoLiteObservations(context).read(file,"diagnostic-lite",endUs=10_000_000) { frame ->
            count++
            if(frame.inputs.size==2) measured++
        }
        check(!end.complete && count>=8 && measured>=2) { "count=$count measured=$measured end=$end" }
    }

    @Test fun measureWholeSavedGame() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fullGameLiteDiagnostic")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game="a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip="chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val scan=FrameArchive.scan(context,game,clip)
        check(scan.malformedRows==0)
        val anchor=checkNotNull(FrameArchive.anchor(context,game,clip))
        val directory=File(context.filesDir,"diagnostic").apply { mkdirs() }
        val progress=File(directory,"lite-full-game-progress.txt")
        val output=File(directory,"lite-full-game.bin")
        val selected=buildList {
            var previous=Long.MIN_VALUE/2
            for(row in scan.rows) if(row.elapsedMs-previous>=1000) { add(row);previous=row.elapsedMs }
        }
        progress.writeText("selected=${selected.size} total=${scan.rows.size}\n")
        NanoChessQEngine(context).use { geometry ->
            val anchorImage=checkNotNull(BitmapFactory.decodeFile(anchor.image.absolutePath))
            try { check(geometry.seedArchivedAnchor(anchorImage,anchor.fit)) }
            finally { anchorImage.recycle() }
            LiteReviewEngine(context).use { lite ->
                DataOutputStream(output.outputStream().buffered()).use { out ->
                    out.writeInt(1)
                    selected.forEachIndexed { index,row ->
                        val image=checkNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                        val upright=if(row.rotation==0) image else Bitmap.createBitmap(image,0,0,image.width,image.height,
                            Matrix().apply { postRotate(row.rotation.toFloat()) },true)
                        var state="NO_GEOMETRY"
                        try {
                            val observation=geometry.classify(image,row.rotation)
                            val fit=observation.effectiveFit
                            val inputs=if(BoardGeometry.goodFit(fit)) {
                                val verified=requireNotNull(fit)
                                val crop=PieceCrop.create(upright,verified)
                                if(crop==null) emptyList() else try {
                                    val rect=observation.readRect
                                    val coordinates=(listOf(rect.x,rect.y,rect.width,rect.height)+
                                        verified.corners.flatMap { listOf(it.x,it.y) }).toDoubleArray()
                                    fun measured(name:String,bitmap:Bitmap)=MeasuredInput("archive-lite",name,observation.geometrySource,
                                        verified.sigma,verified.inliers,upright.width,upright.height,observation.localizationRotation,
                                        coordinates,lite.classify(bitmap))
                                    listOf(measured("lite-full",upright),measured("lite-crop",crop)).also { state="LITE" }
                                } finally { crop.recycle() }
                            } else emptyList()
                            val bytes=EvidenceCodec.encode(inputs)
                            out.writeLong(row.sequence);out.writeLong(row.elapsedMs);out.writeLong(row.timestampNs)
                            out.writeInt(bytes.size);out.write(bytes)
                        } finally { if(upright!==image) upright.recycle();image.recycle() }
                        if(index%5==0 || index==selected.lastIndex) {
                            out.flush()
                            progress.writeText("processed=${index+1}/${selected.size} source=${row.file.name} elapsedMs=${row.elapsedMs} state=$state bytes=${output.length()}\n")
                        }
                    }
                }
            }
        }
    }

    @Test fun measureRealLiteEvidenceAndWindow() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liteWindowDiagnostic")=="true")
        val context=instrumentation.targetContext
        val game="a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip="chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val out=File(context.filesDir,"diagnostic/lite-window.txt").apply { parentFile!!.mkdirs();writeText("") }
        val rows=FrameArchive.scan(context,game,clip).rows
        val anchor=checkNotNull(FrameArchive.anchor(context,game,clip))
        val targets=listOf(179289L,179990L,180500L,181000L,181500L,182000L,182500L,183024L,183500L,184000L,184862L)
        val chosen=targets.map { t -> rows.minBy { kotlin.math.abs(it.elapsedMs-t) } }
        val frames=mutableListOf<RecoveryFrame>()
        NanoChessQEngine(context).use { geometry ->
            val anchorImage=checkNotNull(BitmapFactory.decodeFile(anchor.image.absolutePath))
            try { check(geometry.seedArchivedAnchor(anchorImage,anchor.fit)) }
            finally { anchorImage.recycle() }
            LiteReviewEngine(context).use { lite ->
                chosen.forEachIndexed { index,row ->
                    val image=checkNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                    val upright=if(row.rotation==0) image else Bitmap.createBitmap(image,0,0,image.width,image.height,
                        Matrix().apply { postRotate(row.rotation.toFloat()) },true)
                    try {
                        val observation=geometry.classify(image,row.rotation)
                        val fit=observation.effectiveFit
                        out.appendText("frame ${row.file.name} t=${row.elapsedMs} source=${observation.geometrySource} fit=${fit!=null}\n")
                        if(!BoardGeometry.goodFit(fit)) return@forEachIndexed
                        val verified=requireNotNull(fit)
                        val crop=checkNotNull(PieceCrop.create(upright,verified))
                        try {
                            val rect=observation.readRect
                            val coordinates=(listOf(rect.x,rect.y,rect.width,rect.height)+
                                verified.corners.flatMap { listOf(it.x,it.y) }).toDoubleArray()
                            fun measured(name:String,bitmap:Bitmap)=MeasuredInput("archive-lite",name,observation.geometrySource,
                                verified.sigma,verified.inliers,upright.width,upright.height,observation.localizationRotation,
                                coordinates,lite.classify(bitmap))
                            val frame=RecoveryFrame(index.toLong()+1,row.elapsedMs,row.timestampNs,
                                listOf(measured("lite-full",upright),measured("lite-crop",crop)),"archive-lite")
                            frames+=frame
                            out.appendText("  endpoint=${HistoryRecovery().endpointKey(frame)}\n")
                        } finally { crop.recycle() }
                    } finally { if(upright!==image) upright.recycle();image.recycle() }
                }
            }
        }
        val moves="e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6 Qxd6 Nxf7 Qc5"
        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,moves).fen
        out.appendText("anchor=$fen frames=${frames.size}\n")
        for(horizon in listOf(6)) {
            val result=HistoryRecovery(maxPlies=horizon,maxNodes=20_000_000,maxMillis=120_000,minStableMs=600)
                .recover(fen,frames)
            out.appendText("horizon=$horizon status=${result.status} nodes=${result.nodes} paths=${result.paths} colorPaths=${result.colorPaths} sans=${result.sans}\n")
        }
    }
}
