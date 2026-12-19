package dev.chessvision.app.video

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import java.io.*
import java.util.UUID
import org.junit.Test
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Opt-in, on a database copy. Fixture records are elapsedMs, size and raw
 * VideoLiteObservations inputs. No SAN or reference FEN is read by the search. */
class DeepVideoDeviceTest {
    @Test fun independentPassAndExport() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("deepGame")!=null)
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="deep-${UUID.randomUUID()}.db"
        val source=c.getDatabasePath("chessvision.db")
        val target=c.getDatabasePath(name)
        source.copyTo(target)
        File(source.path+"-wal").takeIf { it.isFile }?.copyTo(File(target.path+"-wal"))
        val db=Room.databaseBuilder(c,GameDatabase::class.java,name).build()
        try {
            val repo=RoomGameRepository(db)
            val game=requireNotNull(repo.get(requireNotNull(args.getString("deepGame"))))
            val revisions=db.journal().revisionCount(game.id)
            val video=File(c.filesDir,"recordings/"+game.videos.single().fileName)
            val store=VideoAnalysisStore(db)
            args.getString("deepFrames")?.let { filename ->
                require(filename.matches(Regex("[a-zA-Z0-9-]+[.]bin")))
                val pass=store.start(game,video)
                assertEquals(args.getString("deepSha"),pass.sha256)
                DataInputStream(File(c.cacheDir,filename).inputStream().buffered()).use { data ->
                    var sequence=0L
                    while(data.available()>0) {
                        val ms=data.readLong()
                        val bytes=ByteArray(data.readInt().also { require(it in 8..100000) })
                        data.readFully(bytes)
                        val inputs=EvidenceCodec.decode(bytes)
                        store.append(pass.id,RecoveryFrame(++sequence,ms,ms*1000000,inputs,pass.id))
                    }
                    assertEquals(args.getString("deepCount")?.toLong(),sequence)
                }
                store.finish(pass.id,"WORKING_REPLAY_MEASUREMENTS:DEEP",false)
            }
            val result=WorkingPostGameRecovery(c,db,deep=true).analyze(game,{false})
            assertTrue(result.saved && result.independent)
            val options=store.exportWorkingCandidates(game,video)
            val first=options.first()
            assertEquals(result.sans,first.sans)
            val pgn=GameExport.workingBundle(game,options)
            assertTrue(pgn.text.contains("ChessVisionVerifiedPlies \"0\""))
            File(c.cacheDir,"deep-output.pgn").writeText(pgn.text)
            File(c.cacheDir,"deep-output.txt").writeText(result.toString())
            val correction=args.getString("deepCorrection")?.split(" ")
            if(!correction.isNullOrEmpty()) {
                val prefix=first.sans.take(requireNotNull(args.getString("deepPrefix")).toInt())
                val hint=WorkingHint(HistoryBasis.of(game),revisions,prefix,correction.first(),
                    first.reviewFen,correction.drop(1))
                val corrected=WorkingPostGameRecovery(c,db,hint=hint,deep=true).analyze(game,{false})
                assertTrue(corrected.saved)
                assertEquals(hint.line,corrected.sans.take(hint.line.size))
                File(c.cacheDir,"deep-corrected.txt").writeText(corrected.toString())
            }
            assertEquals(HistoryBasis.of(game),HistoryBasis.of(requireNotNull(repo.get(game.id))))
            assertEquals(revisions,db.journal().revisionCount(game.id))
        } finally { db.close();c.deleteDatabase(name) }
    }

    @Test fun savedMoveImages() {
        val args=InstrumentationRegistry.getArguments()
        val id=args.getString("photoGame")
        assumeTrue(id!=null)
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(c)
        try {
            val game=requireNotNull(RoomGameRepository(db).get(requireNotNull(id)))
            val clip=File(c.filesDir,"recordings/"+game.videos.single().fileName)
            val line=VideoAnalysisStore(db).exportWorkingCandidates(game,clip).first()
            val images=MovePhotos.find(c,game,line)
            File(c.cacheDir,"photo-check.txt").printWriter().use { log ->
                log.println("cachedStrict=${MovePhotos.audit(c,game,line)}")
                log.println("plies=${line.sans.size} photos=${images.keys.count { it>0 }}")
                var last=-1L
                for((ply,link) in images.toSortedMap()) {
                    check(link.ptsUs>last)
                    last=link.ptsUs
                    val image=requireNotNull(link.load(c))
                    log.println("$ply ${line.sans.getOrNull(ply-1)} ${link.ptsUs} ${link.jpeg?.file?.name ?: "MP4"}")
                    image.recycle()
                }
            }
            assertTrue(images.isNotEmpty())
        } finally { db.close() }
    }
}
