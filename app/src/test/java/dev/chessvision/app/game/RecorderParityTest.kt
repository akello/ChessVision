package dev.chessvision.app.game

import org.junit.Assert.assertEquals
import org.junit.Test

class RecorderParityTest {
    @Test fun matchesPinnedRecorderOnEveryRealCameraFrame() {
        val tracker = BeamMoveTracker()
        val stream = requireNotNull(javaClass.getResourceAsStream("/recorder-real-board.tsv"))
        stream.bufferedReader().useLines { lines ->
            lines.forEachIndexed { index, line ->
                val columns = line.split('\t')
                val state = tracker.update(columns[1].split(',').map { it.toFloat() }.toFloatArray(), columns[0].toLong())
                val confirmed = state.moves.replace(Regex("\\d+\\.(\\.\\.)?"), " ").trim()
                val shown = listOfNotNull(confirmed.takeIf { it.isNotEmpty() }, state.provisionalSan).joinToString(" ")
                    .replace(Regex("\\s+"), " ")
                assertEquals("Frame $index at ${columns[0]} ms", columns[2], shown)
            }
        }
    }
}
