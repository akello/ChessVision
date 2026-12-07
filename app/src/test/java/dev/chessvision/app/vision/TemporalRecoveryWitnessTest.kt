package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test

class TemporalRecoveryWitnessTest {
    private val board = BoardFit(listOf(Point(0.0,0.0),Point(100.0,0.0),
        Point(100.0,100.0),Point(0.0,100.0)),64,.2)

    @Test fun differentInputsOnDifferentFreshImagesSupportOneEndpoint() {
        val witness = TemporalRecoveryWitness()
        assertFalse(witness.observe("legal-position","compact-90",1_000,board))
        assertFalse(witness.observe("legal-position","compact-90",1_300,board))
        assertTrue(witness.observe("legal-position","compact-180",2_400,board))
        assertTrue(witness.observe("legal-position","compact-180",2_800,board))
    }

    @Test fun sameImageConflictingEndpointAndLostBoardCannotSupplyOldVote() {
        val witness = TemporalRecoveryWitness()
        assertFalse(witness.observe("first","compact-90",1_000,board))
        assertFalse(witness.observe("first","compact-180",1_000,board))
        assertFalse(witness.observe("second","compact-90",2_000,board))
        assertFalse(witness.observe("first","compact-180",2_500,board))
        witness.clear()
        assertFalse(witness.observe("first","compact-90",3_000,board))
        assertFalse(witness.observe("first","compact-180",6_100,board))
    }

    @Test fun cameraShiftCannotReuseEarlierWitness() {
        val witness = TemporalRecoveryWitness()
        assertFalse(witness.observe("first","compact-90",1_000,board))
        val moved = board.copy(corners=board.corners.map { Point(it.x+8,it.y) })
        assertFalse(witness.observe("first","compact-180",2_000,moved))
    }
}
