package dev.chessvision.app.data

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.recovery.RecoveryResult
import dev.chessvision.app.session.*
import dev.chessvision.app.video.OriginalVideoAudit
import dev.chessvision.app.video.VideoHistory
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class ArchiveRecoveryDeviceTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun frame(run:String,n:Long,elapsed:Long,timestamp:Long,san:String):RecoveryFrame {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,san).fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        fun input(name:String)=MeasuredInput("archive",name,"optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return RecoveryFrame(n,elapsed,timestamp,listOf(input("board-crop"),input("compact-crop-0")),run)
    }
    private fun exercise(mode:String) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val gameId=UUID.randomUUID().toString();val token=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        val repo=RoomGameRepository(db)
        val firstIndex=when(mode) { "window" -> 2; "late" -> 1; else -> 0 }
        val prefix=if(mode=="window") listOf("e4") else emptyList()
        val anchorFen=GameHistory.replay(start,prefix.joinToString(" ")).fen
        val game=GameHistory.withObservation(SavedGame(gameId,1,1,status=SessionStatus.ACTIVE,
            videos=listOf(SavedVideo(clip,1,VideoStatus.RECORDING))),
            GameHistory.replay(start,prefix.joinToString(" ")),1)
        repo.save(game)
        val archive=FrameArchive(context,gameId,clip)
        val bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
        val base=SystemClock.elapsedRealtimeNanos()
        val run="archive:$gameId:$clip:$firstIndex"
        var proof:RecoveryResult?=null
        val history=VideoHistory(anchorFen) { _,p -> proof=p }
        try {
            val expected="e4 e5 Nf3 Nc6".split(' ')
            val samples=if(mode=="late") 18 else 15
            repeat(samples) { i ->
                val elapsed=i*300L;val timestamp=base+i*300_000_000L
                bitmap.eraseColor(if(i%2==0) 0xff202020.toInt() else 0xffe0e0e0.toInt())
                archive.offer(bitmap,elapsed,timestamp,0)
                if(i>=firstIndex) history.accept(frame(run,(i-firstIndex+1).toLong(),elapsed,timestamp,
                    (prefix+expected.drop(prefix.size).take((i-firstIndex)/3)).joinToString(" ")))
                Thread.sleep(80)
            }
            history.finish();archive.close()
            val deadline=SystemClock.elapsedRealtime()+5_000
            var scan=FrameArchive.scan(context,gameId,clip)
            while(scan.rows.size<samples && SystemClock.elapsedRealtime()<deadline) { Thread.sleep(50);scan=FrameArchive.scan(context,gameId,clip) }
            assertEquals(samples,scan.rows.size)
            assertEquals("status=${history.status}",expected.drop(prefix.size),history.sans)
            val unique=requireNotNull(proof)
            val endpoint=scan.rows.last()
            val dao=db.journal()
            dao.start(JournalRunRow(token,gameId,1,1,null,null,start,"","test",frameCount=2))
            val raw=EvidenceCodec.encode(emptyList())
            val f1=JournalFrameRow(token,1,10,10,base+if(mode=="window") 550_000_000L else 0L,"NO_OBSERVATION",anchorFen,
                prefix.joinToString(" "),null,null,-1,raw,clip,250,0)
            val f2=f1.copy(sequence=2,elapsedMs=20,wallMs=20,
                imageTimestampNs=base+samples*300_000_000L,videoOffsetMs=samples*300L)
            dao.frames(listOf(f1,f2))
            val issue=ProtocolIssueRow("$token:1",gameId,token,10,null,"NO_OBSERVATION",
                prefix.joinToString(" "),anchorFen,"UNRESOLVED",1)
            dao.issues(listOf(issue))
            val basis=HistoryBasis.of(requireNotNull(repo.get(gameId)))
            val revisions=dao.revisionCount(gameId)
            val claim=ArchiveRecoveryClaim(clip,run,prefix+history.sans,unique,samples-firstIndex,firstIndex,endpoint,2,
                OriginalVideoAudit.Audit(true,"CONSISTENT"))
            if(mode=="manual") repo.saveHistory(GameHistory.withObservation(requireNotNull(repo.get(gameId)),
                GameHistory.replay(start,"d4"),100),"MANUAL_REPLACE")
            if(mode=="source") endpoint.file.delete()
            if(mode=="thinned") File(endpoint.file.parentFile,"frames.tsv").appendText("EVICT\t${scan.rows.first().sequence}\n")
            val now=if(mode=="stale") requireNotNull(endpoint.captureElapsedMs)+31_000 else SystemClock.elapsedRealtime()
            val candidate=if(mode=="audit") claim.copy(audit=OriginalVideoAudit.Audit(false,"ORIGINAL_CONFLICT")) else claim
            val applied=repo.applyArchiveRecovery(db,context,basis,revisions,issue,token,candidate,now,200)
            assertEquals(mode in setOf("ok","window"),applied)
            if(mode in setOf("ok","window")) {
                assertEquals(expected,repo.get(gameId)!!.moves.map { it.san })
                assertEquals(4,GameExport.verifiedPrefixCount(repo.get(gameId)!!))
                assertTrue(dao.revisions(gameId).last().origin.startsWith("RECOVERY_V7_ARCHIVE"))
                assertEquals("RESOLVED",dao.issues(gameId).first { it.id==issue.id }.state)
                assertTrue(dao.pendingIssues(gameId).any { it.reason=="REVIEW_TAIL" })
                assertFalse(repo.applyArchiveRecovery(db,context,basis,revisions,issue,token,claim,now,200))
            } else assertFalse(dao.revisions(gameId).any { it.origin.startsWith("RECOVERY_V7_ARCHIVE") })
        } finally {
            bitmap.recycle();archive.close();db.close()
            File(context.filesDir,"frame-archives/$gameId/${clip.removeSuffix(".mp4")}").deleteRecursively()
        }
    }
    @Test fun uniqueFreshArchiveProofAppliesOnce()=exercise("ok")
    @Test fun uniqueProofFromIssueWindowKeepsConfirmedPrefix()=exercise("window")
    @Test fun laterWindowCannotHideEarlierCapturedImage()=exercise("late")
    @Test fun manualRevisionRejectsOldProof()=exercise("manual")
    @Test fun missingJpegRejectsProof()=exercise("source")
    @Test fun staleEndpointRejectsProof()=exercise("stale")
    @Test fun originalConflictRejectsProof()=exercise("audit")
    @Test fun thinningInvalidatesOldIndexBasedProof()=exercise("thinned")
}
