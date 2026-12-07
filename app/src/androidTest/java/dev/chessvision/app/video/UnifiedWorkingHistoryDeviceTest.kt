package dev.chessvision.app.video

import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import java.io.File
import java.io.DataOutputStream
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.RecoveryFrame
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Actual source routing and production working analysis; originals are read-only. */
class UnifiedWorkingHistoryDeviceTest {
    private val gameId=InstrumentationRegistry.getArguments().getString("replayGameId","041e3a23-40fb-4e6a-ac5c-44401334009c")
    private val clip="chessvision-0cd7e886-52c9-4a28-99f3-dba97552bd0c.mp4"

    @Test fun savedJpegBoundaryUsesVideoOnlyAfterTheArchiveAndCacheEmitsNoFreshFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("unifiedSources")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(context.filesDir,"recordings/$clip")
        val folder=File(context.filesDir,"unified-history-audit").apply { mkdirs() }
        val scan=FrameArchive.scan(context,gameId,clip)
        val first=scan.rows.first { it.elapsedMs>=292_000 }.elapsedMs
        val last=scan.rows.last().elapsedMs
        val through=last+8000
        val ranges=mutableListOf<HistoricalMediaPlan.Range>()
        val decoded=mutableListOf<Pair<Long,Long>>()
        val frames=JSONArray();val started=SystemClock.elapsedRealtime()
        val end=HistoricalLiteSource(context,dev.chessvision.app.vision.LiteReviewEngine.postGameThreads)
            .read(gameId,clip,file,"routing-audit",{SystemClock.elapsedRealtime()-started>240_000},
            fromUs=first*1000,throughUs=through*1000,videoStepUs=3_000_000,denseTerminal=false,
            allowOpeningReferenceScan=false,
            onRange={ranges+=it},onVideoRead={a,b->decoded+=a to b}) { frame ->
            frames.put(JSONObject().put("ptsMs",frame.elapsedMs).put("inputs",frame.inputs.size)
                .put("source",ranges.last().source.name))
            assertTrue(frame.elapsedMs in first..through)
        }
        val report=JSONObject().put("firstMs",first).put("lastJpegMs",last).put("throughMs",through)
            .put("elapsedMs",SystemClock.elapsedRealtime()-started).put("frames",frames)
            .put("ranges",JSONArray(ranges.map { JSONObject().put("source",it.source.name).put("fromMs",it.fromMs).put("throughMs",it.throughMs) }))
            .put("decoderRequests",JSONArray(decoded.map { JSONObject().put("fromUs",it.first).put("throughUs",it.second) }))
        File(folder,"routing.json").writeText(report.toString(2))
        assertFalse(end.complete)
        assertEquals(2,ranges.size);assertEquals(HistoricalMediaPlan.Source.JPEG,ranges.first().source)
        assertEquals(HistoricalMediaPlan.Source.VIDEO,ranges.last().source)
        assertEquals(listOf((last+1)*1000 to through*1000),decoded)
        assertTrue((0 until frames.length()).any { frames.getJSONObject(it).getString("source")=="JPEG" && frames.getJSONObject(it).getInt("inputs")>0 })
        assertTrue((0 until frames.length()).any { frames.getJSONObject(it).getString("source")=="VIDEO" && frames.getJSONObject(it).getInt("inputs")>0 })
        val cacheTimes=(first..through step 1000).toList()+through
        val cacheRanges=mutableListOf<HistoricalMediaPlan.Range>()
        HistoricalLiteSource(context).read(gameId,clip,file,"cache-only",{false},fromUs=(first+500)*1000,
            throughUs=(through-500)*1000,measuredTimes=cacheTimes.distinct(),onRange={cacheRanges+=it},
            onVideoRead={_,_->fail("Decoder opened for cached interval")}) { fail("Cache must not become a fresh observation") }
        assertTrue(cacheRanges.isNotEmpty() && cacheRanges.all { it.source==HistoricalMediaPlan.Source.CACHE })
        try {
            HistoricalLiteSource(context).read(gameId,clip,file,"cancelled",{true},fromUs=first*1000,
                throughUs=through*1000,onVideoRead={_,_->fail("Decoder opened after cancellation")}) { fail("Frame after cancellation") }
            fail("Cancellation ignored")
        } catch(e:IllegalStateException) { assertEquals("VIDEO_CANCELLED",e.message) }
    }

    @Test fun productionAnalysisMeasuresReferenceTranscriptSourcesAndTime() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("unified75")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val folder=File(context.filesDir,args.getString("auditFolder","unified-history-audit")).apply { mkdirs() }
        val modes=args.getString("modes","warm,cold").split(",")
        for(mode in modes) {
            require(mode in setOf("warm","cold"))
            val name="unified-${UUID.randomUUID()}.db"
            val original=context.getDatabasePath("chessvision.db")
            original.copyTo(context.getDatabasePath(name))
            File(original.path+"-wal").takeIf { it.isFile }?.copyTo(File(context.getDatabasePath(name).path+"-wal"))
            val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
            val auditStarted=System.currentTimeMillis()
            try {
                val game=requireNotNull(RoomGameRepository(db).get(gameId))
                val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(gameId)
                if(mode=="cold") db.openHelper.writableDatabase.execSQL("DELETE FROM video_analyses WHERE gameId=?",arrayOf(gameId))
                // Optional exact measured cache from a preceding native pass.
                // Reference SAN is still read only after production analysis.
                args.getString("measuredAsset")?.let { asset ->
                    require(mode=="warm")
                    val file=File(context.filesDir,"recordings/${game.videos.single().fileName}")
                    val store=VideoAnalysisStore(db);val cached=store.start(game,file)
                    assertEquals(args.getString("measuredVideoSha256"),cached.sha256)
                    DataInputStream(InstrumentationRegistry.getInstrumentation().context.assets.open(asset)).use { input ->
                        assertEquals(1,input.readInt())
                        while(true) {
                            val sequence=try { input.readLong() } catch(e:java.io.EOFException) { break }
                            val pts=input.readLong();val timestamp=input.readLong()
                            val bytes=ByteArray(input.readInt());input.readFully(bytes)
                            store.append(cached.id,RecoveryFrame(sequence,pts,timestamp,EvidenceCodec.decode(bytes),cached.id))
                        }
                    }
                    store.finish(cached.id,"LITE_MEASURED_CACHE",false)
                }
                for(attempt in 0 until if(mode=="cold") 2 else 1) {
                    val label=if(attempt==0) mode else "reused"
                    val started=SystemClock.elapsedRealtime()
                    val result=WorkingPostGameRecovery(context,db).analyze(game,
                        cancelled={SystemClock.elapsedRealtime()-started>args.getString("maxReplaySeconds","2400").toLong()*1000}) { pts,plies ->
                        File(folder,"progress.json").writeText(JSONObject().put("mode",label).put("ptsMs",pts)
                            .put("plies",plies).put("elapsedMs",SystemClock.elapsedRealtime()-started).toString())
                    }
                    val m=result.metrics
                    val output=JSONObject().put("mode",label).put("plies",result.sans.size).put("sans",result.sans.joinToString(" "))
                        .put("liteThreads",dev.chessvision.app.vision.LiteReviewEngine.postGameThreads)
                        .put("saved",result.saved).put("rollbacks",result.rollbacks).put("totalMs",m.totalMs)
                        .put("initialReplayMs",m.initialReplayMs).put("measurementMs",m.measurementMs).put("finalReplayMs",m.finalReplayMs)
                        .put("cachedFrames",m.cachedFrames).put("jpegFrames",m.jpegFrames).put("videoFrames",m.videoFrames)
                        .put("repairFromMs",m.repairFromMs).put("initialFit",m.initialFit)
                        .put("ranges",JSONArray(m.ranges.map { JSONObject().put("source",it.source.name).put("fromMs",it.fromMs).put("throughMs",it.throughMs) }))
                    // Evaluation only after the production path, never an inference input.
                    val expected=InstrumentationRegistry.getInstrumentation().context.assets.open(args.getString("referenceAsset","rollback/latest-expected.san"))
                        .bufferedReader().use { it.readText().trim().split(" ") }
                    output.put("exactReference",result.sans==expected).put("expectedPlies",expected.size)
                        .put("matchingPrefix",result.sans.zip(expected).takeWhile { it.first==it.second }.size)
                    if(expected.size==75) output.put("exact75",result.sans==expected)
                    File(folder,"$label.json").writeText(output.toString(2))
                    File(folder,"$label.pgn").writeText(GameExport.workingBundle(game,listOf(WorkingPgnCandidate(result.sans,"replay",0,0,0))).text)
                    assertTrue(result.saved);assertEquals(expected,result.sans)
                    assertEquals(basis,HistoryBasis.of(requireNotNull(RoomGameRepository(db).get(gameId))))
                    assertEquals(revisions,db.journal().revisionCount(gameId))
                    if(attempt>0) assertEquals("Saved valid measurements must not be measured twice",0,result.measured)
                }
            } finally {
                // Preserve actual new tensors even if the final SAN assertion
                // fails; diagnosing a result must not require another Lite run.
                for(pass in db.videoAnalysis().allForGame(gameId).filter { it.createdMs>=auditStarted && it.frameCount>0 }) {
                    DataOutputStream(File(folder,"$mode-${pass.id}.bin").outputStream().buffered()).use { out ->
                        out.writeInt(1);var since=1L
                        while(since<=pass.frameCount) {
                            val rows=db.videoAnalysis().frames(pass.id,since);check(rows.isNotEmpty())
                            for(row in rows) {
                                val bytes=VideoAnalysisStore.unpack(row.evidence)
                                out.writeLong(row.sequence);out.writeLong(row.ptsUs/1000);out.writeLong(row.ptsUs*1000)
                                out.writeInt(bytes.size);out.write(bytes);since=row.sequence+1
                            }
                        }
                    }
                }
                db.close();context.deleteDatabase(name)
            }
        }
    }
}
