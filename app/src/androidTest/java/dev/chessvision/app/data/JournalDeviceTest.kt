package dev.chessvision.app.data

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class JournalDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun frame(seq: Long,time: Long,kind: String="CONSISTENT"): FrameEvidence {
        val state=GameHistory.replay(BayesianMoveTracker.START_FEN,"e4 e5")
        return FrameEvidence(seq,time,10000+time,time*1000000,kind,state,state,
            listOf(MeasuredInput("primary","board-crop","optical-flow",.2,64,1920,1080,90,
                doubleArrayOf(0.0,0.0,1.0,1.0),FloatArray(832){it/832f})),0,"clip.mp4",time)
    }
    @Test fun versionOneMigrationPreservesGamesSelectionMovesCandidatesAndVideo() {
        val name="migration-${UUID.randomUUID()}.db"
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.chessvision.app.data.GameDatabase/1.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table=tables.getJSONObject(i)
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",table.getString("tableName")))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO games VALUES ('legacy',1,2,'ACTIVE',?, 'Nf3',3,'*')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO moves VALUES ('legacy',0,'e4',10),('legacy',1,'e5',20)")
            old.execSQL("INSERT INTO videos VALUES ('legacy','kept.mp4',5,'READY',NULL)")
            old.execSQL("INSERT INTO selection VALUES (1,'legacy')")
            old.version=1
        }
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val repo=RoomGameRepository(db);val game=repo.get("legacy")!!
            assertEquals("legacy",repo.selectedId());assertEquals(listOf("e4","e5"),game.moves.map { it.san })
            assertEquals(listOf(10L,20L),game.moves.map { it.observedAtMs })
            assertEquals("Nf3",game.provisionalSan);assertEquals("kept.mp4",game.videos.single().fileName)
            assertTrue(game.uncertainties.isEmpty());assertEquals(2,db.openHelper.writableDatabase.version)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun evidenceAndUnresolvedIntervalsSurviveProcessStyleReopen() {
        val name="journal-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        try {
            val s=SessionService(RoomGameRepository(db));s.load();s.create("e4 e5");val game=s.current!!
            val journal=RoomEvidenceJournal(db);journal.start("run",game,0,10000)
            journal.append("run",listOf(frame(1,0),frame(2,500,"NO_GEOMETRY"),frame(3,2500,"NO_GEOMETRY"),frame(4,3000)))
            assertEquals("UNRESOLVED",journal.summary(game.id).issues.single().state)
            val bytes=db.journal().frames("run").first().evidence!!
            assertArrayEquals(frame(1,0).inputs[0].probabilities,EvidenceCodec.decode(bytes)[0].probabilities,0f)
            assertEquals("clip.mp4",db.journal().frames("run").last().videoFile)
            db.close();db=open()
            val restored=RoomEvidenceJournal(db);restored.recoverInterrupted(20000)
            assertEquals(4,restored.summary(game.id).frames.toInt())
            assertEquals(2,restored.summary(game.id).issues.size)
            assertEquals("PROCESS_INTERRUPTED",db.journal().run("run")!!.endReason)
            assertArrayEquals(bytes,db.journal().frames("run").first().evidence)
            assertEquals(listOf("e4","e5"),RoomGameRepository(db).get(game.id)!!.moves.map { it.san })
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun budgetsPreserveExistingEvidenceAndRevisionIsAtomicWithHistory() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val s=SessionService(repo);s.load();s.create("e4 e5")
            val game=s.current!!
            val journal=RoomEvidenceJournal(db,gameByteLimit=4000,globalByteLimit=5000,gameFrameLimit=3)
            journal.start("run",game,0,10000)
            journal.append("run",listOf(frame(1,0),frame(2,500),frame(3,1000),frame(4,1500)))
            val rows=db.journal().frames("run")
            assertEquals(3,rows.size);assertNotNull(rows[0].evidence);assertNull(rows[1].evidence)
            assertTrue(journal.summary(game.id).limited);assertEquals(1,journal.summary(game.id).issues.size)
            val before=repo.get(game.id)!!;val revisions=db.journal().revisionCount(game.id)
            try {
                db.runInTransaction { repo.saveHistory(GameHistory.withObservation(before,GameHistory.replay(game.startFen,"d4 d5"),5),"MANUAL_REPLACE",null);error("rollback") }
                fail()
            } catch(_:IllegalStateException) { }
            assertEquals(before,repo.get(game.id));assertEquals(revisions,db.journal().revisionCount(game.id))
            s.correct("d4 d5")
            val revision=db.journal().revisions(game.id).last()
            assertEquals("MANUAL_REPLACE",revision.origin);assertEquals("e4 e5",revision.beforeMoves);assertEquals("d4 d5",revision.afterMoves)
        } finally { db.close() }
    }
}
