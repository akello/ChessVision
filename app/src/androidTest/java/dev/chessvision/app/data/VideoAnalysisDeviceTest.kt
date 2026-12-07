package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import dev.chessvision.app.video.VideoHistory
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class VideoAnalysisDeviceTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun frame(run:String,seq:Long,sans:String):RecoveryFrame {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,sans).fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        fun input(name:String)=MeasuredInput("video",name,"optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return RecoveryFrame(seq,seq*300,seq*300_000_000,listOf(input("crop"),input("rotated")),run)
    }
    @Test fun resumesCancelledLitePassButRejectsChangedSourceOrBasis() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("resume-video-",".mp4",context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create()
            val game=service.current!!.copy(videos=listOf(SavedVideo(file.name,0,VideoStatus.READY)))
            repo.save(game)
            val store=VideoAnalysisStore(db);val pass=store.start(game,file)
            val row=frame(pass.id,1,"")
            store.append(pass.id,row.copy(inputs=row.inputs.map { it.copy(source="video-lite") }))
            store.finish(pass.id,"CANCELLED",false)
            assertNull(store.resumeLite(game.copy(result="1-0"),file))
            val resumed=requireNotNull(store.resumeLite(game,file))
            assertEquals(pass.id,resumed.id);assertEquals(1L,resumed.frameCount)
            assertEquals(1,db.videoAnalysis().allForGame(game.id).size)
            assertEquals("RUNNING",db.videoAnalysis().get(pass.id)!!.state)
            store.finish(pass.id,"CANCELLED",false)
            val modified=file.lastModified();file.writeBytes(byteArrayOf(2));file.setLastModified(modified)
            assertNull(store.resumeLite(game,file))
            assertEquals("CANCELLED",db.videoAnalysis().get(pass.id)!!.state)
        } finally { db.close();file.delete() }
    }
    private fun exercise(mode:String) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("video-guard-",".mp4",context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create()
            val game=service.current!!.copy(videos=listOf(SavedVideo(file.name,0,VideoStatus.READY)));repo.save(game)
            if(mode=="original") {
                val journal=RoomEvidenceJournal(db);journal.start("original",game,0,0)
                journal.append("original",(1L..3).map { n -> val f=frame("original",n,"d4 d5")
                    FrameEvidence(n,f.elapsedMs,f.elapsedMs,f.imageTimestampNs,"CONFLICT",game.snapshot(),null,f.inputs,0) })
                journal.end("original","PAUSED_OR_REVIEWED",2000)
            }
            val store=VideoAnalysisStore(db);val pass=store.start(game,file)
            val history=VideoHistory(start) { sans,proof -> store.proof(pass.id,sans,proof) }
            val moves="e4 e5 Nf3 Nc6".split(' ');var seq=0L
            for(n in 0..4) repeat(3) {
                val f=frame(pass.id,++seq,moves.take(n).joinToString(" "));store.append(pass.id,f);history.accept(f)
                assertArrayEquals(EvidenceCodec.encode(f.inputs),VideoAnalysisStore.unpack(db.videoAnalysis().frame(pass.id,seq)!!.evidence))
            }
            history.finish();assertEquals(moves,history.sans)
            when(mode) {
                "manual" -> repo.saveHistory(GameHistory.withObservation(game,GameHistory.replay(start,"d4"),1),"MANUAL_REPLACE")
                "active" -> repo.save(game.copy(status=SessionStatus.ACTIVE))
                "source" -> file.writeBytes(byteArrayOf(2))
                "tail" -> store.append(pass.id,frame(pass.id,++seq,"e4 e5 Nf3 Nc6 Bb5").copy(inputs=emptyList()))
            }
            store.finish(pass.id,if(mode=="original") "LITE_ORIGINAL_CONFLICT" else "READY",true)
            assertEquals(mode=="ok" || mode=="original",store.apply(pass.id,file))
            if(mode=="ok" || mode=="original") {
                assertEquals(moves,repo.get(game.id)!!.moves.map { it.san })
                assertEquals(4,GameExport.verifiedPrefixCount(repo.get(game.id)!!))
                assertTrue(db.journal().revisions(game.id).single().origin.startsWith("RECOVERY_V6_VIDEO"))
                if(mode=="original") {
                    assertEquals("RESOLVED_VIDEO_INFERRED",db.journal().issues(game.id).single().state)
                    assertEquals(0,GameExport.inferredFromPly(repo.get(game.id)!!,db.journal().revisions(game.id)))
                }
                assertFalse(store.apply(pass.id,file))
            } else assertFalse(db.journal().revisions(game.id).any { it.origin.startsWith("RECOVERY_V6_VIDEO") })
        } finally { db.close();file.delete() }
    }
    @Test fun proofsAndRawVideoEvidenceApplyAtomicallyOnce()=exercise("ok")
    @Test fun manualEditRejectsOldVideoProof()=exercise("manual")
    @Test fun activeGameRejectsHistoricalApply()=exercise("active")
    @Test fun changedSourceRejectsProofEvenAtSameLength()=exercise("source")
    @Test fun completeVideoProofCanProceedDespiteCorrelatedOriginalCropAndIsMarkedInferred()=exercise("original")
    @Test fun unprovedFinalFrameCannotBeCompletedByStopping()=exercise("tail")
    @Test fun videoDraftExportsProvenMovesWithoutChangingConfirmedHistory() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File.createTempFile("video-draft-",".mp4",context.cacheDir).apply { writeBytes(byteArrayOf(1)) }
        val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val repo=RoomGameRepository(db);val service=SessionService(repo);service.load();service.create()
            val game=service.current!!.copy(videos=listOf(SavedVideo(file.name,0,VideoStatus.READY)))
            repo.save(game)
            val store=VideoAnalysisStore(db);val pass=store.start(game,file)
            val history=VideoHistory(start) { sans,proof -> store.proof(pass.id,sans,proof) }
            var seq=0L
            val moves="e4 e5 Nf3 Nc6".split(' ')
            for(n in 0..4) repeat(3) {
                val f=frame(pass.id,++seq,moves.take(n).joinToString(" "))
                store.append(pass.id,f);history.accept(f)
            }
            history.finish();store.finish(pass.id,"LITE_WAITING_FOR_EVIDENCE",false)
            val draft=store.exportDraft(game,file)
            assertEquals(moves,draft)
            val pgn=GameExport.videoDraft(game,requireNotNull(draft)).text
            assertTrue(pgn.contains("1. e4 e5 2. Nf3 Nc6"))
            assertTrue(pgn.contains("рабочий протокол"))
            assertTrue(repo.get(game.id)!!.moves.isEmpty())
            file.writeBytes(byteArrayOf(2))
            assertNull(store.exportDraft(game,file))
        } finally { db.close();file.delete() }
    }
}
