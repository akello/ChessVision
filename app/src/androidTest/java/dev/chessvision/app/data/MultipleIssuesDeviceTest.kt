package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.recovery.ObservedPrefix
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test

class MultipleIssuesDeviceTest {
    @Test fun retryPriorTailAtActualStallOnlyOnceAndKeepRevisionEvidence() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db)
            val game=SavedGame("tail",0,0,videos=listOf(SavedVideo("clip.mp4",0,VideoStatus.READY)))
            repo.save(game)
            val dao=db.journal()
            dao.start(JournalRunRow("r",game.id,0,50000,45000,"PAUSED_OR_REVIEWED",game.startFen,"","test",
                frameCount=45,revisionAtStart=dao.revisionCount(game.id)))
            dao.frames((1L..45).map { i -> JournalFrameRow("r",i,50000+i*1000,i*1000,i*1000000000,
                "CONSISTENT",game.startFen,"",null,null,0,null,"clip.mp4",i*1000,0) })
            repo.saveHistory(game.copy(moves=listOf(SavedMove("e4",2000))),"RECOVERY_OBSERVED_V3 issue=r:1","r")
            dao.issues(listOf(ProtocolIssueRow("r:review-tail:2",game.id,"r",3000,45000,
                "REVIEW_TAIL","e4",GameHistory.replay(game.startFen,"e4").fen,"UNRESOLVED",3)))
            fun capture()=PausedPrefixAudit.capture(db,requireNotNull(repo.get(game.id)))
            val retry=requireNotNull(capture())
            val plan=requireNotNull(PrefixMedia.plan(retry,dao,3,null,71000))
            assertEquals(13000L,plan.fromMs)
            assertEquals(41000L,plan.throughMs)
            val proof=ObservedPrefix.Proof(listOf(ObservedPrefix.Step("e5",22,23,deferredAtMs=21000)),
                reply=ObservedPrefix.Step("Nf3",24,25))
            assertTrue(retry.apply(db,proof,46000))
            val origin=dao.revisions(game.id).last().origin
            assertTrue(origin.startsWith("RECOVERY_OBSERVED_V4 "))
            assertTrue(origin.contains("deferredMs=21000-e5"))
            assertNull(capture())
            assertFalse(retry.apply(db,proof,47000))
        } finally { db.close() }
    }

    @Test fun snapshotAndPartialProofProtectLaterIssuesAndStoredMoves() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db)
            val game=SavedGame("sample",0,0,moves=listOf("e4","e5","Nf3","Nc6").map { SavedMove(it,0) })
            repo.save(game)
            val dao=db.journal()
            dao.start(JournalRunRow("r",game.id,0,0,14000,"PAUSED_OR_REVIEWED",game.startFen,"","test",
                frameCount=14,revisionAtStart=dao.revisionCount(game.id)))
            dao.frames((1L..14).map { i -> JournalFrameRow("r",i,i*1000,i*1000,i*1000000000,
                "CONSISTENT",game.startFen,"",null,null,0,null,null,null,0) })
            fun issue(n:Long,anchor:String,reason:String)=ProtocolIssueRow("r:$n",game.id,"r",n*1000,14000,
                reason,anchor,GameHistory.replay(game.startFen,anchor).fen,"UNRESOLVED",n-1)
            val first=issue(2,"","CONFLICT")
            val second=issue(4,"e4","FRAME_GAP")
            val later=issue(7,"e4 e5 Nf3","CONFLICT")
            dao.issues(listOf(first,second))
            fun capture()=PausedPrefixAudit.capture(db,requireNotNull(repo.get(game.id)))
            val old=requireNotNull(capture())
            dao.issues(listOf(later))
            val proof=ObservedPrefix.Proof(listOf(ObservedPrefix.Step("e4",1,2),ObservedPrefix.Step("e5",3,4)),
                reply=ObservedPrefix.Step("Nf3",5,6))
            assertFalse(old.apply(db,proof,15000))
            val audit=requireNotNull(capture())
            assertFalse(audit.apply(db,proof.copy(reply=ObservedPrefix.Step("Nc3",5,6)),15000))
            assertTrue(audit.apply(db,proof,15000))
            val updated=requireNotNull(repo.get(game.id))
            assertEquals(game.moves,updated.moves)
            assertEquals(2,GameExport.verifiedPrefixCount(updated))
            assertTrue(dao.pendingIssues(game.id).contains(later))
            assertEquals(2,dao.pendingIssues(game.id).size)
            assertFalse(audit.apply(db,proof,15000))
        } finally { db.close() }
    }
}
