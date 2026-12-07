package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.*
import dev.chessvision.app.session.GameHistory
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional local recorded-video replay. Reads the user's saved clip; never opens Room or camera.
 * The 720x1280 recording omits the analysis image's side margins; padded reconstruction is explicit. */
class FullGameReplayDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val clip get()=File(context.filesDir,"recordings/chessvision-34b1f73d-ab94-4c51-a487-d431b814666b.mp4")
    private val firstFit=BoardFit(listOf(Point(349.0293712682629,425.3163113275512),
        Point(126.3567546406819,463.40874180943047),Point(102.33383052801521,188.68378324021177),
        Point(335.5966965102506,194.96726978568063)),64,.2419563233468693)
    private fun image(reader: MediaMetadataRetriever, millis: Long): Bitmap {
        val source=requireNotNull(reader.getFrameAtTime(millis*1000,MediaMetadataRetriever.OPTION_CLOSEST))
        val scaled=Bitmap.createScaledBitmap(source,360,640,true)
        return Bitmap.createBitmap(480,640,Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(scaled,60f,0f,null)
            if(scaled!==source) scaled.recycle();source.recycle()
        }
    }
    @Test fun geometryAcrossEntireRecordedGameAndRejectedFalseAnchor() {
        assumeTrue("Local full-game video required",clip.isFile)
        val reader=MediaMetadataRetriever();reader.setDataSource(clip.absolutePath)
        val output=File(context.filesDir,"full-game-geometry-replay.tsv")
        var found=0;var total=0
        try { output.bufferedWriter().use { out -> VisualBoardTracker().use { tracker ->
            for(t in 202L..1688202L step 1000L) {
                val bitmap=image(reader,t)
                val started=android.os.SystemClock.elapsedRealtime()
                val fit=try { tracker.resolve(bitmap,if(total==0) firstFit else null,t) } finally { bitmap.recycle() }
                val elapsed=android.os.SystemClock.elapsedRealtime()-started
                total++;if(fit!=null) found++
                assertTrue(fit==null || BoardGeometry.inFrame(fit,480,640))
                out.appendLine("$t\t${fit!=null}\t${tracker.source}\t${tracker.diagnostic}\t${fit?.corners}\t$elapsed");out.flush()
            }
            out.appendLine("SUMMARY\t$found/$total")
        } } } finally { reader.release() }
        assertTrue("Fresh geometry $found/$total; see report",found>=total*.90)
    }
    @Test fun firstMovesThroughActualModelsAndCameraPolicy() {
        assumeTrue("Local full-game video required",clip.isFile)
        val reader=MediaMetadataRetriever();reader.setDataSource(clip.absolutePath)
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val expected=InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/full-game-expected.san")
            .bufferedReader().use { it.readText().trim().split(Regex("\\s+")) }
        val arguments=InstrumentationRegistry.getArguments()
        val end=arguments.getString("replayEndMs")?.toLong() ?: 120202L
        val step=arguments.getString("replayStepMs")?.toLong() ?: 500L
        // The rapid visible opening ends at Bg5. The following eight-second loss needs
        // the historical recovery worker, which this live-policy-only test does not run.
        val minimum=arguments.getString("replayMinPlies")?.toInt() ?: 11
        val output=File(context.filesDir,"full-game-opening-replay.tsv")
        val raw=java.io.DataOutputStream(File(context.filesDir,"full-game-opening-selected.bin").outputStream()).apply { writeInt(((end-202)/step+1).toInt()) }
        val journal=java.io.DataOutputStream(File(context.filesDir,"full-game-opening-evidence.bin").outputStream()).apply { writeInt(((end-202)/step+1).toInt()) }
        try { NanoChessQEngine(context).use { engine ->
            val pipeline=VisionPipeline(engine)
            output.bufferedWriter().use { out ->
                for(t in 202L..end step step) {
                    val bitmap=image(reader,t);val before=tracker.snapshot()
                    val measured=mutableListOf<dev.chessvision.app.journal.MeasuredInput>()
                    val frame=try { pipeline.analyze(bitmap,0,t,
                        onMeasured={ source,observation ->
                            val fit=observation.effectiveFit;val rect=observation.readRect
                            measured += dev.chessvision.app.journal.MeasuredInput(source,observation.pieceInput,
                                observation.geometrySource,fit?.sigma ?: Double.NaN,fit?.inliers ?: 0,
                                observation.frameWidth,observation.frameHeight,observation.localizationRotation,
                                (listOf(rect.x,rect.y,rect.width,rect.height)+(fit?.corners?.flatMap { listOf(it.x,it.y) } ?: emptyList())).toDoubleArray(),
                                observation.classes.takeIf { p -> p.size==832 && p.all { it.isFinite() } }?.copyOf())
                        },
                        recoveryKey={matcher.recoveryKey(before.fen,it) ?: tracker.observedContinuationRecoveryKey(it,t)},
                        acceptsObservation={matcher.matches(before.fen,it)||tracker.acceptsObservedContinuation(it,t)})
                    } finally { bitmap.recycle() }
                    val encoded=dev.chessvision.app.journal.EvidenceCodec.encode(measured)
                    journal.writeLong(t);journal.writeInt(encoded.size);journal.write(encoded);journal.flush()
                    raw.writeLong(t);raw.writeBoolean(frame.twoPlyCorroborated);raw.writeBoolean(frame.probabilities!=null)
                    frame.probabilities?.forEach(raw::writeFloat);raw.flush()
                    val state=LiveObservationGate.update(tracker,filter,matcher,frame.probabilities,t,frame.twoPlyCorroborated)
                    val moves=GameHistory.sans(state.moves)
                    out.appendLine("$t\t${frame.observation?.geometrySource}\t${frame.probabilities!=null}\t${state.moves}\t${state.provisionalSan}\t${frame.inferenceMs}\t${frame.inferenceCount}");out.flush()
                    assertEquals("No invented moves at $t",expected.take(moves.size),moves)
                }
            }
        } } finally { reader.release();raw.close();journal.close() }
        assertTrue("Opening must advance beyond original freeze: ${tracker.snapshot().moves}",GameHistory.sans(tracker.snapshot().moves).size>=minimum)
    }
    @Test fun recordedFalseModelAnchorsCannotReplaceTheBoard() {
        assumeTrue("Local full-game video required",clip.isFile)
        val reader=MediaMetadataRetriever();reader.setDataSource(clip.absolutePath)
        val wrongOutside=BoardFit(listOf(Point(325.048,450.254),Point(-10.583,472.841),
            Point(63.839,74.640),Point(333.947,226.217)),61,.507861)
        val wrongInside=BoardFit(listOf(Point(324.372,412.842),Point(115.734,513.484),
            Point(49.496,124.791),Point(313.264,190.168)),64,.551812)
        try {
            for((t,fit) in listOf(646833L to wrongOutside,947682L to wrongInside)) {
                val bitmap=image(reader,t)
                try { VisualBoardTracker().use { tracker ->
                    assertTrue(BoardGeometry.goodFit(fit))
                    assertNull("Wrong recorded model anchor at $t",tracker.resolve(bitmap,fit,0))
                } } finally { bitmap.recycle() }
            }
        } finally { reader.release() }
    }

    @Test fun sampledGeometryDiagnostics() {
        assumeTrue("Local full-game video required",clip.isFile)
        val reader=MediaMetadataRetriever();reader.setDataSource(clip.absolutePath)
        try { File(context.filesDir,"full-game-geometry-samples.tsv").bufferedWriter().use { out ->
            VisualBoardTracker().use { tracker ->
                for(t in listOf(202L,20202L,60202L,100202L,200202L,400202L,600202L,800202L,960202L,1000202L,1200202L,1400202L,1680202L)) {
                    val bitmap=image(reader,t)
                    if(t==202L||t==400202L) File(context.filesDir,"geometry-sample-$t.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
                    val fit=try { tracker.resolve(bitmap,if(t==202L)firstFit else null,t) } finally { bitmap.recycle() }
                    out.appendLine("$t\t${fit!=null}\t${tracker.diagnostic}\t${fit?.corners}");out.flush()
                }
            }
        } } finally { reader.release() }
    }

    @Test fun sparseEndgameDoesNotLoseVisibleBoardForTwelveSeconds() {
        assumeTrue("Local full-game video required",clip.isFile)
        val reader=MediaMetadataRetriever();reader.setDataSource(clip.absolutePath)
        var found=0
        try { File(context.filesDir,"full-game-sparse-endgame.tsv").bufferedWriter().use { out ->
            VisualBoardTracker().use { tracker ->
                val first=image(reader,202)
                try { assertNotNull(tracker.resolve(first,firstFit,202)) } finally { first.recycle() }
                // Video inspection: unobstructed here; a hand covers the board at 1622–1624 s.
                for(t in 1608202L..1620202L step 1000L) {
                    val bitmap=image(reader,t)
                    val fit=try { tracker.resolve(bitmap,null,t) } finally { bitmap.recycle() }
                    if(fit!=null)found++
                    out.appendLine("$t\t${fit!=null}\t${tracker.diagnostic}");out.flush()
                }
            }
        } } finally { reader.release() }
        assertTrue("Visible sparse board $found/13",found>=12)
    }

    @Test fun recordedOpeningGapRecoversWithinTheDeviceBudget() {
        val inputFile=File(context.filesDir,"full-game-opening-evidence.bin")
        val trace=File(context.filesDir,"full-game-opening-replay.tsv")
        assumeTrue("Run the 140-second model replay first",inputFile.isFile && trace.isFile)
        val basis=trace.readLines().first { it.startsWith("106202\t") }.split('\t')[3]
        val anchor=GameHistory.replay(BayesianMoveTracker.START_FEN,basis).fen
        val frames=java.io.DataInputStream(inputFile.inputStream()).use { input ->
            List(input.readInt()) { i ->
                val t=input.readLong();val bytes=ByteArray(input.readInt());input.readFully(bytes)
                dev.chessvision.app.recovery.RecoveryFrame(i+1L,t,t*1000000,emptyList(),
                    "native-full-game-replay",encodedInputs=bytes)
            }.filter { it.elapsedMs>=106202 }
        }
        assumeTrue("Later actual h6 frames required",frames.last().elapsedMs>=140202)
        val recovery=dev.chessvision.app.recovery.HistoryRecovery()
        val early=recovery.recover(anchor,frames.filter { it.elapsedMs<=120202 })
        assertEquals("BUDGET_EXHAUSTED",early.status)
        val start=android.os.SystemClock.elapsedRealtime()
        val proof=recovery.recover(anchor,frames.filter { it.elapsedMs<=129202 })
        val elapsed=android.os.SystemClock.elapsedRealtime()-start
        File(context.filesDir,"full-game-opening-recovery.txt").writeText(
            "basis=$basis\nearly=${early.status}\n${proof.status} nodes=${proof.nodes} elapsedMs=$elapsed\nsans=${proof.sans}\n")
        assertEquals("UNIQUE",proof.status)
        assertEquals(listOf("Be6","Bxe6","fxe6","O-O","h6"),proof.sans)
        assertEquals(6,proof.horizon)
        assertEquals("NO_PATH",recovery.recover(anchor,frames).status)
    }

}
