package dev.chessvision.app.game

import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class LiveObservationGateTest {
    private val start = BayesianMoveTracker.START_FEN
    private fun measured(moves: String): FloatArray {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,moves).fen)
        return FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
    }
    @Test fun capturedG2ConflictCannotCreateNc3HintOrAdvanceTheLiveBeam() {
        val stream=requireNotNull(javaClass.getResourceAsStream("/recovery/hidden-six-g2-wrong-color.bin.gz"))
        val inputs=java.io.DataInputStream(java.util.zip.GZIPInputStream(stream)).use { input ->
            List(input.readInt()) {
                input.readLong();input.readLong();input.readLong()
                val bytes=ByteArray(input.readInt());input.readFully(bytes)
                EvidenceCodec.decode(bytes).first().probabilities!!
            }
        }
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val filter=ProvisionalMoveFilter();val matcher=LegalObservationMatcher()
        repeat(60) { n ->
            val result=LiveObservationGate.update(tracker,filter,matcher,inputs[n%inputs.size],n*1500L)
            assertEquals("",result.moves);assertNull(result.provisionalSan)
            assertEquals("",tracker.snapshot().moves);assertNull(tracker.snapshot().provisionalSan)
        }
    }
    @Test fun legalMovesStillAdvanceWhileContradictionsClearHintsAndMissingFramesKeepOnlyGrace() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val filter=ProvisionalMoveFilter();val matcher=LegalObservationMatcher()
        var shown=tracker.snapshot()
        repeat(8) { shown=LiveObservationGate.update(tracker,filter,matcher,measured("Nc3"),it*500L) }
        assertEquals("Nc3",shown.provisionalSan)
        assertEquals("Nc3",LiveObservationGate.update(tracker,filter,matcher,null,4000).provisionalSan)
        assertNull(LiveObservationGate.update(tracker,filter,matcher,null,4601).provisionalSan)
        repeat(8) { shown=LiveObservationGate.update(tracker,filter,matcher,measured("Nc3"),5000+it*500L) }
        assertEquals("Nc3",shown.provisionalSan)
        val impossible=measured("Nc3").apply { val a1=56*13;this[a1+4]=0f;this[a1]=1f }
        assertNull(LiveObservationGate.update(tracker,filter,matcher,impossible,8600).provisionalSan)
        repeat(12) { shown=LiveObservationGate.update(tracker,filter,matcher,measured("Nc3 d5"),9000+it*500L) }
        assertEquals(listOf("Nc3"),GameHistory.sans(shown.moves));assertEquals("d5",shown.provisionalSan)
    }
}
