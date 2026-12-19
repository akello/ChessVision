package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class DelayedWorkingReviewTest {
    private val start=BayesianMoveTracker.START_FEN

    private fun probabilities(line:String):FloatArray {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,line).fen)
        return FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
    }
    private fun batch(first:String="e4",second:String=first):ReviewedBatch {
        fun frame(seq:Long,san:String)=ReviewedFrame(seq,seq*1000,seq*1000000000,
            listOf("lite-full","lite-crop").map { name ->
                MeasuredInput("lite-review",name,"optical-flow",.1,64,400,400,0,
                    doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),
                    probabilities(san))
            })
        return ReviewedBatch("batch",0,2001,27000,listOf(frame(1,first),frame(2,second)))
    }

    private val review=DelayedWorkingReview()
    @Test fun disagreeingFramesScheduleJpegsAroundCaptureEvenOnAStaticNanoMap() {
        val sampling=LiteSampling()
        val p=probabilities("e4")
        for(i in 0L..18L) sampling.observe(i*1000,p,false,i*1000-6000)
        val before=sampling.window()
        assertFalse(before.includes(7000))
        sampling.review(batch())
        assertFalse(sampling.requested)
        sampling.review(batch("e4","e4 e5"))
        assertTrue(sampling.requested)
        assertFalse(before.includes(7000))
        assertTrue(sampling.window().includes(7000))
        assertTrue(sampling.window().includes(13000))
        sampling.observe(19000,probabilities("e4 e5"),false)
        assertTrue(sampling.window().includes(19000))
    }

    @Test fun successiveJpegsMayShowCheckAndAReplyInsteadOfTheSamePosition() {
        val search=VideoLineSearch.Incremental(start)
        val line="e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6 Qxd6 Nxf7 Qc5 Nxh8 Qxc4 d3 Bb4+ c3 Bxc3+ bxc3 Qxc3+ Qd2"
            .split(" ")
        var ms=0L
        var winner:VideoLineSearch.Choice?=null
        for(n in 1..line.size) {
            val p=probabilities(line.take(n).joinToString(" "))
            repeat(if(n==18) 1 else 2) {
                ms+=2000
                winner=search.offer(ms,p)
                assertNull(search.offer(ms,probabilities("d4")))
            }
        }
        assertEquals(line,requireNotNull(winner).sans)
        assertEquals(start,requireNotNull(winner).fen)
        assertEquals(0.0,requireNotNull(winner).lastCost,0.0001)
    }

    @Test fun sustainedDivergenceCanStartSamplingWithoutAPair() {
        val sampling=LiteSampling()
        sampling.observe(1000,null,false)
        sampling.observe(990,null,true)
        assertFalse(sampling.requested)
        sampling.observe(5100,null,true)
        assertTrue(sampling.requested)
        assertTrue(sampling.window().includes(5000))
    }
    private val beam=SpeculativeMoveBeam(start)
    private fun record(seq:Long,line:String?) {
        val reads=line?.let { listOf(probabilities(it)) }
        reads?.let { beam.observeAlternatives(it) }
        review.record(seq,seq*1000,seq*1000000000,beam,reads)
    }

    @Test fun delayedEvidenceRevisitsDiscardedParentWithItsSubsequentReply() {
        record(1,"d4");record(2,null)
        for(i in 3L..8L) record(i,"d4")
        record(9,"e4 e5")
        assertEquals("d4",beam.best().first())
        val plan=requireNotNull(review.plan(batch()))
        val before=beam.checkpoint()
        val result=requireNotNull(plan.solve())
        assertEquals(listOf("e4","e5"),result.first().sans)
        val merged=requireNotNull(review.merge(plan,beam,result))
        assertEquals(listOf("e4","e5"),merged.best())
        assertTrue(merged.branches().any { it.sans==beam.best() })
        assertArrayEquals(before,beam.checkpoint())
        assertNull(review.merge(plan,beam,result))
        assertNull(review.plan(batch()))
        assertEquals(merged.best(),SpeculativeMoveBeam.restore(start,merged.checkpoint()).best())
    }

    @Test fun matchingEarlierEvidenceCannotEraseARealReply() {
        record(1,"e4");record(2,null);record(3,"e4 e5")
        assertEquals(listOf("e4","e5"),beam.best())
        assertNull(requireNotNull(review.plan(batch())).solve())
        record(5,null)
        assertNull(review.plan(batch()))
    }

    @Test fun differentFramesInvalidTimeChangedStampAndNewerWorkCannotOverwrite() {
        record(1,"d4"); record(2,null)
        val batch=batch()
        assertNull(review.plan(batch.copy(completedElapsedMs=32001)))
        assertNull(review.plan(batch.copy(frames=batch.frames.map { it.copy(imageTimestampNs=3) })))
        assertNull(review.plan(batch("e4","d4"))!!.solve())
        val first=batch.frames.first()
        val partial=first.copy(inputs=first.inputs.take(1))
        assertNull(review.plan(batch.copy(frames=listOf(partial,batch.frames.last()))))
        val plan=requireNotNull(review.plan(batch))
        val result=requireNotNull(plan.solve())
        record(3,"e4 e5")
        assertTrue(review.needsCatchUp(plan))
        assertNull(review.merge(plan,beam,result))
        val retry=requireNotNull(review.plan(batch))
        review.reset()
        assertNull(review.merge(retry,beam,result))
    }
}
