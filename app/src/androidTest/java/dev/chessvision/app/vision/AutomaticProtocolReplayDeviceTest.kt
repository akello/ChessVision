package dev.chessvision.app.vision

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.export.ExportFiles
import dev.chessvision.app.game.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Recorded media is a test camera in an isolated database, NEVER the user's active run.
 * Uses the actual controller workers, clocks, Lite review, journal, Room transactions and exporter.
 * Playback follows real elapsed time and drops samples when inference is busy, like CameraX.
 * Expected SAN is loaded only AFTER inference and export have finished. */
class AutomaticProtocolReplayDeviceTest {
    @Test fun completeRecordingThroughControllerRoomAndPgnExport() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val clip=File(context.filesDir,"recordings/chessvision-34b1f73d-ab94-4c51-a487-d431b814666b.mp4")
        assumeTrue("Local recorded game required",clip.isFile)
        val arguments=InstrumentationRegistry.getArguments()
        val end=arguments.getString("protocolEndMs")?.toLong() ?: 1688202L
        val id="protocol-replay-${System.currentTimeMillis()}"
        val directory=File(context.filesDir,id).apply { mkdirs() }
        File(context.filesDir,"latest-protocol-replay.txt").writeText(id)
        val db=Room.databaseBuilder(context,GameDatabase::class.java,"$id.db").build()
        val controller=SessionController(context.applicationContext as Application) { db }
        val state=AtomicReference(SessionState())
        var unsubscribe: (() -> Unit)?=null
        instrumentation.runOnMainSync { unsubscribe=controller.subscribe(state::set) }
        fun awaitState(timeout: Long=10000,predicate: (SessionState)->Boolean): SessionState {
            val deadline=SystemClock.elapsedRealtime()+timeout
            while(!predicate(state.get())) {
                check(state.get().error==null) { state.get().error.orEmpty() }
                check(SystemClock.elapsedRealtime()<deadline) { "Controller timeout: ${state.get()}" }
                Thread.sleep(20)
            }
            return state.get()
        }
        val reader=MediaMetadataRetriever().apply { setDataSource(clip.absolutePath) }
        val reviewer=AsyncLiteReviewer(context) { batch -> state.get().runToken?.let { controller.review(it,batch) } }
        val trace=File(directory,"frames.tsv").bufferedWriter()
        var paused=false
        try {
            awaitState { it.loaded };controller.create();awaitState { it.current!=null }
            controller.resume();val initial=awaitState { it.runToken!=null }
            val token=requireNotNull(initial.runToken)
            val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
            var gate=ResumePositionGate(tracker.snapshot())
            var filter=ProvisionalMoveFilter()
            val matcher=LegalObservationMatcher()
            var epoch=0L;var sequence=0L;var next=202L
            val started=SystemClock.elapsedRealtime()
            NanoChessQEngine(context).use { engine ->
                val pipeline=VisionPipeline(engine)
                while(next<=end) {
                    val remaining=started+next-SystemClock.elapsedRealtime()
                    if(remaining>0) Thread.sleep(remaining)
                    val mediaMs=maxOf(next,SystemClock.elapsedRealtime()-started)
                    if(mediaMs>end) break
                    val current=state.get()
                    check(current.error==null && current.runToken==token) { "Replay session stopped: $current" }
                    current.recovery?.takeIf { it.token==token && it.epoch>epoch }?.let { handoff ->
                        reviewer.invalidate();tracker.replaceMoves(handoff.moves)
                        gate=ResumePositionGate.afterRecovery(tracker.snapshot())
                        filter=ProvisionalMoveFilter();epoch=handoff.epoch
                    }
                    val source=requireNotNull(reader.getFrameAtTime(mediaMs*1000,MediaMetadataRetriever.OPTION_CLOSEST))
                    val scaled=Bitmap.createScaledBitmap(source,360,640,true)
                    val bitmap=Bitmap.createBitmap(480,640,Bitmap.Config.ARGB_8888)
                    Canvas(bitmap).drawBitmap(scaled,60f,0f,null)
                    if(scaled!==source)scaled.recycle();source.recycle()
                    val now=SystemClock.elapsedRealtime();val wall=System.currentTimeMillis()
                    val timestamp=mediaMs*1000000;sequence++
                    val before=tracker.snapshot()
                    val chainContext=tracker.observedContextStart()
                    val measured=mutableListOf<MeasuredInput>();val identities=mutableListOf<FloatArray>()
                    try {
                        val result=pipeline.analyze(bitmap,0,now,
                            onMeasured={ name,o ->
                                val fit=o.effectiveFit;val rect=o.readRect;identities+=o.classes
                                measured+=MeasuredInput(name,o.pieceInput,o.geometrySource,fit?.sigma ?: Double.NaN,
                                    fit?.inliers ?: 0,o.frameWidth,o.frameHeight,o.localizationRotation,
                                    (listOf(rect.x,rect.y,rect.width,rect.height)+(fit?.corners?.flatMap { listOf(it.x,it.y) } ?: emptyList())).toDoubleArray(),
                                    o.classes.takeIf { p -> p.size==832 && p.all { it.isFinite() } }?.copyOf())
                            },
                            recoveryKey={ matcher.recoveryKey(before.fen,it) ?: tracker.observedContinuationRecoveryKey(it,now) },
                            journalKey=if(current.journal.issues.any { blocksProtocol(it.state) }) ({ p -> matcher.uniquePlacement(before.fen,p) }) else null,
                            acceptsObservation={ if(!gate.matched)gate.accepts(it) else matcher.matches(before.fen,it)||tracker.acceptsObservedContinuation(it,now) })
                        val aligned=gate.observe(result.probabilities,now)
                        val after=if(aligned) LiveObservationGate.update(tracker,filter,matcher,result.probabilities,now,result.twoPlyCorroborated) else null
                        val kind=when {
                            !BoardGeometry.goodFit(result.fit)->"NO_GEOMETRY"
                            result.probabilities==null->"NO_OBSERVATION"
                            !aligned && gate.accepts(result.probabilities)->"ALIGNING"
                            !aligned->"UNALIGNED"
                            !tracker.sequenceConsistent(now) && !matcher.matches(before.fen,result.probabilities)->"CONFLICT"
                            else->"CONSISTENT"
                        }
                        controller.evidence(token,FrameEvidence(sequence,now,wall,timestamp,kind,before,after,
                            measured,identities.indexOfLast { it===result.probabilities },historyEpoch=epoch,
                            chainContextElapsedMs=chainContext))
                        reviewer.offer(sequence,now,timestamp,epoch,kind in setOf("CONFLICT","UNALIGNED"),result.fit,
                            result.observation?.geometrySource ?: "unknown") { bitmap.copy(Bitmap.Config.ARGB_8888,false) }
                        val durable=state.get().current!!
                        trace.appendLine("$sequence\t$mediaMs\t$now\t${result.observation?.geometrySource}\t$kind\t${durable.moves.size}\t${GameExport.verifiedPrefixCount(durable)}\t${after?.moves}\t${after?.provisionalSan}\t$epoch\t${state.get().journal.issues.count { blocksProtocol(it.state) }}")
                        trace.flush()
                        File(directory,"progress.json").writeText(JSONObject().put("mediaMs",mediaMs).put("sequence",sequence)
                            .put("confirmed",durable.moves.size).put("exportable",GameExport.verifiedPrefixCount(durable))
                            .put("moves",durable.snapshot().moves).put("candidate",durable.provisionalSan)
                            .put("issues",state.get().journal.issues.filter { blocksProtocol(it.state) }.map { "${it.reason}:${it.anchorMoves}" })
                            .put("epoch",epoch).toString(2))
                    } finally { bitmap.recycle() }
                    next=mediaMs+500
                }
            }
            reviewer.close()
            controller.pause(token);awaitState { it.runToken==null };paused=true
            // Let the real paused analysis finish. It cannot pick an older convenient endpoint.
            val settleDeadline=SystemClock.elapsedRealtime()+30000
            var settledSince=SystemClock.elapsedRealtime();var signature=""
            while(true) {
                val observed=state.get()
                val key="${observed.current?.snapshot()}|${observed.current?.uncertainties}|${observed.postGameAnalysis}"
                if(key!=signature || observed.postGameAnalysis=="RUNNING") {
                    signature=key;settledSince=SystemClock.elapsedRealtime()
                }
                if(SystemClock.elapsedRealtime()-settledSince>=3500)break
                check(SystemClock.elapsedRealtime()<settleDeadline) { "Post-game analysis did not settle" }
                Thread.sleep(50)
            }
            val game=requireNotNull(state.get().current)
            val latch=CountDownLatch(1)
            var exported: Result<Pair<ExportPayload,File>>?=null
            ExportFiles.prepare(context,game,ExportFormat.PGN) { exported=it;latch.countDown() }
            check(latch.await(10,TimeUnit.SECONDS))
            val (payload,file)=requireNotNull(exported).getOrThrow()
            val written=CountDownLatch(1);var writeResult: Result<Unit>?=null
            ExportFiles.write(context,file,Uri.fromFile(File(directory,"automatic.pgn"))) { writeResult=it;written.countDown() }
            check(written.await(10,TimeUnit.SECONDS));requireNotNull(writeResult).getOrThrow()
            File(directory,"automatic.fen").writeText(GameExport.create(game,ExportFormat.FEN).text)
            // Oracle is evaluation-only, after the full run and the actual export.
            val expected=instrumentation.context.assets.open("recovery/full-game-expected.san").bufferedReader()
                .use { it.readText().trim().split(Regex("\\s+")) }
            val actual=game.moves.map { it.san }
            val prefix=actual.zip(expected).takeWhile { it.first==it.second }.size
            val summary=JSONObject().put("database","$id.db").put("gameId",game.id)
                .put("frames",sequence).put("endMs",end).put("confirmed",actual.size)
                .put("matchingPrefix",prefix).put("expected",expected.size)
                .put("exported",GameExport.verifiedPrefixCount(game)).put("candidate",game.provisionalSan)
                .put("issues",game.uncertainties.size).put("postGameAnalysis",state.get().postGameAnalysis)
                .put("result",game.result).put("exportName",payload.name)
            File(directory,"result.json").writeText(summary.toString(2))
            assertEquals("No invented confirmed moves: $summary",expected.take(actual.size),actual)
            if(end>=1688202) {
                assertEquals("Full automatic history: $summary",117,actual.size)
                assertEquals("No unresolved PGN boundary: $summary",117,GameExport.verifiedPrefixCount(game))
                assertTrue(game.uncertainties.isEmpty())
            }
        } finally {
            trace.close();reader.release();reviewer.close()
            if(!paused) { controller.pause();runCatching { awaitState { it.runToken==null } } }
            instrumentation.runOnMainSync { unsubscribe?.invoke() }
            controller.close()
        }
    }
}
