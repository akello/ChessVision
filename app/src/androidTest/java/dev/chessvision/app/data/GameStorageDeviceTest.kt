package dev.chessvision.app.data

import androidx.room.Room
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.session.*
import dev.chessvision.app.storage.*
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class GameStorageDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun game(id:String=UUID.randomUUID().toString())=SavedGame(id,1,1,videos=listOf(
        SavedVideo("storage-test-${UUID.randomUUID()}.mp4",1,VideoStatus.READY)))
    @Test fun mediaDeletionKeepsWorkingReplayAndAllDeletionCascades() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        val g=game();val other=game();val repo=RoomGameRepository(db)
        val video=File(context.filesDir,"recordings/${g.videos.single().fileName}")
        val images=File(context.filesDir,"frame-archives/${g.id}")
        val otherVideo=File(context.filesDir,"recordings/${other.videos.single().fileName}")
        try {
            repo.save(g);repo.save(other);repo.select(g.id)
            video.parentFile!!.mkdirs();video.writeBytes(ByteArray(4096));otherVideo.writeBytes(ByteArray(32))
            images.mkdirs();File(images,"test.jpg").writeBytes(ByteArray(512))
            val store=VideoAnalysisStore(db);val pass=store.start(g,video)
            db.videoAnalysis().update(pass.copy(state="WORKING_REPLAY_DONE",proposedMoves="e4 e5 Nf3"))
            val manager=GameStorage(context,db)
            val size=manager.snapshot().games.single { it.id==g.id }
            assertEquals(4096L,size.video);assertEquals(512L,size.images)
            manager.delete(g.id,DeleteMode.MEDIA)
            val preserved=requireNotNull(repo.get(g.id))
            assertEquals(g.moves,preserved.moves);assertEquals(VideoStatus.DELETED,preserved.videos.single().status)
            assertFalse(video.exists());assertFalse(images.exists());assertTrue(otherVideo.exists())
            val variants=store.exportWorkingCandidates(preserved,video)
            assertEquals(listOf("e4","e5","Nf3"),variants.first().sans)
            assertEquals("replay",variants.first().source)
            assertTrue(GameExport.workingBundle(preserved,variants).text.contains("Nf3"))
            // Repeating media deletion must retain the frozen variants.
            manager.delete(g.id,DeleteMode.MEDIA)
            assertEquals(variants,store.exportWorkingCandidates(requireNotNull(repo.get(g.id)),video))
            manager.delete(g.id,DeleteMode.ALL)
            assertNull(repo.get(g.id));assertNull(repo.selectedId());assertNull(db.storage().variants(g.id))
            assertTrue(db.videoAnalysis().allForGame(g.id).isEmpty());assertNotNull(repo.get(other.id));assertTrue(otherVideo.exists())
        } finally { db.close();video.delete();images.deleteRecursively();otherVideo.delete() }
    }
    @Test fun interruptedFilesystemCleanupCanBeRetried() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build();val g=game()
        val video=File(context.filesDir,"recordings/${g.videos.single().fileName}")
        try {
            RoomGameRepository(db).save(g);video.parentFile!!.mkdirs();video.writeBytes(ByteArray(5))
            db.storage().pending(StorageDeletionRow(g.id,"ALL",JSONArray(listOf("recordings/${video.name}")).toString()))
            GameStorage(context,db).finishPendingDeletes()
            assertFalse(video.exists());assertNull(RoomGameRepository(db).get(g.id));assertTrue(db.storage().pending().isEmpty())
        } finally { db.close();video.delete() }
    }
    @Test fun activeGameAndSharedMediaAreProtected() {
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build();val g=game()
        try {
            val repo=RoomGameRepository(db);repo.save(g.copy(status=SessionStatus.ACTIVE))
            assertTrue(runCatching { GameStorage(context,db).delete(g.id,DeleteMode.ALL) }.isFailure)
            repo.save(g);repo.save(g.copy(id=UUID.randomUUID().toString()))
            assertTrue(runCatching { GameStorage(context,db).delete(g.id,DeleteMode.MEDIA) }.isFailure)
            assertNotNull(repo.get(g.id));assertTrue(db.storage().pending().isEmpty())
        } finally { db.close() }
    }
    @Test fun migrationSixToSevenPreservesParty() {
        val name="storage-migration-${UUID.randomUUID()}.db"
        try {
            val path=context.getDatabasePath(name);path.parentFile!!.mkdirs()
            val schema=InstrumentationRegistry.getInstrumentation().context.assets
                .open("dev.chessvision.app.data.GameDatabase/6.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
            SQLiteDatabase.openOrCreateDatabase(path,null).use { old ->
                val tables=schema.getJSONArray("entities")
                for(i in 0 until tables.length()) {
                    val table=tables.getJSONObject(i);val tableName=table.getString("tableName")
                    old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}",tableName))
                    val indices=table.optJSONArray("indices") ?: JSONArray()
                    for(j in 0 until indices.length()) old.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}",tableName))
                }
                val setup=schema.getJSONArray("setupQueries")
                for(i in 0 until setup.length()) old.execSQL(setup.getString(i))
                old.execSQL("INSERT INTO games VALUES ('test',1,1,'PAUSED',?,NULL,NULL,'*')",arrayOf(dev.chessvision.app.game.BayesianMoveTracker.START_FEN))
                old.version=6
            }
            val migrated=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
            try {
                assertEquals(7,migrated.openHelper.writableDatabase.version)
                assertNotNull(RoomGameRepository(migrated).get("test"));assertTrue(migrated.storage().pending().isEmpty())
            } finally { migrated.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun launcherHasReadableNameAndAdaptiveIcon() {
        val info=context.packageManager.getActivityInfo(android.content.ComponentName(context,dev.chessvision.app.MainActivity::class.java),0)
        assertEquals("ChessVision",info.loadLabel(context.packageManager).toString())
        // OEM launchers may rasterize/theme PackageManager.loadIcon. Verify the
        // actual packaged adaptive resource as well as a resolvable launcher icon.
        assertNotNull(info.loadIcon(context.packageManager))
        val drawable=context.resources.getXml(info.iconResource).use { xml ->
            android.graphics.drawable.Drawable.createFromXml(context.resources,xml,context.theme)
        }
        assertTrue(drawable is android.graphics.drawable.AdaptiveIconDrawable)
        val image=android.graphics.Bitmap.createBitmap(432,432,android.graphics.Bitmap.Config.ARGB_8888)
        drawable.setBounds(0,0,432,432);drawable.draw(android.graphics.Canvas(image))
        File(context.cacheDir,"chessvision-icon-preview.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        image.recycle()
    }
}
