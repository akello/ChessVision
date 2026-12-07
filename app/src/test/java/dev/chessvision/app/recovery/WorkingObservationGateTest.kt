package dev.chessvision.app.recovery

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

class WorkingObservationGateTest {
    private fun empty() = FloatArray(832).also { p -> for (square in 0 until 64) p[square * 13] = 1f }
    private fun changed() = empty().also { it[0] = 0f; it[1] = 1f }
    private fun changedMany() = empty().also { p ->
        for (square in 0 until 8) { p[square*13] = 0f; p[square*13+1] = 1f }
    }

    @Test fun waitsForRepeatedSettledMapAndRefreshesWithoutInventingOnGap() {
        val gate = WorkingObservationGate()
        assertNull(gate.offer(empty(),1000))
        assertNull(gate.offer(empty(),1400))
        assertNotNull(gate.offer(empty(),1700))
        assertNull(gate.offer(empty(),2000))
        assertNull(gate.offer(changed(),2300))
        assertNull(gate.offer(null,2500))
        assertNull(gate.offer(changed(),2700))
        assertNotNull(gate.offer(changed(),3300))
        assertNull(gate.offer(changed(),3400))
        assertNull(gate.offer(changed(),40_000)) // genuine interruption breaks continuity
        assertNotNull(gate.offer(changed(),40_600))
    }

    @Test fun invalidMapCannotAdvance() {
        val gate = WorkingObservationGate()
        val uncertain = empty().also { it[0] = .5f; it[1] = .5f }
        assertNull(gate.offer(uncertain,1000))
        assertNull(gate.offer(empty(),1300))
        assertNotNull(gate.offer(empty(),1900))
    }

    @Test fun acceptsMeasuredPhoneInferenceCadenceButNotLongInterruption() {
        // On HONOR with video and Nano alternatives the saved live frames in
        // run 88814cc1 arrived 2.3 s apart (p95 2.635 s), not 1.5 s apart.
        val gate = WorkingObservationGate()
        assertNull(gate.offer(empty(),10_000))
        assertNotNull(gate.offer(empty(),12_302))
        assertNull(gate.offer(empty(),14_604))
        assertNotNull(gate.offer(empty(),18_906))
        assertNull(gate.offer(changed(),21_200))
        assertNull(gate.offer(changed(),23_500))
        assertNotNull(gate.offer(changed(),26_000))
        assertNull(gate.offer(changed(),60_000)) // interruption > 30 s
        assertNotNull(gate.offer(changed(),62_300))
    }

    @Test fun smallPerSquareNoiseDoesNotPreventSettling() {
        val gate = WorkingObservationGate()
        assertNull(gate.offer(empty(),1000))
        assertNotNull(gate.offer(changed(),2000))
        assertNull(gate.offer(empty(),3000))
        assertNotNull(gate.offer(changed(),8000))
    }

    @Test fun slowInferenceStillNeedsTwoFreshMatchingFrames() {
        val gate = WorkingObservationGate()
        assertNull(gate.offer(empty(),1_000))
        assertNotNull(gate.offer(empty(),9_000))
        assertNull(gate.offer(changedMany(),18_000))
        assertNotNull(gate.offer(changedMany(),27_000))
        assertNull(gate.offer(null,28_000))
        assertNull(gate.offer(changedMany(),35_000))
        assertNotNull(gate.offer(changedMany(),44_000))
    }

    @Test fun stableSecondaryCropSurvivesAlternatingWrongPrimaryCrop() {
        val gate=WorkingObservationGate()
        val otherWrong=empty().also { p ->
            for(square in 8 until 16) { p[square*13]=0f;p[square*13+1]=1f }
        }
        assertNull(gate.offerAlternatives(listOf(changedMany(),empty()),1000))
        assertNull(gate.offerAlternatives(listOf(otherWrong,empty()),1400))
        val settled=requireNotNull(gate.offerAlternatives(listOf(changedMany(),empty()),2100))
        assertEquals(2,settled.size)
        assertArrayEquals(empty(),settled[1],0f)
        assertNull(gate.offerAlternatives(listOf(otherWrong,empty()),2200))
    }

    @Test fun savedPhoneFramesContinuePastOriginalStall() {
        val stream = requireNotNull(javaClass.getResourceAsStream("/working-gate-live-2026-12-05.bin.gz"))
        val gate = WorkingObservationGate()
        var emitted = 0
        var lastSequence = 0L
        DataInputStream(GZIPInputStream(stream)).use { input ->
            assertEquals(1,input.readInt())
            repeat(input.readInt()) {
                val sequence = input.readLong()
                val elapsed = input.readLong()
                val p = if(input.readBoolean()) FloatArray(832) { input.readFloat() } else null
                if(gate.offer(p,elapsed)!=null) { emitted++;lastSequence=sequence }
            }
            assertEquals(-1,input.read())
        }
        assertTrue("Expected repeated observations after checkpoint 138",emitted>=5)
        assertTrue("Working gate stopped before late saved frames",lastSequence>=200)
    }
}
