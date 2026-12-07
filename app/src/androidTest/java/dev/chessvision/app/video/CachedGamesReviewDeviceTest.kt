package dev.chessvision.app.video

import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in replay on a separate copy. No recording or history in the user's DB is changed. */
class CachedGamesReviewDeviceTest {
    @Test fun twoSavedLitePassesRecoverWithoutRunningModelsAgain() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reviewCachedGames")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="cached-review-${UUID.randomUUID()}.db"
        val original=context.getDatabasePath("chessvision.db")
        val target=context.getDatabasePath(name)
        original.copyTo(target)
        File(original.path+"-wal").takeIf { it.isFile }?.copyTo(File(target.path+"-wal"))
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        val output=File(context.filesDir,"cached-games-review.txt")
        output.writeText("")
        try {
            for((id,expected) in listOf("bf9b0cc6-fa52-4311-b48f-e1b08b2a9c0a" to 19,
                "80ba9d37-4f08-466d-94ef-ff23bf7e9901" to 42)) {
                val game=requireNotNull(RoomGameRepository(db).get(id))
                val before=game.moves.map { it.san }
                val old=requireNotNull(db.videoAnalysis().latest(id))
                val started=SystemClock.elapsedRealtime()
                val result=VideoRecovery(context,db).analyze(game,{SystemClock.elapsedRealtime()-started>120_000},VideoRecovery.Model.LITE)
                val pass=requireNotNull(db.videoAnalysis().get(result.passId))
                assertEquals(old.frameCount,pass.frameCount)
                assertEquals(expected,GameHistory.sans(pass.proposedMoves).size)
                val store=VideoAnalysisStore(db)
                val video=File(context.filesDir,"recordings/${pass.fileName}")
                val draft=requireNotNull(store.exportDraft(game,video))
                assertEquals(expected,draft.size)
                assertEquals(before,RoomGameRepository(db).get(id)!!.moves.map { it.san })
                File(context.filesDir,"cached-review-$expected.pgn").writeText(GameExport.videoDraft(game,draft).text)
                output.appendText("$id state=${pass.state} frames=${pass.frameCount} plies=$expected elapsedMs=${SystemClock.elapsedRealtime()-started}\n")
            }
        } finally { db.close();context.deleteDatabase(name) }
    }
}
