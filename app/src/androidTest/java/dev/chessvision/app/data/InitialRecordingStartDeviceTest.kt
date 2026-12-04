package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class InitialRecordingStartDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun rows(run: String): List<JournalFrameRow> = DataInputStream(
        InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/initial-acquisition.bin")).use { input ->
        List(input.readInt()) {
            val seq=input.readLong();val elapsed=input.readLong();val wall=input.readLong();val timestamp=input.readLong()
            val kind=input.readUTF();val fen=input.readUTF();val moves=input.readUTF()
            val after=if(input.readBoolean()) input.readUTF() else null
            val provisional=if(input.readBoolean()) input.readUTF() else null
            val selected=input.readInt();val dropped=input.readInt();val bytes=ByteArray(input.readInt());input.readFully(bytes)
            JournalFrameRow(run,seq,elapsed,wall,timestamp,kind,fen,moves,after,provisional,selected,bytes,"kept.mp4",seq*300,dropped)
        }
    }
    private fun issue(game: SavedGame,run: String,r: List<JournalFrameRow>) = ProtocolIssueRow("$run:2",game.id,run,
        r[1].wallMs,r[7].wallMs,"NO_OBSERVATION","",game.startFen,"UNRESOLVED",2)
    @Test fun oldRealStartupIsReclassifiedAtomicallyWithoutEditingHistoryCandidateOrEvidence() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!;val journal=RoomEvidenceJournal(db)
            journal.start(run,game,0,0);val r=rows(run);db.journal().frames(r);db.journal().issues(listOf(issue(game,run,r)))
            service.observe(run,GameHistory.replay(game.startFen,"e4 e5 Nf3").copy(provisionalSan="Nc6"))
            service.pause()
            val before=db.games().get(game.id)!!;val revisions=db.journal().revisions(game.id)
            assertEquals(0,GameExport.verifiedPrefixCount(repo.get(game.id)!!))
            try { db.runInTransaction { assertTrue(journal.reconcileInitialStart(db,game.id));error("rollback") };fail() }
            catch(_:IllegalStateException) { }
            assertEquals("UNRESOLVED",db.journal().issues(game.id).single().state)
            assertEquals(revisions,db.journal().revisions(game.id))
            assertTrue(journal.reconcileInitialStart(db,game.id));assertFalse(journal.reconcileInitialStart(db,game.id))
            assertEquals(before,db.games().get(game.id));assertEquals("PRE_START",db.journal().issues(game.id).single().state)
            assertTrue(db.journal().pendingIssues(game.id).isEmpty())
            val audit=db.journal().revisions(game.id).last()
            assertTrue(audit.origin.startsWith("INITIAL_START_V1 boundary=$run:10 witnesses=8,9,10"))
            assertEquals(audit.beforeMoves,audit.afterMoves);assertEquals("Nc6",audit.afterCandidate)
            val pgn=GameExport.create(repo.get(game.id)!!,ExportFormat.PGN).text
            assertTrue(pgn.endsWith("1. e4 e5 2. Nf3 *\n"));assertFalse(pgn.contains("Nc6"))
            r.forEach { assertArrayEquals(it.evidence,db.journal().frame(run,it.sequence)!!.evidence) }
            assertEquals("kept.mp4",db.journal().frame(run,10)!!.videoFile)
            // A later genuine loss, even at the initial board, must never be called preparation.
            db.journal().issues(listOf(issue(game,run,r).copy(id="later",startSequence=11,startedAtMs=r.last().wallMs+1000,endedAtMs=r.last().wallMs+4000)))
            assertFalse(journal.reconcileInitialStart(db,game.id));assertEquals(0,GameExport.verifiedPrefixCount(repo.get(game.id)!!))
        } finally { db.close() }
    }
    @Test fun liveAppendClassifiesStartupOnceAndPreservesLossAfterFirstAlignment() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val service=SessionService(RoomGameRepository(db));service.load();service.create();service.resume()
            val game=service.current!!;val run=service.runToken!!;val journal=RoomEvidenceJournal(db);journal.start(run,game,0,0)
            val state=game.snapshot();val r=rows(run)
            val frames=r.map { FrameEvidence(it.sequence,it.elapsedMs,it.wallMs,it.imageTimestampNs,it.kind,state,
                it.afterMoves?.let { state },EvidenceCodec.decode(it.evidence!!),it.selectedInput) }
            journal.append(run,frames.take(7));assertEquals("OPEN",db.journal().issues(game.id).single().state)
            journal.append(run,frames.drop(7));assertEquals("PRE_START",db.journal().issues(game.id).single().state)
            val end=frames.last()
            journal.append(run,listOf(end.copy(sequence=11,elapsedMs=end.elapsedMs+500,wallMs=end.wallMs+500,imageTimestampNs=end.imageTimestampNs+500000000,
                kind="NO_OBSERVATION",after=null,inputs=emptyList(),selectedInput=-1),
                end.copy(sequence=12,elapsedMs=end.elapsedMs+2600,wallMs=end.wallMs+2600,imageTimestampNs=end.imageTimestampNs+2600000000,
                    kind="NO_OBSERVATION",after=null,inputs=emptyList(),selectedInput=-1),
                end.copy(sequence=13,elapsedMs=end.elapsedMs+3100,wallMs=end.wallMs+3100,imageTimestampNs=end.imageTimestampNs+3100000000)))
            assertEquals("UNRESOLVED",db.journal().pendingIssues(game.id).single().state)
            assertEquals(11L,db.journal().pendingIssues(game.id).single().startSequence)
        } finally { db.close() }
    }
    @Test fun manualRevisionAndResumedRunAndCorruptSourcesNeverGetAnExemption() {
        for(mode in listOf("manual","resume","gap","limited","lateIssue","candidate")) {
            val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
            try {
                val service=SessionService(RoomGameRepository(db));service.load();service.create();service.resume()
                val game=service.current!!;val journal=RoomEvidenceJournal(db);var run=service.runToken!!;journal.start(run,game,0,0)
                if(mode=="resume") { service.pause();journal.end(run,"PAUSED_OR_REVIEWED",100);service.resume();run=service.runToken!!;journal.start(run,service.current!!,200,200) }
                val r=rows(run).map { if(mode=="candidate" && it.sequence==10L) it.copy(provisional="e4") else it }
                db.journal().frames(if(mode=="gap") r.filter { it.sequence!=2L } else r)
                val problem=issue(game,run,r).let { if(mode=="lateIssue") it.copy(startSequence=11) else it }
                db.journal().issues(listOf(problem))
                if(mode=="manual") service.correct("d4 d5")
                if(mode=="limited") db.journal().update(db.journal().run(run)!!.copy(limited=true))
                assertFalse(mode,journal.reconcileInitialStart(db,game.id))
                assertEquals(mode,"UNRESOLVED",db.journal().issues(game.id).first { it.id==problem.id }.state)
            } finally { db.close() }
        }
    }
}
