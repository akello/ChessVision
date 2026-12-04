package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class PostGameReviewDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun frozenClosedWindowCanRepairHistoryWithoutClaimingFreshnessOrResumingCamera() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db); val service=SessionService(repo)
            service.load();service.create("e4 e5 Nf3")
            val game=service.current!!
            val rows=DataInputStream(InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/pause-followup.bin")).use { input ->
                List(input.readInt()) {
                    val run=input.readUTF();val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                    val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    JournalFrameRow(run,seq,elapsed,elapsed,stamp,"CONFLICT",game.snapshot().fen,game.snapshot().moves,
                        null,null,-1,bytes,null,null,0)
                }
            }
            val runs=rows.map { it.runId }.distinct()
            runs.forEach { id -> db.journal().start(JournalRunRow(id,game.id,0,0,9000,"PAUSED_OR_REVIEWED",game.startFen,
                game.snapshot().moves,"fixture",revisionAtStart=0)) }
            db.runInTransaction { rows.chunked(64).forEach { db.journal().frames(it) } }
            val issue=ProtocolIssueRow("gap",game.id,runs.first(),1,2,"CAPTURE_PAUSED",game.snapshot().moves,
                game.snapshot().fen,"UNRESOLVED",543)
            db.journal().issues(listOf(issue))
            val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
            assertNull(RecoveryWindows(db).evidence(issue,runs.last())) // live API still rejects closed runs
            val result=HistoryRecovery().recover(issue.anchorFen,RecoveryWindows(db,paused=true).evidence(issue,runs.last())!!)
            assertEquals("UNIQUE",result.status)
            val boundary=PausedRecoveryBoundary(runs.last(),629,9000)
            assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary.copy(sequence=628)))
            assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary.copy(endedWallMs=9001)))
            assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result.copy(status="BUDGET_EXHAUSTED"),Long.MAX_VALUE,boundary))
            // Reopening the captured run invalidates its closed boundary.
            val latest=db.journal().run(runs.last())!!
            db.journal().update(latest.copy(endedWallMs=null))
            assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary))
            db.journal().update(latest)
            try {
                db.runInTransaction {
                    db.journal().start(latest.copy(id="newer-closed-run",endedWallMs=9001))
                    assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary))
                    error("rollback newer run")
                };fail()
            } catch(_:IllegalStateException) { }
            try {
                db.runInTransaction {
                    assertTrue(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary));error("rollback")
                };fail()
            } catch(_:IllegalStateException) { }
            assertEquals(3,repo.get(game.id)!!.moves.size)
            assertEquals("UNRESOLVED",db.journal().pendingIssues(game.id).single().state)
            assertTrue(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary))
            val after=repo.get(game.id)!!
            assertEquals(SessionStatus.PAUSED,after.status);assertNull(service.runToken)
            assertEquals(8,GameExport.verifiedPrefixCount(after))
            assertTrue(db.journal().revisions(game.id).last().origin.startsWith("RECOVERY_V5_POSTGAME"))
            assertArrayEquals(rows.last().evidence,db.journal().frame(runs.last(),629)!!.evidence)
            assertFalse(repo.applyPausedRecovery(db,basis,revisions,issue,result,Long.MAX_VALUE,boundary))
        } finally { db.close() }
    }

    @Test fun manualReviewIsExplicitAtomicAuditedAndBlocksOlderAutomaticProofs() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!;val journal=RoomEvidenceJournal(db)
            journal.start(run,game,0,1000)
            val first=ProtocolIssueRow("first",game.id,run,1000,2000,"CONFLICT","",game.startFen,"UNRESOLVED",1)
            val later=first.copy(id="later",startedAtMs=3000,startSequence=2)
            db.journal().issues(listOf(first,later))
            val activeReview=ManualReview(HistoryBasis.of(game),db.journal().revisionCount(game.id),first.toDomain(),"",true)
            assertFalse(repo.applyManualReview(db,activeReview,4000))
            service.pause();journal.end(run,"PAUSED_OR_REVIEWED",4000)
            val saved=repo.get(game.id)!!
            val review=activeReview.copy(basis=HistoryBasis.of(saved))
            assertFalse(repo.applyManualReview(db,review.copy(acknowledged=false),5000))
            assertFalse(repo.applyManualReview(db,review.copy(issue=later.toDomain()),5000))
            assertFalse(repo.applyManualReview(db,review.copy(revisions=review.revisions+1),5000))
            try { repo.applyManualReview(db,review.copy(moves="e5"),5000);fail() } catch(_:Exception) { }
            try { db.runInTransaction { assertTrue(repo.applyManualReview(db,review,5000));error("rollback") };fail() }
            catch(_:IllegalStateException) { }
            assertEquals(2,db.journal().pendingIssues(game.id).size)
            assertTrue(repo.applyManualReview(db,review,5000)) // Explicitly reviewed: no moves occurred.
            assertEquals("RESOLVED_MANUAL",db.journal().issues(game.id).first { it.id==first.id }.state)
            assertEquals(listOf("later"),db.journal().pendingIssues(game.id).map { it.id })
            assertTrue(db.journal().revisions(game.id).last().origin.startsWith("MANUAL_REVIEW_V1"))
            assertFalse(blocksProtocol("RESOLVED_MANUAL"));assertTrue(blocksProtocol("unknown"))
            assertNull(RecoveryWindows(db,paused=true).eligible(later,run))
            assertFalse(repo.applyManualReview(db,review,5001))
        } finally { db.close() }
    }

    @Test fun reviewVideoUsesMeasuredOffsetAndNeverAnotherGamesClip() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!
            RoomEvidenceJournal(db).start(run,game,0,1000)
            service.video(game.id,SavedVideo("test.mp4",1000,VideoStatus.READY))
            val issue=ProtocolIssueRow("gap",game.id,run,1000,2000,"NO_GEOMETRY","",game.startFen,"UNRESOLVED",10)
            db.journal().issues(listOf(issue))
            db.journal().frames(listOf(JournalFrameRow(run,9,9000,10000,9000000,"NO_GEOMETRY",game.startFen,"",null,null,-1,
                EvidenceCodec.encode(emptyList()),"test.mp4",7250,0)))
            val linked=reviewMoments(db,repo.get(game.id)!!).single()
            assertEquals("test.mp4",linked.videoFile);assertEquals(7250L,linked.offsetMs)
            val unavailable=reviewMoments(db,game.copy(videos=emptyList())).single()
            assertNull(unavailable.videoFile);assertNull(unavailable.offsetMs)
        } finally { db.close() }
    }
}
