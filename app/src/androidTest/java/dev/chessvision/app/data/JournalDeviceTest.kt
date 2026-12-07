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
    @Test fun versionFiveMigrationKeepsGameAndAddsWorkingTranscript() {
        val name="migration5-${UUID.randomUUID()}.db"
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.chessvision.app.data.GameDatabase/5.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table=tables.getJSONObject(i);val tableName=table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                val indices=table.optJSONArray("indices") ?: org.json.JSONArray()
                for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO games VALUES ('legacy',1,2,'PAUSED',?,NULL,NULL,'*')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO moves VALUES ('legacy',0,'e4',10)")
            old.version=5
        }
        var db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            assertEquals(7,db.openHelper.writableDatabase.version)
            assertEquals(listOf("e4"),RoomGameRepository(db).get("legacy")!!.moves.map { it.san })
            assertNull(db.working().get("legacy"))
            val beam=dev.chessvision.app.recovery.SpeculativeMoveBeam(BayesianMoveTracker.START_FEN)
            val row=WorkingTranscriptRow("legacy","run",1,BayesianMoveTracker.START_FEN,"",0,20,
                "e4",1,beam.checkpoint())
            db.working().save(row)
            db.close()
            db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
            assertEquals("e4",db.working().get("legacy")!!.bestSans)
            assertArrayEquals(row.frontier,db.working().get("legacy")!!.frontier)
        } finally { db.close();context.deleteDatabase(name) }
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
            assertTrue(game.uncertainties.isEmpty());assertEquals(7,db.openHelper.writableDatabase.version)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun versionTwoMigrationPreservesRawJournalIssuesAndRevisions() {
        val name="migration2-${UUID.randomUUID()}.db"
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.chessvision.app.data.GameDatabase/2.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table=tables.getJSONObject(i);val tableName=table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                val indices=table.optJSONArray("indices") ?: org.json.JSONArray()
                for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO games VALUES ('legacy',1,2,'PAUSED',?,NULL,NULL,'*')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO moves VALUES ('legacy',0,'e4',10),('legacy',1,'e5',20)")
            old.execSQL("INSERT INTO selection VALUES (1,'legacy')")
            old.execSQL("INSERT INTO videos VALUES ('legacy','kept.mp4',5,'READY',NULL)")
            old.execSQL("INSERT INTO journal_runs VALUES ('run','legacy',1,2,3,'PAUSED_OR_REVIEWED',?,'e4 e5','codec1',3,1,0)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO journal_frames VALUES ('run',1,2,3,4,'CONSISTENT',?,'e4 e5','e4 e5',NULL,0,X'010203','kept.mp4',0,0)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO protocol_issues VALUES ('gap','legacy','run',2,3,'CONFLICT','',?,'UNRESOLVED')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO history_revisions VALUES ('rev','legacy','run',2,'TRACKER','','e4 e5',NULL,NULL,'*')")
            old.version=2
        }
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val game=RoomGameRepository(db).get("legacy")!!
            assertEquals(listOf("e4","e5"),game.moves.map { it.san });assertEquals("kept.mp4",game.videos.single().fileName)
            assertEquals(7,db.openHelper.writableDatabase.version)
            assertEquals(-1L,db.journal().run("run")!!.revisionAtStart)
            assertNull(db.journal().issues("legacy").single().startSequence)
            assertArrayEquals(byteArrayOf(1,2,3),db.journal().frame("run",1)!!.evidence)
            assertEquals("e4 e5",db.journal().revisions("legacy").single().afterMoves)
            assertEquals("UNRESOLVED",game.uncertainties.single().state)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun versionThreeMigrationPreservesRawJournalIssuesAndRevisions() {
        val name="migration3-${UUID.randomUUID()}.db"
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.chessvision.app.data.GameDatabase/3.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table=tables.getJSONObject(i);val tableName=table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                val indices=table.optJSONArray("indices") ?: org.json.JSONArray()
                for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO games VALUES ('legacy',1,2,'PAUSED',?,NULL,NULL,'*')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO moves VALUES ('legacy',0,'e4',10),('legacy',1,'e5',20)")
            old.execSQL("INSERT INTO selection VALUES (1,'legacy')")
            old.execSQL("INSERT INTO videos VALUES ('legacy','kept.mp4',5,'READY',NULL)")
            old.execSQL("INSERT INTO journal_runs VALUES ('run','legacy',1,2,3,'PAUSED_OR_REVIEWED',?,'e4 e5','codec1',3,1,0,1)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO journal_frames VALUES ('run',1,2,3,4,'CONSISTENT',?,'e4 e5','e4 e5',NULL,0,X'010203','kept.mp4',0,0)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO protocol_issues VALUES ('gap','legacy','run',2,3,'CONFLICT','',?,'UNRESOLVED',1)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO history_revisions VALUES ('rev','legacy','run',2,'TRACKER','','e4 e5',NULL,NULL,'*')")
            old.version=3
        }
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val game=RoomGameRepository(db).get("legacy")!!
            assertEquals(listOf("e4","e5"),game.moves.map { it.san });assertEquals("kept.mp4",game.videos.single().fileName)
            assertEquals(7,db.openHelper.writableDatabase.version)
            assertEquals(1L,db.journal().run("run")!!.revisionAtStart)
            assertEquals(1L,db.journal().issues("legacy").single().startSequence)
            assertArrayEquals(byteArrayOf(1,2,3),db.journal().frame("run",1)!!.evidence)
            assertEquals("e4 e5",db.journal().revisions("legacy").single().afterMoves)
            assertEquals("UNRESOLVED",game.uncertainties.single().state)
        } finally { db.close();context.deleteDatabase(name) }
    }
    @Test fun versionFourMigrationPreservesRawAndReviewedEvidence() {
        val name="migration4-${UUID.randomUUID()}.db"
        val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
        val schema=InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.chessvision.app.data.GameDatabase/4.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
            val tables=schema.getJSONArray("entities")
            for(i in 0 until tables.length()) {
                val table=tables.getJSONObject(i);val tableName=table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                val indices=table.optJSONArray("indices") ?: org.json.JSONArray()
                for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
            }
            val setup=schema.getJSONArray("setupQueries")
            for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL("INSERT INTO games VALUES ('legacy',1,2,'PAUSED',?,NULL,NULL,'*')",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO moves VALUES ('legacy',0,'e4',10),('legacy',1,'e5',20)")
            old.execSQL("INSERT INTO selection VALUES (1,'legacy')")
            old.execSQL("INSERT INTO videos VALUES ('legacy','kept.mp4',5,'READY',NULL)")
            old.execSQL("INSERT INTO journal_runs VALUES ('run','legacy',1,2,3,'PAUSED_OR_REVIEWED',?,'e4 e5','codec1',3,1,0,1)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO journal_frames VALUES ('run',1,2,3,4,'CONSISTENT',?,'e4 e5','e4 e5',NULL,0,X'010203','kept.mp4',0,0)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO protocol_issues VALUES ('gap','legacy','run',2,3,'CONFLICT','',?,'UNRESOLVED',1)",arrayOf(BayesianMoveTracker.START_FEN))
            old.execSQL("INSERT INTO history_revisions VALUES ('rev','legacy','run',2,'TRACKER','','e4 e5',NULL,NULL,'*')")
            old.execSQL("INSERT INTO review_frames VALUES ('run',1,'batch',0,'model',4,5,X'040506')")
            old.version=4
        }
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val game=RoomGameRepository(db).get("legacy")!!
            assertEquals(listOf("e4","e5"),game.moves.map { it.san });assertEquals("kept.mp4",game.videos.single().fileName)
            assertEquals(7,db.openHelper.writableDatabase.version)
            assertArrayEquals(byteArrayOf(4,5,6),db.journal().review("run",1)!!.evidence)
            assertEquals(0L,db.videoAnalysis().totalBytes())
            assertEquals(1L,db.journal().run("run")!!.revisionAtStart)
            assertEquals(1L,db.journal().issues("legacy").single().startSequence)
            assertArrayEquals(byteArrayOf(1,2,3),db.journal().frame("run",1)!!.evidence)
            assertEquals("e4 e5",db.journal().revisions("legacy").single().afterMoves)
            assertEquals("UNRESOLVED",game.uncertainties.single().state)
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
