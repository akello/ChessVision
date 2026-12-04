package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test

class RecoveryDeviceTest {
    private fun frames(fen: String): List<RecoveryFrame> {
        val labels=HistoryRecovery.labels(fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        val input=MeasuredInput("fixture","board-crop","optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return (0..1).map { RecoveryFrame(it+1L,1000L+it*600,1000000L+it*600,listOf(input,input.copy(pieceInput="full-frame"))) }
    }
    @Test fun realWrongColorG2AfterSixHiddenPliesIsNotReplacedWithExpectedQueen() {
        val stream=InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/hidden-six-g2-wrong-color.bin")
        val frames=java.io.DataInputStream(stream).use { input ->
            List(input.readInt()) {
                val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val bytes=ByteArray(input.readInt());input.readFully(bytes)
                RecoveryFrame(seq,elapsed,stamp,dev.chessvision.app.journal.EvidenceCodec.decode(bytes))
            }
        }
        val result=HistoryRecovery().recover(BayesianMoveTracker.START_FEN,frames)
        assertEquals("NO_PATH",result.status);assertTrue(result.sans.isEmpty())
        val tracker=dev.chessvision.app.game.BeamMoveTracker(requireOccupancyEvidence=true)
        val filter=dev.chessvision.app.game.ProvisionalMoveFilter()
        val matcher=dev.chessvision.app.game.LegalObservationMatcher()
        repeat(60) { n ->
            val shown=dev.chessvision.app.game.LiveObservationGate.update(tracker,filter,matcher,
                frames[n%frames.size].inputs.first().probabilities,n*1500L)
            assertEquals("",shown.moves);assertNull(shown.provisionalSan)
            assertNull(tracker.snapshot().provisionalSan)
        }
    }
    @Test fun actualJournalWindowRecoversOnPhoneWithinProductionBudget() {
        val stream=InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/hidden-capture.bin")
        // AAPT expands .gz assets and removes the suffix; JVM resource retains gzip.
        val frames=java.io.DataInputStream(stream).use { input ->
            List(input.readInt()) {
                val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val bytes=ByteArray(input.readInt());input.readFully(bytes)
                RecoveryFrame(seq,elapsed,stamp,dev.chessvision.app.journal.EvidenceCodec.decode(bytes))
            }
        }
        val result=HistoryRecovery(maxPlies=4).recover(BayesianMoveTracker.START_FEN,frames)
        assertEquals("UNIQUE",result.status);assertEquals(listOf("e4","d5","exd5"),result.sans)
        assertEquals(listOf(372L,373L),result.frames)
    }
    @Test fun productionBudgetRecoversFourPliesOnDeviceAndRevisionIsAtomic() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!
            RoomEvidenceJournal(db).start(run,game,0,10000)
            val issue=ProtocolIssueRow("gap",game.id,run,10000,null,"NO_GEOMETRY","",game.startFen,"OPEN")
            db.journal().issues(listOf(issue))
            val begin=System.nanoTime()
            val measured=frames(GameHistory.replay(game.startFen,"e4 d5 exd5 Qxd5").fen).map { it.copy(runId=run) }
            db.journal().frames(measured.map { f -> JournalFrameRow(run,f.sequence,f.elapsedMs,10000+f.elapsedMs,f.imageTimestampNs,
                "CONFLICT",game.startFen,"",null,null,0,dev.chessvision.app.journal.EvidenceCodec.encode(f.inputs),null,null,0) })
            val result=HistoryRecovery(maxPlies=4).recover(game.startFen,measured)
            android.util.Log.i("ChessVision","RECOVERY_BENCH status=${result.status} nodes=${result.nodes} ms=${(System.nanoTime()-begin)/1e6}")
            assertEquals("UNIQUE",result.status)
            val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
            // Nested transaction rollback must undo both the corrected history and RESOLVED.
            try { db.runInTransaction { assertTrue(repo.applyRecovery(db,basis,revisions,issue,result,11000));error("rollback") };fail() }
            catch(_:IllegalStateException) { }
            assertTrue(repo.get(game.id)!!.moves.isEmpty());assertEquals("OPEN",db.journal().issues(game.id).single().state)
            assertTrue(repo.applyRecovery(db,basis,revisions,issue,result,12000))
            assertEquals(listOf("e4","d5","exd5","Qxd5"),repo.get(game.id)!!.moves.map { it.san })
            assertTrue(repo.get(game.id)!!.uncertainties.isEmpty())
            assertEquals("RESOLVED",db.journal().issues(game.id).single().state)
            assertTrue(db.journal().revisions(game.id).single().origin.contains("frames=$run:1,$run:2"))
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result,13000))
        } finally { db.close() }
    }
    @Test fun concurrentManualEditPreventsApplyingAnOldSearchResult() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!
            RoomEvidenceJournal(db).start(run,game,0,10000)
            val issue=ProtocolIssueRow("gap",game.id,run,10000,null,"NO_GEOMETRY","",game.startFen,"OPEN")
            db.journal().issues(listOf(issue))
            val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
            service.correct("d4 d5")
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,RecoveryResult("UNIQUE",listOf("e4")),12000))
            assertEquals(listOf("d4","d5"),repo.get(game.id)!!.moves.map { it.san })
            assertEquals("OPEN",db.journal().issues(game.id).single().state)
        } finally { db.close() }
    }
    @Test fun measuredIsolatedFalseRf3InputIsNotTwoWitnesses() {
        val text=InstrumentationRegistry.getInstrumentation().context.assets.open("qxg7-false-recovery.txt").bufferedReader().use { it.readText() }
        val p=text.split(',').map(String::toFloat).toFloatArray()
        val frames=frames(BayesianMoveTracker.START_FEN).map { frame -> frame.copy(inputs=listOf(frame.inputs[0].copy(probabilities=p))) }
        val fen="6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        assertEquals("WAITING_FOR_EVIDENCE",HistoryRecovery(maxPlies=4).recover(fen,frames).status)
    }
}
