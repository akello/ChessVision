package dev.chessvision.app.video

import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.Room
import android.net.Uri
import dev.chessvision.app.data.*
import dev.chessvision.app.export.ExportFiles
import dev.chessvision.app.session.*
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class VideoProtocolDeviceTest {
    @Test fun fullSavedGameThroughRoomAndExport() {
        val instrumentation=InstrumentationRegistry.getInstrumentation();val context=instrumentation.targetContext
        val source=context.getDatabasePath("protocol-replay-1796456227649.db")
        assumeTrue(source.isFile)
        val id="video-acceptance-${System.currentTimeMillis()}"
        val directory=File(context.filesDir,id).apply { mkdirs() }
        File(context.filesDir,"latest-video-acceptance.txt").writeText(id)
        source.copyTo(context.getDatabasePath("$id.db"))
        val db=Room.databaseBuilder(context,GameDatabase::class.java,"$id.db").build()
        try {
            val repository=RoomGameRepository(db);val original=repository.all().single()
            assertEquals(967,db.journal().count(original.id).toInt())
            val game=original.copy(videos=listOf(SavedVideo("chessvision-34b1f73d-ab94-4c51-a487-d431b814666b.mp4",original.createdAtMs,VideoStatus.READY)))
            repository.save(game)
            var last=-5000L
            val result=VideoRecovery(context,db).analyze(game,{false}) { pts,plies ->
                if(pts-last>=5000) { last=pts
                    File(directory,"progress.json").writeText(JSONObject().put("ptsMs",pts).put("plies",plies)
                        .put("pass",db.videoAnalysis().latest(game.id)?.id).toString(2))
                }
            }
            val pass=db.videoAnalysis().get(result.passId)!!
            val applied=VideoAnalysisStore(db).apply(pass.id,File(context.filesDir,"recordings/${pass.fileName}"))
            val saved=repository.get(game.id)!!
            val latch=java.util.concurrent.CountDownLatch(1);var export:Result<Pair<ExportPayload,File>>?=null
            ExportFiles.prepare(context,saved,ExportFormat.PGN) { export=it;latch.countDown() }
            check(latch.await(10,java.util.concurrent.TimeUnit.SECONDS))
            val file=export!!.getOrThrow().second
            val done=java.util.concurrent.CountDownLatch(1);var written:Result<Unit>?=null
            ExportFiles.write(context,file,Uri.fromFile(File(directory,"automatic.pgn"))) { written=it;done.countDown() }
            check(done.await(10,java.util.concurrent.TimeUnit.SECONDS));written!!.getOrThrow()
            File(directory,"automatic.fen").writeText(GameExport.create(saved,ExportFormat.FEN).text)
            File(directory,"analysis-sans.txt").writeText(pass.proposedMoves)
            // Evaluation only, AFTER all inference, guarded apply and actual export.
            val expected=instrumentation.context.assets.open("recovery/full-game-expected.san").bufferedReader().use { it.readText().trim().split(Regex("\\s+")) }
            val summary=JSONObject().put("database","$id.db").put("pass",pass.id).put("state",pass.state)
                .put("complete",pass.complete).put("frames",pass.frameCount).put("bytes",pass.byteCount)
                .put("proposed",result.plies).put("applied",applied).put("confirmed",saved.moves.size)
                .put("exported",GameExport.verifiedPrefixCount(saved)).put("expected",117)
            File(directory,"result.json").writeText(summary.toString(2))
            for(proof in db.videoAnalysis().proofs(pass.id)) {
                val sans=GameHistory.sans(proof.moves)
                assertEquals("Invented intermediate video proof at ${proof.sequence}: $summary",expected.take(sans.size),sans)
            }
            assertEquals("Full video analysis: $summary",expected,GameHistory.sans(pass.proposedMoves))
            assertTrue("Guarded history apply: $summary",applied)
            assertEquals(117,GameExport.verifiedPrefixCount(saved))
            assertTrue(saved.uncertainties.isEmpty())
        } finally { db.close() }
    }
    @Test fun additionalFrames() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val video=File(context.filesDir,"recordings/chessvision-34b1f73d-ab94-4c51-a487-d431b814666b.mp4")
        assumeTrue(video.isFile)
        val end=InstrumentationRegistry.getArguments().getString("videoEndMs")?.toLong() ?: Long.MAX_VALUE/1000
        val id="video-protocol-${System.currentTimeMillis()}"
        val directory=File(context.filesDir,id).apply { mkdirs() }
        File(context.filesDir,"latest-video-protocol.txt").writeText(id)
        val proofs=File(directory,"proofs.jsonl").bufferedWriter()
        val history=VideoHistory(BayesianMoveTracker.START_FEN) { sans,proof ->
            proofs.appendLine(JSONObject().put("sans",sans.joinToString(" ")).put("sequence",proof.references.last().sequence)
                .put("nodes",proof.nodes).put("references",proof.references.toString()).toString());proofs.flush()
        }
        try {
            DataOutputStream(GZIPOutputStream(File(directory,"frames.bin.gz").outputStream())).use { out ->
                out.writeUTF(id)
                VideoObservations(context).read(video,id,{GameHistory.replay(BayesianMoveTracker.START_FEN,history.sans.joinToString(" ")).fen},end*1000) { frame ->
                    val bytes=EvidenceCodec.encode(frame.inputs)
                    out.writeLong(frame.sequence);out.writeLong(frame.imageTimestampNs);out.writeInt(bytes.size);out.write(bytes);out.flush()
                    history.accept(frame)
                    File(directory,"progress.json").writeText(JSONObject().put("sequence",frame.sequence).put("ptsMs",frame.elapsedMs)
                        .put("plies",history.sans.size).put("sans",history.sans.joinToString(" "))
                        .put("status",history.status).put("provedThrough",history.provedThrough).toString(2))
                }
            }
            history.finish()
            val expected=instrumentation.context.assets.open("recovery/full-game-expected.san").bufferedReader().use { it.readText().trim().split(Regex("\\s+")) }
            assertEquals("No invented confirmed moves",expected.take(history.sans.size),history.sans)
            if(end>=1688202) assertEquals(117,history.sans.size)
        } finally { proofs.close() }
    }
}
