package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class SpeculativeMoveBeamTest {
    private val start = BayesianMoveTracker.START_FEN

    private fun observation(sans: String): FloatArray {
        val colors = HistoricalMoveGraph.colors(GameHistory.replay(start, sans).fen)
        return FloatArray(64 * 13).also { p ->
            for (square in colors.indices) {
                val offset = square * 13
                when (colors[square]) {
                    '.' -> p[offset] = .98f
                    'W' -> p[offset + 1] = .98f
                    'b' -> p[offset + 7] = .98f
                }
                for (type in 0..12) p[offset + type] += .02f / 13
            }
        }
    }

    @Test fun wrongEarlyBestCanBeReplacedByLaterPosition() {
        val beam = SpeculativeMoveBeam(start, width = 64)
        assertEquals(SpeculativeMoveBeam.Status.UPDATED, beam.observe(observation("e4")).status)
        assertEquals(listOf("e4"), beam.best())
        assertEquals(SpeculativeMoveBeam.Status.UPDATED, beam.observe(observation("d4 d5")).status)
        beam.observe(observation("d4 d5"))
        assertEquals(listOf("d4", "d5"), beam.best())
    }

    @Test fun missingFrameDoesNotEraseHypotheses() {
        val beam = SpeculativeMoveBeam(start)
        beam.observe(observation("e4"))
        val before = beam.best()
        assertEquals(SpeculativeMoveBeam.Status.NO_OBSERVATION, beam.observe(null).status)
        assertEquals(before, beam.best())
    }

    @Test fun twoCropsOfOneFrameAreNotCountedTwice() {
        val one=SpeculativeMoveBeam(start,width=64)
        val two=SpeculativeMoveBeam(start,width=64)
        val p=observation("e4")
        one.observe(p)
        two.observeAlternatives(listOf(p,p))
        assertEquals(one.best(),two.best())
        assertTrue(one.checkpoint().contentEquals(two.checkpoint()))
    }

    @Test fun frontierSurvivesCheckpointAndLaterCorrection() {
        val beam = SpeculativeMoveBeam(start)
        beam.observe(observation("e4"))
        val restored = SpeculativeMoveBeam.restore(start, beam.checkpoint())
        assertEquals(beam.best(), restored.best())
        assertEquals(beam.alternativeCount(), restored.alternativeCount())
        restored.observe(observation("d4 d5"))
        restored.observe(observation("d4 d5"))
        assertEquals(listOf("d4", "d5"), restored.best())
    }

    @Test fun budgetCutoffDoesNotPromoteGuess() {
        val beam = SpeculativeMoveBeam(start, width = 64, maxGenerated = 65)
        beam.observe(observation("e4"))
        val before = beam.best()
        assertEquals(SpeculativeMoveBeam.Status.BUDGET_EXHAUSTED,
            beam.observe(observation("e4 e5"), maxPlies = 2).status)
        assertEquals(before, beam.best())
    }

    @Test fun confirmedMovePrunesIncompatibleHistoriesAndPreservesLegalTails() {
        val beam = SpeculativeMoveBeam(start)
        beam.observe(observation("e4"))
        beam.observe(observation("d4 d5"))
        val confirmedFen = GameHistory.replay(start, "d4").fen
        val rebased = beam.rebase(listOf("d4"), confirmedFen)
        var preservedD5 = false
        DataInputStream(rebased.checkpoint().inputStream()).use { input ->
            assertEquals(2, input.readInt())
            assertEquals(confirmedFen, input.readUTF())
            repeat(input.readInt()) {
                val fen = input.readUTF()
                val sans = List(input.readInt()) { input.readUTF() }
                input.readDouble()
                if (sans == listOf("d5")) preservedD5 = true
                assertEquals(fen, GameHistory.replay(confirmedFen, sans.joinToString(" ")).fen)
                assertFalse("An old e4 opening survived confirmation of d4", sans.firstOrNull() == "e4")
            }
        }
        assertTrue("A legal tail disappeared when d4 was confirmed", preservedD5)
    }
}
