package dev.chessvision.app.game

import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class Bd3OpticalSequenceTest {
    @Test fun freshOpticallyLocalizedFramesKeepBd3WithoutInventingHistory() {
        val tracker = BeamMoveTracker(requireOccupancyEvidence = true)
        val initial = tracker.replaceMoves("e4 e5 d4 exd4 Qxd4 Nc6 Qd1 Nf6 Nc3 Bb4 Nf3 O-O Be2 d6 O-O Bxc3 bxc3 Nxe4")
        val filter = ProvisionalMoveFilter()
        var visible = false
        var count = 0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/bd3-optical.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val shown = filter.apply(tracker.update(p, time.toLong()), p, time.toLong())
                assertEquals(initial.fen, shown.fen)
                assertEquals(initial.moves, shown.moves)
                assertTrue(shown.provisionalSan == null || shown.provisionalSan == "Bd3")
                if (shown.provisionalSan == "Bd3") visible = true
                if (visible) assertEquals("Candidate disappeared at frame $count", "Bd3", shown.provisionalSan)
                count++
            }
        }
        assertTrue("The real bishop move must be recognized", visible)
        assertEquals(80, count)
    }
}
