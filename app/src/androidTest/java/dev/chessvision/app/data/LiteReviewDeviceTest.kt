package dev.chessvision.app.data

import android.graphics.BitmapFactory
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import dev.chessvision.app.vision.LiteReviewEngine
import org.junit.Assert.*
import org.junit.Test

class LiteReviewDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val start=BayesianMoveTracker.START_FEN
    private val moves="e4 d5 exd5 Qxd5 Nc3 Qxg2"
    private val target get()=GameHistory.replay(start,moves).fen
    private fun inputs(fen: String): List<MeasuredInput> {
        val labels=HistoryRecovery.labels(fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        val input=MeasuredInput("lite-review","lite-full","optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return listOf(input,input.copy(pieceInput="lite-crop"))
    }
    @Test fun delayedReviewPreservesRawEvidenceAndOnlyCommitsHistoricalPrefix() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!;val journal=RoomEvidenceJournal(db)
            journal.start(run,game,0,10000)
            val issue=ProtocolIssueRow("gap",game.id,run,10000,null,"CONFLICT","",start,"UNRESOLVED",1)
            db.journal().issues(listOf(issue))
            val wrong=EvidenceCodec.encode(inputs(target.replace("PPPP1PqP","PPPP1PPP")))
            db.journal().frames((1L..5L).map { seq -> JournalFrameRow(run,seq,seq*600,10000+seq*600,seq*1000000,
                "CONFLICT",start,"",null,null,0,wrong,"video.mp4",seq*600,0) })
            val review=ReviewedBatch("batch",0,2500,11000,(3L..4L).map { seq -> ReviewedFrame(seq,seq*600,seq*1000000,inputs(target)) })
            assertFalse(journal.storeReview(db,run,review.copy(frames=review.frames.map { it.copy(imageTimestampNs=1) })))
            assertFalse(RoomEvidenceJournal(db,spaceAvailable={false}).storeReview(db,run,review))
            assertTrue(journal.storeReview(db,run,review));assertFalse(journal.storeReview(db,run,review))
            val rows=RecoveryWindows(db).load(issue,run,4)!!.map { row ->
                val r=db.journal().review(run,row.sequence)
                RecoveryFrame(row.sequence,row.elapsedMs,row.imageTimestampNs,EvidenceCodec.decode(r?.evidence ?: row.evidence!!),run,r?.batchId)
            }
            val proof=HistoryRecovery().recover(start,rows)
            assertEquals("UNIQUE",proof.status);assertEquals(moves.split(" "),proof.sans);assertTrue(proof.historical)
            val basis=HistoryBasis.of(game);val revision=db.journal().revisionCount(game.id)
            assertFalse(repo.applyRecovery(db,basis,revision,issue,proof,20000,run,33000))
            assertFalse(repo.applyRecovery(db,basis,revision,issue,proof.copy(reviewedReferences=emptyList()),20000,run,11000))
            try { db.runInTransaction { assertTrue(repo.applyRecovery(db,basis,revision,issue,proof,20000,run,11000));error("rollback") };fail() }
            catch(_:IllegalStateException) { }
            assertTrue(repo.get(game.id)!!.moves.isEmpty());assertEquals("UNRESOLVED",db.journal().pendingIssues(game.id).single().state)
            assertTrue(repo.applyRecovery(db,basis,revision,issue,proof,20000,run,11000))
            assertFalse(repo.applyRecovery(db,basis,revision,issue,proof,21000,run,12000))
            val saved=repo.get(game.id)!!
            assertEquals(moves.split(" "),saved.moves.map { it.san })
            val tail=saved.uncertainties.single();assertEquals("REVIEW_TAIL",tail.reason)
            assertEquals(moves.split(" "),GameHistory.sans(tail.anchorMoves));assertEquals(5L,tail.startSequence)
            assertEquals(6,GameExport.verifiedPrefixCount(saved))
            assertTrue(GameExport.create(saved,ExportFormat.PGN).text.contains("Qxg2"))
            assertTrue(db.journal().revisions(game.id).last().origin.contains("rejected=$run:1,$run:2"))
            (1L..5L).forEach { assertArrayEquals(wrong,db.journal().frame(run,it)!!.evidence) }
            assertEquals("video.mp4",db.journal().frame(run,4)!!.videoFile)
        } finally { db.close() }
    }
    @Test fun sourceGapAndClosedRunRejectReview() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val service=SessionService(RoomGameRepository(db));service.load();service.create();service.resume()
            val journal=RoomEvidenceJournal(db);val run=service.runToken!!;journal.start(run,service.current!!,0,10000)
            val input=inputs(target);val bytes=EvidenceCodec.encode(input)
            db.journal().frames(listOf(1L,3L).map { seq -> JournalFrameRow(run,seq,seq*600,10000+seq*600,seq*1000000,
                "CONFLICT",start,"",null,null,0,bytes,null,null,0) })
            val batch=ReviewedBatch("batch",0,2000,10000,listOf(1L,3L).map { ReviewedFrame(it,it*600,it*1000000,input) })
            assertFalse(journal.storeReview(db,run,batch));assertNull(db.journal().lastReview(run))
            db.journal().frames(listOf(JournalFrameRow(run,2,1200,11200,2000000,"NO_GEOMETRY",start,"",null,null,0,bytes,null,null,0)))
            assertFalse(journal.storeReview(db,run,batch))
            journal.end(run,"PAUSED_OR_REVIEWED",20000)
            assertFalse(journal.storeReview(db,run,batch))
        } finally { db.close() }
    }
    @Test fun bundledLiteReadsActualG2ImagesWithoutChangingTheirPixels() {
        val truth=HistoryRecovery.labels(target)
        LiteReviewEngine(context).use { engine ->
            for(name in listOf("fresh","crop")) {
                val image=InstrumentationRegistry.getInstrumentation().context.assets.open("g2-$name.png").use { BitmapFactory.decodeStream(it) }
                try {
                    val start=System.nanoTime();val p=engine.classify(image)
                    android.util.Log.i("ChessVision","LITE_BUNDLED_TEST input=$name ms=${(System.nanoTime()-start)/1e6}")
                    val predicted=(0..63).map { s -> ".PNBRQKpnbrqk"[(0..12).maxBy { p[s*13+it] }] }.joinToString("")
                    assertEquals(truth,predicted)
                } finally { image.recycle() }
            }
        }
    }
}
