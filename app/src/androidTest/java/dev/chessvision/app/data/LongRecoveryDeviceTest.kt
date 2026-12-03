package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test

class LongRecoveryDeviceTest {
    @Test fun thirtyMinutesOfMissingFramesThenSixHiddenPliesRecoverAtomicallyWithinBudget() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!
            RoomEvidenceJournal(db).start(run,game,0,10000)
            val issue=ProtocolIssueRow("long-gap",game.id,run,10000,null,"NO_GEOMETRY","",game.startFen,"OPEN",1)
            db.journal().issues(listOf(issue))
            val empty=EvidenceCodec.encode(emptyList())
            fun row(seq: Long,bytes: ByteArray?): JournalFrameRow {
                val elapsed=if(seq<=7200) seq*250 else 1_800_000+(seq-7200)*600
                return JournalFrameRow(run,seq,elapsed,10000+elapsed,elapsed*1_000_000,
                    if(bytes===empty) "NO_GEOMETRY" else "CONFLICT",game.startFen,"",null,null,-1,bytes,null,null,0)
            }
            // 7,200 samples correspond to 30 min at 4 Hz; no measured tensors are invented in the gap.
            db.runInTransaction { (1L..7200).chunked(64).forEach { chunk ->
                db.journal().frames(chunk.map { row(it,empty) })
            } }
            val moves="e4 d5 exd5 Qxd5 Nc3 Qxg2"
            val labels=HistoryRecovery.labels(GameHistory.replay(game.startFen,moves).fen)
            val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
            val input=MeasuredInput("fixture","board-crop","optical-flow",.2,64,400,400,0,
                doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
            val bytes=EvidenceCodec.encode(listOf(input,input.copy(pieceInput="full-frame")))
            db.journal().frames(listOf(row(7201,bytes),row(7202,bytes)))
            val began=System.nanoTime()
            val frozen=RecoveryWindows(db).load(issue,run)!!
            // Appends after window creation must not move its endpoint while the worker reads it.
            db.journal().frames(listOf(row(7203,null)))
            val result=HistoryRecovery().recover(game.startFen,frozen.map { f -> RecoveryFrame(f.sequence,f.elapsedMs,
                f.imageTimestampNs,f.evidence?.let(EvidenceCodec::decode) ?: emptyList(),f.runId) })
            val millis=(System.nanoTime()-began)/1e6
            android.util.Log.i("ChessVision","LONG_RECOVERY_BENCH status=${result.status} nodes=${result.nodes} ms=$millis")
            assertEquals("UNIQUE",result.status);assertEquals(moves.split(" "),result.sans)
            assertEquals(6,result.horizon);assertEquals(listOf(7201L,7202L),result.frames)
            val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result.copy(horizon=4),5000000,run,result.lastElapsedMs))
            assertTrue(repo.applyRecovery(db,basis,revisions,issue,result,5000000,run,result.lastElapsedMs))
            assertEquals(moves.split(" "),repo.get(game.id)!!.moves.map { it.san })
            assertEquals("RESOLVED",db.journal().issues(game.id).single().state)
            assertTrue(db.journal().revisions(game.id).single().origin.contains("horizon=6"))
            assertArrayEquals(bytes,db.journal().frame(run,7201)!!.evidence)
            // A new search including the missing endpoint may not pretend the earlier pair is current.
            val lost=HistoryRecovery().recover(game.startFen,RecoveryWindows(db).run {
                // Reopen only this synthetic issue to exercise the normal window guard.
                db.journal().issues(listOf(issue));load(issue,run)!!
            }.map { f -> RecoveryFrame(f.sequence,f.elapsedMs,f.imageTimestampNs,
                f.evidence?.let(EvidenceCodec::decode) ?: emptyList(),f.runId) })
            assertEquals("WAITING_FOR_EVIDENCE",lost.status)
        } finally { db.close() }
    }
}
