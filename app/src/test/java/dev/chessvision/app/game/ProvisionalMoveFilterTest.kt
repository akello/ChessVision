package dev.chessvision.app.game

import java.util.zip.GZIPInputStream
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import org.junit.Assert.*
import org.junit.Test

class ProvisionalMoveFilterTest {
    private val history = "e4 e5 d4 exd4 Qxd4 Nc6"
    private fun position(moves: String): String {
        val b = Board()
        MoveList().apply { loadFromSan(moves) }.forEach { check(b.doMove(it)) }
        return b.fen
    }
    private fun probabilities(fen: String): FloatArray {
        val p = FloatArray(832) { .001f / 12 }
        var i = 0
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { p[i++ * 13] = .999f }
            else -> p[i++ * 13 + ".PNBRQKpnbrqk".indexOf(c)] = .999f
        }
        return p
    }
    @Test fun rejectsRealFalseQd1WithoutChangingConfirmedHistory() {
        val tracker = BeamMoveTracker().apply { replaceMoves(history) }
        val filter = ProvisionalMoveFilter()
        var rawFalse = 0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/false-qd1.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val raw = tracker.update(p, time.toLong())
                if (raw.provisionalSan == "Qd1") rawFalse++
                val shown = filter.apply(raw, p, time.toLong())
                assertNull(shown.provisionalSan)
                assertEquals(position(history), shown.fen)
            }
        }
        assertTrue("Must reproduce original failure", rawFalse > 0)
    }
    @Test fun permitsActualQueenReturnAfterConsistentObservations() {
        val filter = ProvisionalMoveFilter()
        val state = BayesianMoveTracker.Snapshot(position(history), history, "Qd1")
        val p = probabilities(position("$history Qd1"))
        assertNull(filter.apply(state, p, 0).provisionalSan)
        assertNull(filter.apply(state, p, 250).provisionalSan)
        assertEquals("Qd1", filter.apply(state, p, 500).provisionalSan)
    }
    @Test fun stillPublishesRealQueenCaptureFromRecordedFrames() {
        val tracker = BeamMoveTracker().apply { replaceMoves("e4 e5 d4 exd4") }
        val filter = ProvisionalMoveFilter()
        var visible = 0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/queen-wide.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val shown = filter.apply(tracker.update(p, time.toLong()), p, time.toLong())
                assertTrue(shown.provisionalSan == null || shown.provisionalSan == "Qxd4")
                if (shown.provisionalSan == "Qxd4") visible++
            }
        }
        assertTrue("Real capture must remain visible on most frames: $visible", visible > 40)
    }

    @Test fun supportsCastlingEnPassantAndPromotionIncludingTurnedInput() {
        for ((fen, san) in listOf(
            "r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1" to "O-O",
            "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1" to "exd6",
            "4k3/P7/8/8/8/8/8/4K3 w - - 0 1" to "a8=Q+"
        )) {
            val b = Board().apply { loadFromFen(fen) }
            check(b.doMove(MoveList(fen).apply { loadFromSan(san) }.single()))
            for (turned in listOf(false, true)) {
                val original = probabilities(b.fen)
                val p = if (!turned) original else FloatArray(832) { original[(63 - it / 13) * 13 + it % 13] }
                val filter = ProvisionalMoveFilter()
                val state = BayesianMoveTracker.Snapshot(fen, "", san)
                filter.apply(state, p, 0); filter.apply(state, p, 250)
                assertEquals(san, filter.apply(state, p, 500).provisionalSan)
            }
        }
    }
}
