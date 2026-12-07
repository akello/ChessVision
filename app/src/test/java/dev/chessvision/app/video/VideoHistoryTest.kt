package dev.chessvision.app.video

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class VideoHistoryTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun frame(seq:Long,sans:String):RecoveryFrame {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,sans).fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        fun input(name:String)=MeasuredInput("video",name,"optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return RecoveryFrame(seq,seq*300,seq*300_000_000,listOf(input("crop"),input("rotated")),"video-test")
    }
    @Test fun resumesAfterStoredProofWithoutReplayingProvenOpening() {
        val moves="e4 e5 Nf3 Nc6 Bb5 a6 Bxc6 dxc6 O-O Bg4 h3".split(' ')
        val rows=mutableListOf<RecoveryFrame>()
        var lastProof:RecoveryResult?=null
        val original=VideoHistory(start) { _,proof->lastProof=proof }
        var seq=0L
        for(n in 0..10) repeat(3) {
            val row=frame(++seq,moves.take(n).joinToString(" "));rows+=row;original.accept(row)
        }
        original.finish()
        val proof=requireNotNull(lastProof)
        val prefix=original.sans.dropLast(proof.sans.size)
        assertTrue(prefix.isNotEmpty())
        val retained=rows.filter { it.sequence>=requireNotNull(proof.readStart).sequence }
        assertTrue(retained.size<rows.size)
        var callbacks=0
        val resumed=VideoHistory(start) { _,_->callbacks++ }
        resumed.restore(prefix,original.sans,original.provedThrough,retained)
        assertEquals(0,callbacks)
        assertEquals(original.sans,resumed.sans)
        repeat(3) { resumed.accept(frame(++seq,moves.joinToString(" "))) }
        resumed.finish()
        assertEquals(moves,resumed.sans)
        assertEquals(seq,resumed.provedThrough)
        assertTrue(callbacks>0)
    }
    @Test fun overlappingExhaustiveProofsRecoverLongHistoryWithoutPromotingFinalSingleFrame() {
        val moves="e4 e5 Nf3 Nc6 Bb5 a6 Bxc6 dxc6 O-O Bg4 h3".split(' ')
        val proofs=mutableListOf<List<String>>()
        val h=VideoHistory(start) { sans,p -> assertEquals(6,p.horizon);proofs+=sans }
        var seq=0L
        for(n in 0..10) repeat(3) { h.accept(frame(++seq,moves.take(n).joinToString(" "))) }
        h.finish()
        assertEquals(moves.take(10),h.sans)
        h.accept(frame(++seq,moves.joinToString(" ")));h.finish()
        assertEquals(moves.take(10),h.sans)
        repeat(2) { h.accept(frame(++seq,moves.joinToString(" "))) };h.finish()
        assertEquals(moves,h.sans);assertEquals(seq,h.provedThrough)
        assertTrue(proofs.all { it==moves.take(it.size) })
    }
    @Test fun duplicateOrMissingSourceSequenceCannotProvideEvidence() {
        val h=VideoHistory(start);h.accept(frame(1,""))
        assertThrows(IllegalArgumentException::class.java) { h.accept(frame(1,"e4")) }
        assertThrows(IllegalArgumentException::class.java) { h.accept(frame(3,"e4")) }
        assertTrue(h.sans.isEmpty())
    }
    @Test fun originalContradictionIsNotErasedAndSingleBadFrameIsNotARepeatedCheckpoint() {
        val good="e4 e5 Nf3"
        assertTrue(OriginalVideoAudit.check(start,good.split(' '),(1L..3).map { frame(it,good) }.asSequence()))
        assertFalse(OriginalVideoAudit.check(start,good.split(' '),(1L..3).map { frame(it,"d4 d5") }.asSequence()))
        assertTrue(OriginalVideoAudit.check(start,good.split(' '),sequenceOf(frame(1,"d4 d5"))))
    }
    @Test fun briefFalseKnightDisappearanceDoesNotPoisonHistoricalProof() {
        val moves="e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6 Qxd6 Nxf7".split(' ')
        val anchor=GameHistory.replay(start,moves.take(7).joinToString(" ")).fen
        val after10=HistoryRecovery.labels(GameHistory.replay(start,moves.take(10).joinToString(" ")).fen)
        val missingKnight=after10.toCharArray().apply { this[(8-5)*8+6]='.' }.concatToString()
        val states=listOf(7,7,8,8,9,9,10,10,-1,-1,-1,10,10,11,11)
        val times=listOf(1000L,2000,3000,4000,5000,6000,7000,8000,8500,8750,9033,9500,10500,11500,12500)
        val rows=states.mapIndexed { index,depth ->
            val labels=if(depth<0) missingKnight else HistoryRecovery.labels(GameHistory.replay(start,moves.take(depth).joinToString(" ")).fen)
            val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
            fun input(name:String)=MeasuredInput("video",name,"optical-flow",.2,64,400,400,0,
                doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
            RecoveryFrame(index+1L,times[index],times[index]*1_000_000,listOf(input("crop"),input("rotated")),"video-test")
        }
        assertEquals("NO_PATH",HistoryRecovery(minStableMs=500).recover(anchor,rows).status)
        val stable=HistoryRecovery(minStableMs=600).recover(anchor,rows)
        assertEquals("UNIQUE",stable.status)
        assertEquals(moves.drop(7).take(4),stable.sans)
    }
    @Test fun samplingRetainsMotionAndLaterFreshPicturesWithoutProbabilityReuse() {
        val s=VideoSampling();val still=IntArray(16){100}
        assertTrue(s.accept(0,still));assertTrue(s.accept(500000,still));assertTrue(s.accept(1500000,still))
        assertFalse(s.accept(1750000,still));assertTrue(s.accept(2500000,still))
        assertTrue(s.accept(2750000,IntArray(16){110}));assertTrue(s.accept(3000000,still))
    }
    @Test fun originalImpossibleColorNeedsCompleteProofAcrossEveryRemainingAnchor() {
        val f=frame(1,"")
        val ghost=f.inputs.map { input -> input.copy(probabilities=input.probabilities!!.copyOf().apply {
            // An extra white piece on e4: no legal move can create a 17th white piece.
            for(t in 0..12) this[36*13+t]=if(t==1) 1f else 0f
        }) }
        val rows=(1L..3).map { n -> f.copy(sequence=n,elapsedMs=n*300,imageTimestampNs=n*300_000_000,inputs=ghost) }
        val audit=OriginalVideoAudit.audit(start,listOf("e4","e5","Nf3"),rows.asSequence())
        assertTrue(audit.accepted);assertEquals(1,audit.rejected.size)
        assertEquals(0,audit.rejected.single().fromPly);assertEquals(3,audit.rejected.single().throughPly)
        assertFalse(OriginalVideoAudit.audit(start,listOf("e4","e5","Nf3"),rows.asSequence(),maxNodes=1).accepted)
    }
    @Test fun negativeOnlySearchCannotClaimUniqueHistoryOrRejectAReachableMap() {
        val rows=(1L..3).map { frame(it,"d4 d5") }
        val exists=HistoryRecovery().colorReachability(start,rows)
        assertEquals("COLOR_REACHABLE",exists.status);assertEquals(1,exists.colorPaths)
        assertTrue(exists.sans.isEmpty());assertTrue(exists.references.isEmpty())
        assertFalse(OriginalVideoAudit.check(start,listOf("e4","e5","Nf3"),rows.asSequence()))
        val cutoff=HistoryRecovery(maxNodes=1).colorReachability(start,rows)
        assertEquals("BUDGET_EXHAUSTED",cutoff.status);assertEquals(-1,cutoff.colorPaths)
    }
}
