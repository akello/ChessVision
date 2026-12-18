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

/** Opt-in replay on an isolated copy. The argument supplies one move, never a reference line. */
class WorkingHintDeviceTest {
    @Test fun oneCorrection() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("hintGame")!=null)
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val name="hint-${UUID.randomUUID()}.db"
        val source=c.getDatabasePath("chessvision.db")
        val target=c.getDatabasePath(name)
        source.copyTo(target)
        File(source.path+"-wal").takeIf { it.isFile }?.copyTo(File(target.path+"-wal"))
        val db=Room.databaseBuilder(c,GameDatabase::class.java,name).build()
        try {
            val repo=RoomGameRepository(db)
            val game=requireNotNull(repo.get(requireNotNull(args.getString("hintGame"))))
            val id=game.id
            val store=VideoAnalysisStore(db)
            val video=File(c.filesDir,"recordings/"+game.videos.single().fileName)
            val draft=GameHistory.sans(requireNotNull(db.working().summary(id)).bestSans)
            val ply=requireNotNull(args.getString("hintPly")).toInt()-1
            require(ply in 0..draft.size)
            val hint=WorkingHint(HistoryBasis.of(game),db.journal().revisionCount(id),
                draft.take(ply),requireNotNull(args.getString("hintMove")))
            for(file in args.getString("hintCache").orEmpty().split(",").filter(String::isNotBlank)) {
                require(file.matches(Regex("[a-zA-Z0-9-]+[.]bin")))
                val pass=store.start(game,video)
                assertEquals(args.getString("hintSha"),pass.sha256)
                DataInputStream(File(c.cacheDir,file).inputStream().buffered()).use { d ->
                    var n=0L
                    while(d.available()>0) {
                        val ms=d.readLong();d.readInt();d.readUTF()
                        val bytes=ByteArray(d.readInt());d.readFully(bytes)
                        store.append(pass.id,RecoveryFrame(++n,ms,ms*1000000,EvidenceCodec.decode(bytes),pass.id))
                    }
                }
                store.finish(pass.id,"WORKING_REPLAY_MEASUREMENTS",false)
            }
            val result=WorkingPostGameRecovery(c,db,hint=hint).analyze(game,{false},measureMissing=args.getString("cacheOnly")!="true")
            assertTrue(result.saved)
            assertEquals(hint.line,result.sans.take(ply+1))
            assertEquals(hint.basis,HistoryBasis.of(requireNotNull(repo.get(id))))
            assertEquals(hint.revisions,db.journal().revisionCount(id))
            val candidates=store.exportWorkingCandidates(game,video)
            assertEquals(result.sans,candidates.first().sans)
            if(draft!=result.sans) assertTrue(candidates.any { it.sans==draft })
            assertEquals("hint-${ply+1}",candidates.first().source)
            File(c.cacheDir,"hint-output.txt").writeText(result.toString())
            File(c.cacheDir,"hint-output.pgn").writeText(GameExport.workingBundle(game,candidates).text)
        } finally { db.close();c.deleteDatabase(name) }
    }
}
