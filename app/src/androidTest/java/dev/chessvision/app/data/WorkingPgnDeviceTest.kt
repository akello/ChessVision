package dev.chessvision.app.data

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.export.ExportFiles
import dev.chessvision.app.session.ExportFormat
import dev.chessvision.app.session.GameExport
import dev.chessvision.app.session.ExportPayload
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in read-only check against an existing recording. Never clears app data. */
class WorkingPgnDeviceTest {
    @Test fun exportExistingRecordingWithoutChangingConfirmedHistory() {
        val args=InstrumentationRegistry.getArguments()
        val id=args.getString("workingExportGame")
        assumeTrue(!id.isNullOrBlank())
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        try {
            val game=requireNotNull(RoomGameRepository(db).get(id!!))
            val confirmed=game.moves.map { it.san }
            val revisions=db.journal().revisionCount(id)
            val store=VideoAnalysisStore(db,File(context.filesDir,"working-export-cache"))
            val inferred=GameExport.inferredFromPly(game,db.journal().revisions(id))
            val candidates=game.videos.filter { it.status==dev.chessvision.app.session.VideoStatus.READY }
                .flatMap { clip -> store.exportWorkingCandidates(game,File(context.filesDir,"recordings/${clip.fileName}")) }
            val payload=GameExport.workingBundle(game,candidates,inferredFromPly=inferred)
            assertTrue(payload.name.endsWith("-working.pgn"))
            assertTrue(payload.text.contains("[ChessVisionVerifiedPlies"))
            assertTrue(candidates.all { it.sans.take(confirmed.size)==confirmed })
            assertEquals(confirmed,RoomGameRepository(db).get(id)!!.moves.map { it.san })
            assertEquals(revisions,db.journal().revisionCount(id))
            val done=CountDownLatch(1)
            val exported=AtomicReference<Result<Pair<ExportPayload,File>>>()
            ExportFiles.prepare(context,game,ExportFormat.WORKING_PGN) { result ->
                exported.set(result);done.countDown()
            }
            assertTrue("Export callback timed out",done.await(120,TimeUnit.SECONDS))
            val (actual,file)=requireNotNull(exported.get()).getOrThrow()
            try {
                assertEquals(payload.text,actual.text)
                assertTrue(actual.name.endsWith("-working.pgn"))
                assertEquals(actual.text,file.readText())
            } finally { file.delete() }
            if(inferred!=null) {
                val ordinary=AtomicReference<Result<Pair<ExportPayload,File>>>()
                val ordinaryDone=CountDownLatch(1)
                ExportFiles.prepare(context,game,ExportFormat.PGN) { result ->
                    ordinary.set(result);ordinaryDone.countDown()
                }
                assertTrue(ordinaryDone.await(120,TimeUnit.SECONDS))
                val (pgn,pgnFile)=requireNotNull(ordinary.get()).getOrThrow()
                try {
                    assertTrue(pgn.text.contains("[ChessVisionVideoInferredFromPly \"${inferred+1}\"]"))
                    assertTrue(pgn.text.contains(game.moves.last().san))
                } finally { pgnFile.delete() }
            }
            Log.i("ChessVision","WORKING_EXPORT game=$id candidates=${candidates.map { "${it.source}:${it.sans.size}:${it.checkpointPlies}" }}")
        } finally { db.close() }
    }
}
