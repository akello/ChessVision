package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class LiveRecoverySourceDeviceTest {
    @Test fun recordedLiveWindowRecoversDespiteDelayedReviewsWithoutStoppingSessionOrVideo() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val db=Room.inMemoryDatabaseBuilder(instrumentation.targetContext,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo)
            service.load();service.create("e4 e5 Nf3 Nc6 Bc4 Bc5 O-O Nf6 d3");service.resume()
            val game=service.current!!;val run=service.runToken!!
            db.journal().start(JournalRunRow(run,game.id,0,0,null,null,game.startFen,game.snapshot().moves,"fixture",revisionAtStart=0))
            val rows=DataInputStream(instrumentation.context.assets.open("recovery/autonomous-castling.bin")).use { input ->
                List(input.readInt()) {
                    input.readUTF();val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                    val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    JournalFrameRow(run,seq,elapsed,elapsed,stamp,"UNALIGNED",game.snapshot().fen,game.snapshot().moves,
                        null,null,-1,bytes,"ongoing.mp4",elapsed,0)
                }
            }
            val reviews=DataInputStream(instrumentation.context.assets.open("recovery/autonomous-castling-reviews.bin")).use { input ->
                List(input.readInt()) {
                    input.readUTF();val seq=input.readLong();val elapsed=input.readLong();input.readLong()
                    val batch=input.readUTF();val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    ReviewFrameRow(run,seq,batch,1,"fixture",elapsed,elapsed+22000,bytes)
                }
            }
            db.runInTransaction { db.journal().frames(rows);db.journal().reviews(reviews) }
            service.video(game.id,SavedVideo("ongoing.mp4",1000,VideoStatus.RECORDING))
            val issue=ProtocolIssueRow("gap",game.id,run,1,null,"UNALIGNED",game.snapshot().moves,game.snapshot().fen,"OPEN",553)
            db.journal().issues(listOf(issue))
            val schedule=LiveRecoverySources()
            val selected=schedule.next(run,issue.id,1,db.journal().lastReview(run)!!.sequence)
            assertNull(selected)
            val began=System.nanoTime()
            val result=HistoryRecovery().recover(issue.anchorFen,RecoveryWindows(db).evidence(issue,run,selected)!!)
            android.util.Log.i("ChessVision","LIVE_RAW_RECOVERY_BENCH status=${result.status} nodes=${result.nodes} ms=${(System.nanoTime()-began)/1e6}")
            assertEquals("UNIQUE",result.status);assertEquals(6,result.horizon)
            assertEquals(listOf("d6","Nc3","O-O"),result.sans)
            assertFalse(result.historical);assertTrue(result.reviewedReferences.isEmpty());assertTrue(result.rejectedReferences.isEmpty())
            val basis=HistoryBasis.of(repo.get(game.id)!!);val revisions=db.journal().revisionCount(game.id)
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result,9000,run,result.lastElapsedMs+3001))
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result.copy(status="BUDGET_EXHAUSTED"),9000,run,result.lastElapsedMs))
            assertTrue(repo.applyRecovery(db,basis,revisions,issue,result,9000,run,result.lastElapsedMs))
            val after=repo.get(game.id)!!
            assertEquals(SessionStatus.ACTIVE,after.status);assertEquals(run,service.runToken)
            assertNull(db.journal().run(run)!!.endedWallMs)
            assertEquals(VideoStatus.RECORDING,after.videos.single().status)
            assertEquals(12,GameExport.verifiedPrefixCount(after))
            assertTrue(GameExport.create(after,ExportFormat.PGN).text.endsWith("5. d3 d6 6. Nc3 O-O *\n"))
            rows.forEach { assertArrayEquals(it.evidence,db.journal().frame(run,it.sequence)!!.evidence) }
            reviews.forEach { assertArrayEquals(it.evidence,db.journal().review(run,it.sequence)!!.evidence) }
            // If raw fails, the next bounded attempt retains the historical Lite route.
            assertEquals(582L,schedule.next(run,issue.id,1,582))
        } finally { db.close() }
    }
}
