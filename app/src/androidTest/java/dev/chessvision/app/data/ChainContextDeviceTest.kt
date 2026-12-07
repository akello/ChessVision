package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ChainContextDeviceTest {
    @Test fun rawChainContextWidensWindowAcrossReopenWithoutConfirmingHistory() = exercise(false)
    @Test fun missingContextCannotBeSilentlyDroppedFromProof() = exercise(true)
    @Test fun contextFromIncompatibleHistoryCannotConstrainRecovery() = exercise(false,"incompatible")
    @Test fun duplicateSourceTimeCannotChooseAConvenientFrame() = exercise(false,"duplicate")
    @Test fun staleHistoryFrameCannotBecomeChainContext() = exercise(false,"stale")

    private fun exercise(missing: Boolean, variant: String = "normal") {
        val blocked=missing || variant!="normal"
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="context-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        try {
            val service=SessionService(RoomGameRepository(db));service.load();service.create("e4 e5")
            val game=requireNotNull(service.current)
            val journal=RoomEvidenceJournal(db);journal.start("run",game,100,10000)
            val source=GameHistory.replay(BayesianMoveTracker.START_FEN,if(variant=="incompatible") "d4" else "")
            val current=game.snapshot()
            val input=MeasuredInput("primary","board-crop","optical-flow",.2,64,480,640,0,
                doubleArrayOf(0.0,0.0,480.0,640.0,50.0,100.0,400.0,100.0,400.0,500.0,50.0,500.0),
                FloatArray(832){ .01f })
            val a=FrameEvidence(1,1000,11000,1000000,if(variant=="stale") "STALE_HISTORY" else "CONSISTENT",source,source,listOf(input),0)
            val b=FrameEvidence(2,if(variant=="duplicate") 1000 else 2000,12000,2000000,"CONSISTENT",current,current,listOf(input),0)
            val conflict=FrameEvidence(3,3000,13000,3000000,"CONFLICT",current,current,listOf(input),0,
                chainContextElapsedMs=if(missing) 999 else 1000)
            // Includes context from the same not-yet-committed writer batch.
            journal.append("run",listOf(a,b,conflict,conflict.copy(sequence=4,elapsedMs=5100,wallMs=15100,imageTimestampNs=4000000)))
            journal.end("run","PAUSED_OR_REVIEWED",16000)
            val issue=db.journal().pendingIssues(game.id).single()
            assertEquals(13000L,issue.startedAtMs)
            assertEquals(if(blocked) "CHAIN_CONTEXT_MISSING" else "CONFLICT",issue.reason)
            assertEquals(if(blocked) 3L else 1L,issue.startSequence)
            assertEquals("UNRESOLVED",issue.state)
            assertEquals(listOf("e4","e5"),RoomGameRepository(db).get(game.id)!!.moves.map { it.san })
            db.close();db=open()
            val restored=db.journal().pendingIssues(game.id).single()
            assertEquals(issue,restored)
            val rows=RecoveryWindows(db,paused=true).load(restored,"run")?.toList()
            if(blocked) assertNull(rows) else {
                assertEquals(listOf(1L,2L,3L,4L),rows!!.map { it.sequence })
                assertArrayEquals(EvidenceCodec.encode(a.inputs),rows.first().evidence)
            }
        } finally { db.close();context.deleteDatabase(name) }
    }
}
