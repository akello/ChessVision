package dev.chessvision.app.video

import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.recovery.*
import org.junit.Assert.*
import org.junit.Test

class DeepMeasurementsTest {
    private val input=MeasuredInput("video-lite","lite-full","model-anchor",.1,49,640,640,0,
        doubleArrayOf(0.0,0.0,640.0,640.0,10.0,10.0,620.0,10.0,620.0,620.0,10.0,620.0),
        FloatArray(832) { if(it%13==0) 1f else 0f })
    private val crop=input.copy(pieceInput="lite-crop")
    private fun pack(vararg inputs:MeasuredInput)=VideoAnalysisStore.pack(EvidenceCodec.encode(inputs.toList()))
    private val rows=List(3) { VideoFrameRow("old",it+1L,it*2_010_000L,pack(input,crop)) }
    private val old=VideoAnalysisRow("old","game","clip","hash",100,20,30,"fen","e4",null,
        "*",false,1,"run:time:300:false","WORKING_REPLAY_DONE:CHANGED:MATCH:DEEP",
        3,rows.sumOf { it.evidence.size.toLong() },rows.last().ptsUs,proposedMoves="invalid old line")
    private val fresh=old.copy(id="new",revisions=2,basisMoves="e4 e5",state="RUNNING")
    private val append=HistoryRevisionRow("id","game","run",32,"RECOVERY_OBSERVED_V3 issue=x",
        "e4","e4 e5",null,null,"*")
    private fun read(data:List<VideoFrameRow> = rows,duration:Long=5000,hash:String=ReviewedBatch.MODEL_HASH) =
        DeepMeasurements.read(old,duration,hash,{ n -> data.filter { it.sequence>=n }.take(2) },{})

    @Test fun acceptsOneAutomaticAppendAndReadsAllPagesWithoutUsingOldMoves() {
        assertTrue(DeepMeasurements.eligible(old,fresh,append))
        assertTrue(DeepMeasurements.eligible(old,old.copy(id="new"),null))
        assertEquals(listOf(0L,2010L,4020L),read()!!.map { it.elapsedMs })
        assertFalse(DeepMeasurements.eligible(old,fresh,null))
        assertFalse(DeepMeasurements.eligible(old,fresh,append.copy(origin="MANUAL_REVIEW_V1")))
        for(bad in listOf(old.copy(state="RUNNING"),old.copy(state="WORKING_REPLAY_DONE:CHANGED:MATCH"),
            old.copy(state="CANCELLED:DEEP"),old.copy(error="VIDEO_EVIDENCE_LIMIT"),
            old.copy(frameCount=0),old.copy(journalBoundary="x"),old.copy(sha256="x")))
            assertFalse(DeepMeasurements.eligible(bad,fresh,append))
    }

    @Test fun rejectsPartialMixedOrCorruptSeries() {
        assertNull(read(hash="other model"))
        assertNull(read(duration=7000))
        assertNull(read(rows.dropLast(1)))
        assertNull(read(rows.drop(1)))
        assertNull(read(listOf(rows[0],rows[2])))
        val middle=rows[1]
        for(bad in listOf(middle.copy(ptsUs=0),middle.copy(ptsUs=500000),middle.copy(analysisId="other"),
            middle.copy(evidence=byteArrayOf(1)),middle.copy(evidence=pack(input,input)),
            middle.copy(evidence=pack(input,crop.copy(source="archive-lite"))),
            middle.copy(evidence=pack(input,crop.copy(sigma=1.0))),middle.copy(evidence=pack(input)))) {
            assertNull(read(listOf(rows[0],bad,rows[2])))
        }
    }

    @Test fun matchingEndCannotOverrideJournalOrOtherLiteEvidence() {
        val start=BayesianMoveTracker.START_FEN
        val choice=VideoLineSearch.Choice(start,listOf("e4","e5"),1.0)
        fun frames(moves:String):List<WorkingHistoryReplay.Frame> {
            val fen=GameHistory.replay(start,moves).fen
            val labels=HistoryRecovery.labels(fen)
            val p=FloatArray(832)
            labels.forEachIndexed { i,c -> p[i*13+".PNBRQKpnbrqk".indexOf(c)]=1f }
            return List(3) { WorkingHistoryReplay.Frame(it*2000L,listOf(input.copy(probabilities=p),crop.copy(probabilities=p))) }
        }
        val full=frames("e4 e5")
        val different=frames("d4 d5")
        fun matches(prefix:String,journal:List<WorkingHistoryReplay.Frame>,other:List<WorkingHistoryReplay.Frame>) =
            DeepMeasurements.matches(choice,start,listOf(prefix),full,journal,other) {}
        assertTrue(matches("e4",full,emptyList()))
        assertFalse(matches("d4",full,emptyList()))
        assertFalse(matches("e4",different,emptyList()))
        assertFalse(matches("e4",full,different.reversed()))
        assertFalse(DeepMeasurements.matches(choice,start,emptyList(),different,full,emptyList()) {})
    }

    @Test(expected=IllegalStateException::class) fun cancellationIsNotACacheMiss() {
        DeepMeasurements.read(old,5000,ReviewedBatch.MODEL_HASH,{ rows },{ error("cancel") })
    }
}
