package dev.chessvision.app.video

import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.session.GameHistory
import java.io.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Opt-in, no reference moves, no modification of the saved game. */
class ArchiveLiteDeviceTest {
    @Test fun replay() {
        val id=InstrumentationRegistry.getArguments().getString("delayedGame")
        assumeTrue(id!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        try {
            val repo=RoomGameRepository(db)
            val game=requireNotNull(repo.get(requireNotNull(id)))
            val clip=game.videos.single().fileName
            val rows=FrameArchive.scan(context,id,clip).rows
            check(rows.isNotEmpty())
            val anchor=FrameArchive.anchor(context,id,clip)
            WorkingArchiveLite(context,game.startFen).use { reader ->
                File(context.cacheDir,"extra-lite.tsv").printWriter().use { log ->
                    DataOutputStream(File(context.cacheDir,"extra-lite.bin").outputStream().buffered()).use { data ->
                        var seen=0
                        for(group in rows.chunked(64)) {
                            val choice=reader.advance(group,anchor,limit=group.size) { ms,p ->
                                seen++
                                data.writeLong(ms)
                                p.forEach(data::writeFloat)
                            } ?: continue
                            GameHistory.replay(choice.fen,choice.sans.joinToString(" "))
                            log.println("$seen\t${group.last().elapsedMs}\t${choice.fen}\t${choice.sans.joinToString(" ")}")
                            log.flush()
                        }
                        check(seen>=3)
                    }
                }
            }
            check(game==repo.get(id))
        } finally { db.close() }
    }
}
