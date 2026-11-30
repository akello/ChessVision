package dev.chessvision.app.game

import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class WideRoiSequenceTest {
    @Test fun holdsE4E5WithoutInventingExtraMovesOnRealWideRoiFrames() {
        val tracker = BeamMoveTracker()
        val input = requireNotNull(javaClass.getResourceAsStream("/roi-wide-sequence.tsv.gz"))
        var count = 0
        GZIPInputStream(input).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val state = tracker.update(values.split(',').map { it.toFloat() }.toFloatArray(), time.toLong())
                if (count >= 2) {
                    assertEquals("Frame $count", "1. e4", state.moves.trim())
                    assertEquals("Frame $count", "e5", state.provisionalSan)
                }
                count++
            }
        }
        assertEquals(80, count)
    }
}
