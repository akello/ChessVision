package dev.chessvision.app.game

import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class LiveF5RecoveryTest {
    private val fen="r1bqkbnr/pppp1p1p/2n3p1/4p3/2B1P3/5Q2/PPPP1PPP/RNB1K1NR b KQkq - 1 4"

    @Test fun savedF5ObservationsCanCarryTheLegalChainAcrossOneMissingRead() {
        val measured=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream(
            "/live-f5-recovery.bin.gz")))).use { input ->
            List(input.readInt()) { Triple(input.readInt(),input.readLong(),FloatArray(832){input.readFloat()}) }
        }
        val matcher=LegalObservationMatcher()
        val key=matcher.recoveryKey(fen,measured[0].third)
        assertNotNull(key)
        assertEquals(key,matcher.recoveryKey(fen,measured[1].third))
        val sequence=ObservedMoveSequence()
        val state=BayesianMoveTracker(fen,requireOccupancyEvidence=true).snapshot()
        val outputs=measured.mapIndexed { index,(_,now,p) ->
            sequence.observe(state,p,now,corroborated=index==1,temporalCorroborated=index==1)
        }
        assertTrue(outputs.take(4).all { it.isEmpty() })
        assertEquals(listOf("f5","exf5","Nd4"),outputs[6])

        val ordinary=ObservedMoveSequence()
        val withoutTemporal=measured.mapIndexed { index,(_,now,p) ->
            ordinary.observe(state,p,now,corroborated=index==1)
        }
        assertTrue(withoutTemporal.all { it.isEmpty() })

        val tracker=BeamMoveTracker(requireOccupancyEvidence=true,startFen=fen)
        val filter=ProvisionalMoveFilter()
        val live=LegalObservationMatcher()
        val played=measured.mapIndexed { index,(_,now,p) ->
            GameHistory.sans(LiveObservationGate.update(tracker,filter,live,p,now,
                corroborated=index==1,temporalCorroborated=index==1).moves)
        }
        assertEquals(listOf("f5","exf5","Nd4"),played.last())
    }
}
