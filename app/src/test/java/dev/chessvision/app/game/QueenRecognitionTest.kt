package dev.chessvision.app.game

import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class QueenRecognitionTest {
    private fun replay(name: String): List<BayesianMoveTracker.Snapshot> {
        val tracker = BeamMoveTracker()
        tracker.replaceMoves("e4 e5 d4 exd4")
        val stream = requireNotNull(javaClass.getResourceAsStream("/queen-$name.tsv.gz"))
        return GZIPInputStream(stream).bufferedReader().useLines { lines ->
            lines.map { line ->
                val (time, values) = line.split('\t')
                tracker.update(values.split(',').map { it.toFloat() }.toFloatArray(), time.toLong())
            }.toList()
        }
    }
    @Test fun realCropReproducesWrongQueenCandidate() {
        assertTrue(replay("baseline").any { it.provisionalSan == "Qe2" })
    }
    @Test fun fullFrameWithCropFallbackKeepsQueenMove() {
        val states = replay("selected")
        states.drop(2).forEachIndexed { index, state ->
            assertEquals("Frame ${index + 2}", "Qxd4", state.provisionalSan)
            assertEquals("1. e4 e5 2. d4 exd4", state.moves.trim())
        }
    }
    @Test fun fullFrameRecognizesQueenWithoutFalseCandidate() {
        val states = replay("wide") // The second diagnostic stream is full-frame in this experiment.
        assertEquals(80, states.size)
        states.forEachIndexed { index, state ->
            assertEquals("1. e4 e5 2. d4 exd4", state.moves.trim())
            if (index >= 2) assertEquals("Frame $index", "Qxd4", state.provisionalSan)
            else assertTrue(state.provisionalSan == null || state.provisionalSan == "Qxd4")
        }
    }
}
