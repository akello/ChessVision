package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class PauseRecoveryDeviceTest {
    @Test fun fullRecordedPauseWindowRecoversAndExportsWithinProductionBudget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val db = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, GameDatabase::class.java).build()
        try {
            val repo = RoomGameRepository(db)
            val service = SessionService(repo)
            service.load(); service.create("e4 e5 Nf3"); service.resume()
            val game = service.current!!
            val rows = DataInputStream(instrumentation.context.assets.open("recovery/pause-followup.bin")).use { input ->
                List(input.readInt()) {
                    val run = input.readUTF(); val seq = input.readLong(); val elapsed = input.readLong(); val stamp = input.readLong()
                    val bytes = ByteArray(input.readInt()); input.readFully(bytes)
                    JournalFrameRow(run,seq,elapsed,elapsed,stamp,"CONFLICT",game.snapshot().fen,game.snapshot().moves,
                        null,null,-1,bytes,null,null,0)
                }
            }
            val runs = rows.map { it.runId }.distinct()
            runs.forEachIndexed { i, id -> db.journal().start(JournalRunRow(id,game.id,0,0,
                if(i==0) 1 else null,if(i==0) "PAUSED_OR_REVIEWED" else null,game.startFen,
                game.snapshot().moves,"fixture",revisionAtStart=0)) }
            db.runInTransaction { rows.chunked(64).forEach { db.journal().frames(it) } }
            val issue = ProtocolIssueRow("recorded-pause",game.id,runs.first(),1,2,"CAPTURE_PAUSED",
                game.snapshot().moves,game.snapshot().fen,"UNRESOLVED",543)
            db.journal().issues(listOf(issue))
            service.observe(service.runToken!!,GameHistory.replay(game.startFen,"e4 e5 Nf3 Nc6 Bb5 a6 Bxc6"))
            val before = repo.get(game.id)!!
            assertEquals(3,GameExport.verifiedPrefixCount(before))
            val began = System.nanoTime()
            val result = HistoryRecovery().recover(issue.anchorFen,RecoveryWindows(db).evidence(issue,runs.last())!!)
            android.util.Log.i("ChessVision","PAUSE_RECOVERY_BENCH status=${result.status} nodes=${result.nodes} ms=${(System.nanoTime()-began)/1e6}")
            assertEquals("UNIQUE",result.status); assertEquals(6,result.horizon)
            assertEquals(listOf("Nc6","Bb5","a6","Bxc6","dxc6"),result.sans)
            val basis = HistoryBasis.of(before); val revisions = db.journal().revisionCount(game.id)
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result,9000,runs.last(),result.lastElapsedMs+3001))
            assertTrue(repo.applyRecovery(db,basis,revisions,issue,result,9000,runs.last(),result.lastElapsedMs))
            val after = repo.get(game.id)!!
            assertEquals(8,GameExport.verifiedPrefixCount(after))
            assertTrue(GameExport.create(after,ExportFormat.PGN).text.endsWith("1. e4 e5 2. Nf3 Nc6 3. Bb5 a6 4. Bxc6 dxc6 *\n"))
            assertArrayEquals(rows.last().evidence,db.journal().frame(runs.last(),629)!!.evidence)
            assertFalse(repo.applyRecovery(db,basis,revisions,issue,result,9001,runs.last(),result.lastElapsedMs))
        } finally { db.close() }
    }
}
