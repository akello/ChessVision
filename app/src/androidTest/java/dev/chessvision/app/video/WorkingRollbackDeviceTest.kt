package dev.chessvision.app.video

import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.session.*
import java.io.*
import java.util.UUID
import java.util.zip.GZIPInputStream
import org.junit.Test
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Uses production replay/store/export against an isolated DB copy. */
class WorkingRollbackDeviceTest {
    @Test fun cachedOriginalAndAdditionalMeasurementsRebuildAndExport75Plies() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("reviewRollback")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val publish=args.getString("publishWorkingReplay")=="true"
        val output=args.getString("outputPrefix","automatic-75")
        require(output.matches(Regex("[a-zA-Z0-9-]+")))
        val name="rollback-${UUID.randomUUID()}.db"
        val original=context.getDatabasePath("chessvision.db");val target=context.getDatabasePath(name)
        if(!publish) {
            original.copyTo(target);File(original.path+"-wal").takeIf { it.isFile }?.copyTo(File(target.path+"-wal"))
        }
        val db=if(publish) GameDatabase.open(context) else Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val repository=RoomGameRepository(db)
            var game=requireNotNull(repository.get(args.getString("replayGameId","041e3a23-40fb-4e6a-ac5c-44401334009c")))
            // Optional caller-supplied result, never inferred from recognition.
            InstrumentationRegistry.getArguments().getString("reportedResult")?.let { result ->
                require(result in setOf("1-0","0-1","1/2-1/2","*"))
                game=game.copy(result=result)
                repository.save(game)
            }
            val before=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
            val store=VideoAnalysisStore(db)
            val video=File(context.filesDir,"recordings/${game.videos.single().fileName}")
            val imported=store.start(game,video)
            val measured=args.getString("measuredAsset")?.let { asset ->
                assertEquals(args.getString("measuredVideoSha256"),imported.sha256)
                InstrumentationRegistry.getInstrumentation().context.assets.open(asset)
            } ?: File(context.filesDir,"repair-tail-lite.bin").inputStream().buffered()
            DataInputStream(measured).use { input ->
                assertEquals(1,input.readInt())
                while(true) {
                    val seq=try { input.readLong() } catch(end:EOFException) { break }
                    val elapsed=input.readLong();val timestamp=input.readLong();val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    store.append(imported.id,RecoveryFrame(seq,elapsed,timestamp,EvidenceCodec.decode(bytes),imported.id))
                }
            }
            store.finish(imported.id,"WORKING_REPLAY_MEASUREMENTS",false)
            val started=SystemClock.elapsedRealtime()
            val result=WorkingPostGameRecovery(context,db).analyze(game,{SystemClock.elapsedRealtime()-started>600_000},measureMissing=false) { pts,plies ->
                File(context.filesDir,"$output-progress.txt").writeText("ptsMs=$pts plies=$plies elapsedMs=${SystemClock.elapsedRealtime()-started}\n")
            }
            // Expected moves are read only after the app has computed its result.
            val expected=InstrumentationRegistry.getInstrumentation().context.assets.open(args.getString("referenceAsset","rollback/latest-expected.san"))
                .bufferedReader().use { it.readText().trim().split(" ") }
            assertTrue(result.saved);assertEquals(0,result.measured);assertEquals(expected,result.sans)
            assertEquals(before,HistoryBasis.of(requireNotNull(RoomGameRepository(db).get(game.id))))
            assertEquals(revisions,db.journal().revisionCount(game.id))
            val candidates=store.exportWorkingCandidates(game,video)
            assertEquals("replay",candidates.first().source);assertEquals(expected,candidates.first().sans)
            val payload=GameExport.workingBundle(game,listOf(candidates.first()))
            assertTrue(payload.text,payload.text.contains(expected.last()))
            assertTrue(payload.text,payload.text.contains("[Result \"${game.result}\"]"))
            File(context.filesDir,"$output-working.pgn").writeText(payload.text)
            File(context.filesDir,"$output-review.txt").writeText("plies=${result.sans.size} rollbacks=${result.rollbacks} measured=${result.measured} elapsedMs=${SystemClock.elapsedRealtime()-started}\n")
        } finally { db.close();if(!publish) context.deleteDatabase(name) }
    }
}
