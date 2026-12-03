package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class GameDatabaseDeviceTest {
    @Test fun realDatabaseReopensWithoutPromotingCandidateAndRecoversInterruptedRun() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="session-test-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        try {
            val repo=RoomGameRepository(db)
            val s=SessionService(repo);s.load();s.create("e4 e5 Nf3");s.resume()
            val id=s.current!!.id
            s.observe(s.runToken!!,s.current!!.snapshot().copy(provisionalSan="Nc6"))
            s.video(id,SavedVideo("interrupted.mp4",123,VideoStatus.RECORDING))
            s.video(id,SavedVideo("saved.mp4",100,VideoStatus.READY))
            val before=s.current!!
            db.close();db=open()
            val restored=SessionService(RoomGameRepository(db));restored.load()
            assertEquals(id,restored.current!!.id)
            assertEquals(SessionStatus.PAUSED,restored.current!!.status)
            assertEquals(before.moves,restored.current!!.moves)
            assertEquals(before.snapshot(),restored.current!!.snapshot())
            assertNull(restored.runToken)
            assertEquals(VideoStatus.INTERRUPTED,restored.current!!.videos.first { it.fileName=="interrupted.mp4" }.status)
            assertEquals(VideoStatus.READY,restored.current!!.videos.first { it.fileName=="saved.mp4" }.status)
            restored.correct("d4 d5")
            assertNull(restored.current!!.provisionalSan)
            restored.finish("1/2-1/2")
            db.close();db=open()
            val finished=SessionService(RoomGameRepository(db));finished.load()
            assertEquals(SessionStatus.FINISHED,finished.current!!.status)
            assertEquals("1/2-1/2",finished.current!!.result)
            assertEquals(listOf("d4","d5"),finished.current!!.moves.map { it.san })
            assertEquals(2,finished.current!!.videos.size)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun editedHistoryAndExportSurviveReopenWithVideoLinks() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="edit-test-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        try {
            val service=SessionService(RoomGameRepository(db));service.load();service.create("e4 e5 Nf3 Nc6 Bb5 a6")
            service.video(service.current!!.id,SavedVideo("retained.mp4",10,VideoStatus.READY))
            service.finish("1-0")
            service.applyEdit(HistoryEditing.preview(service.current!!,0,"d4"),true)
            val before=service.current!!
            val pgn=GameExport.create(before,ExportFormat.PGN).text
            db.close();db=open()
            val restored=SessionService(RoomGameRepository(db));restored.load()
            assertEquals(listOf("d4","e5","Nf3","Nc6"),restored.current!!.moves.map { it.san })
            assertEquals("*",restored.current!!.result)
            assertEquals(SessionStatus.PAUSED,restored.current!!.status)
            assertEquals(before.videos,restored.current!!.videos)
            assertEquals(pgn,GameExport.create(restored.current!!,ExportFormat.PGN).text)
            assertEquals(before.snapshot().fen+"\n",GameExport.create(restored.current!!,ExportFormat.FEN).text)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun transactionRollbackAndInvalidEditPreserveCompleteHistory() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create("e4 e5")
            val original=service.current!!
            try { db.runInTransaction { db.games().clearMoves(original.id);throw IllegalStateException("interrupt") };fail() } catch(_:IllegalStateException) { }
            assertEquals(original,repo.get(original.id))
            try { repo.save(original.copy(moves=listOf(SavedMove("e5",1))));fail() } catch(_:Exception) { }
            assertEquals(original,repo.get(original.id))
            service.create("d4 d5");val second=service.current!!.id
            service.open(original.id);assertEquals(2,repo.all().size)
            assertEquals(original.id,repo.selectedId());assertNotEquals(second,repo.selectedId())
        } finally { db.close() }
    }
}
