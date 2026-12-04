package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ResumeRecoveryDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun put(db: GameDatabase,run: String,moves: String,first: Long=1,time: Long=1000) {
        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,moves).fen
        val labels=HistoryRecovery.labels(fen)
        val p=FloatArray(832){if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f}
        val input=MeasuredInput("fixture","board-crop","optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        db.journal().frames((0..1).map { n -> JournalFrameRow(run,first+n,time+n*600,10000+time+n*600,time+n*600,
            "CONFLICT",BayesianMoveTracker.START_FEN,"",null,null,0,
            EvidenceCodec.encode(listOf(input,input.copy(pieceInput="full-frame"))),null,null,0) })
    }
    private fun solve(db: GameDatabase,issue: ProtocolIssueRow,run: String): RecoveryResult {
        val rows=RecoveryWindows(db).load(issue,run)!!
        return HistoryRecovery(maxPlies=4).recover(issue.anchorFen,rows.map { RecoveryFrame(it.sequence,it.elapsedMs,it.imageTimestampNs,
            EvidenceCodec.decode(it.evidence!!),it.runId) })
    }
    @Test fun processRestartPreservesOldConstraintsAndRequiresFreshFramesDespiteResetClock() {
        val name="resume-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        try {
            val repo=RoomGameRepository(db);val s=SessionService(repo);s.load();s.create();s.resume()
            val game=s.current!!;val old=s.runToken!!
            RoomEvidenceJournal(db).start(old,game,1000,10000)
            db.journal().issues(listOf(ProtocolIssueRow("gap",game.id,old,11000,null,"CONFLICT","",game.startFen,"OPEN",1)))
            put(db,old,"e4 e5")
            db.close();db=open()
            val restored=RoomEvidenceJournal(db);restored.recoverInterrupted(100) // wall clock also moved backwards
            val currentRepo=RoomGameRepository(db);val current=SessionService(currentRepo);current.load();current.resume()
            val active=current.runToken!!;restored.start(active,current.current!!,10,100)
            val issue=db.journal().pendingIssues(game.id).first()
            assertNull(RecoveryWindows(db).load(issue,active)) // old records alone cannot recover
            put(db,active,"e4 e5 Nf3",time=10)
            val result=solve(db,issue,active)
            assertEquals("UNIQUE",result.status);assertEquals(listOf("e4","e5","Nf3"),result.sans)
            val basis=HistoryBasis.of(current.current!!);val revision=db.journal().revisionCount(game.id)
            assertFalse(currentRepo.applyRecovery(db,basis,revision,issue,result,1000,active,5000)) // stale
            assertFalse(currentRepo.applyRecovery(db,basis,revision,issue,result.copy(lastRunId=old),1000,active,700))
            assertTrue(currentRepo.applyRecovery(db,basis,revision,issue,result,1000,active,700))
            assertTrue(db.journal().pendingIssues(game.id).isEmpty())
            assertEquals(listOf("e4","e5","Nf3"),currentRepo.get(game.id)!!.moves.map { it.san })
            val recorded=db.journal().revisions(game.id).last()
            assertEquals(active,recorded.runId);assertTrue(recorded.origin.contains("$old:1,$old:2,$active:1,$active:2"))
            db.close();db=open()
            assertTrue(RoomGameRepository(db).get(game.id)!!.uncertainties.isEmpty())
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun eightRunsReadEveryEarlierConstraintAndNinthRemainsBounded() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo)
            service.load();service.create();val game=service.current!!
            val runs=(1..9).map { "run-$it" }
            runs.take(8).forEachIndexed { i,run ->
                db.journal().start(JournalRunRow(run,game.id,i.toLong(),0,if(i<7) 1 else null,null,
                    game.startFen,"","fixture",revisionAtStart=0))
                if(i==0 || i==7) put(db,run,if(i==0) "d4" else "e4 e5 Nf3")
                else db.journal().frames(listOf(JournalFrameRow(run,1,1000,1000,1000,"NO_OBSERVATION",
                    game.startFen,"",null,null,-1,null,null,null,0)))
            }
            val issue=ProtocolIssueRow("gap",game.id,runs.first(),0,null,"CONFLICT","",game.startFen,"OPEN",1)
            db.journal().issues(listOf(issue))
            assertEquals(runs.take(8),RecoveryWindows(db).load(issue,runs[7])!!.map { it.runId }.distinct().toList())
            val cache=HistoryRecovery.InputCache()
            repeat(2) {
                val proof=HistoryRecovery(inputCache=cache).recover(issue.anchorFen,RecoveryWindows(db).evidence(issue,runs[7])!!)
                assertEquals("NO_PATH",proof.status) // early d4 cannot be omitted to accept the later e4 line
            }
            db.journal().start(JournalRunRow(runs[8],game.id,9,0,null,null,game.startFen,"","fixture",revisionAtStart=0))
            assertNull(RecoveryWindows(db).eligible(issue,runs[8]))
        } finally { db.close() }
    }
    @Test fun normalPauseIsExplicitAndManualDecisionBeforeSearchCannotBeUndone() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val s=SessionService(repo);s.load();s.create();s.resume()
            val old=s.runToken!!;val journal=RoomEvidenceJournal(db);journal.start(old,s.current!!,0,10000)
            put(db,old,"")
            s.pause();journal.end(old,"PAUSED_OR_REVIEWED",13000)
            s.resume();val active=s.runToken!!;journal.start(active,s.current!!,5000,20000)
            val issue=db.journal().pendingIssues(s.current!!.id).single()
            assertEquals("CAPTURE_PAUSED",issue.reason);assertEquals(old,issue.runId)
            assertNotNull(RecoveryWindows(db).eligible(issue,active))
            // This edit happens BEFORE a later search snapshots its current basis.
            s.correct("d4 d5");journal.end(active,"PAUSED_OR_REVIEWED",21000)
            s.resume();val third=s.runToken!!;journal.start(third,s.current!!,6000,22000)
            assertNull(RecoveryWindows(db).eligible(issue,third))
            assertEquals(listOf("d4","d5"),repo.get(s.current!!.id)!!.moves.map { it.san })
        } finally { db.close() }
    }
}
