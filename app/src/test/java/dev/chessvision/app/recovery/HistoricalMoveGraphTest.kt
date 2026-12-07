package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class HistoricalMoveGraphTest {
    private val start = BayesianMoveTracker.START_FEN
    private fun groups(sans: String): String = HistoricalMoveGraph.colors(GameHistory.replay(start, sans).fen)

    @Test fun laterPositionRemovesWrongHistory() {
        val graph = HistoricalMoveGraph(start)
        assertEquals(HistoricalMoveGraph.Status.ADVANCED,
            graph.advance(setOf(groups("e4"), groups("d4"))).status)
        assertEquals(setOf(listOf("e4"), listOf("d4")), graph.histories().toSet())
        assertTrue(graph.commonPrefix().isEmpty())
        assertEquals(HistoricalMoveGraph.Status.ADVANCED,
            graph.advance(setOf(groups("e4 e5"))).status)
        assertEquals(listOf(listOf("e4", "e5")), graph.histories())
        assertEquals(listOf("e4", "e5"), graph.commonPrefix())
    }

    @Test fun transposedHistoriesRemainDistinctAfterSameFenAndFutureMove() {
        val graph = HistoricalMoveGraph(start)
        val a = listOf("Nf3", "Nf6", "Nc3", "Nc6")
        val b = listOf("Nc3", "Nc6", "Nf3", "Nf6")
        for (index in a.indices) {
            val left = groups(a.take(index + 1).joinToString(" "))
            val right = groups(b.take(index + 1).joinToString(" "))
            assertEquals(HistoricalMoveGraph.Status.ADVANCED, graph.advance(setOf(left, right)).status)
        }
        val kept = graph.histories()
        assertTrue(a in kept)
        assertTrue(b in kept)
        assertTrue(graph.commonPrefix().isEmpty())
        assertEquals(HistoricalMoveGraph.Status.ADVANCED,
            graph.advance(setOf(groups((a + "e4").joinToString(" ")))).status)
        val after = graph.histories()
        assertTrue(a + "e4" in after)
        assertTrue(b + "e4" in after)
        assertTrue(graph.commonPrefix().isEmpty())
        val continuation = listOf("e5", "d4", "d5")
        for (index in continuation.indices) {
            val observed = groups((a + "e4" + continuation.take(index + 1)).joinToString(" "))
            assertEquals(HistoricalMoveGraph.Status.ADVANCED, graph.advance(setOf(observed)).status)
        }
        assertTrue(a + "e4" + continuation in graph.histories())
        assertTrue(b + "e4" + continuation in graph.histories())
        assertTrue(graph.commonPrefix().isEmpty())
    }

    @Test fun noMatchAndCutoffDoNotEraseExistingCandidates() {
        val graph = HistoricalMoveGraph(start, maxGenerated = 45)
        graph.advance(setOf(groups("e4"), groups("d4")))
        val before = graph.histories().toSet()
        assertEquals(HistoricalMoveGraph.Status.NO_MATCH,
            graph.advance(setOf("W".repeat(64))).status)
        assertEquals(before, graph.histories().toSet())
        assertEquals(HistoricalMoveGraph.Status.BUDGET_EXHAUSTED,
            graph.advance(setOf(groups("e4 e5")), maxPlies = 2).status)
        assertEquals(before, graph.histories().toSet())
    }
}
