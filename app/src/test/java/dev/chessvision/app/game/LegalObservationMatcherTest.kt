package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import org.junit.Assert.*
import org.junit.Test
import java.util.zip.GZIPInputStream

class LegalObservationMatcherTest {
    private val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5"
    private fun fen(moves: String) = Board().apply {
        MoveList().apply { loadFromSan(moves) }.forEach { check(doMove(it)) }
    }.fen
    private fun probabilities(fen: String): FloatArray {
        val p = FloatArray(832) { .001f / 12 }
        var square = 0
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { p[square++ * 13] = .999f }
            else -> p[square++ * 13 + ".PNBRQKpnbrqk".indexOf(c)] = .999f
        }
        return p
    }

    @Test fun acceptsOnlyWholeReachableObservationsAndRefreshesAfterHistoryChange() {
        val matcher = LegalObservationMatcher()
        val before = fen(seed)
        val after = fen("$seed Bxe5 Rxd8")
        val p = probabilities(after)
        assertTrue(matcher.matches(before, probabilities(before)))
        assertTrue(matcher.matches(before, probabilities(fen("$seed Bxe5"))))
        assertTrue(matcher.matches(before, p))
        assertTrue(matcher.matches(before, FloatArray(832) { p[(63 - it / 13) * 13 + it % 13] }))
        assertFalse(matcher.matches(before, probabilities("r1b2rk1/p4ppp/2p2n2/4q3/2B5/8/PP2QPPP/RNB3K1 b - - 0 14")))
        assertFalse(matcher.matches(fen(""), p))
        assertTrue(matcher.matches(before, p))
        assertFalse(matcher.matches(before, FloatArray(832) { 1f / 13 }))
        assertFalse(matcher.matches(before, p.copyOf().apply { this[0] = Float.NaN }))
    }

    @Test fun preservesEnPassantRightsCastlingAndPromotion() {
        for ((before, moves) in listOf(
            "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1" to "exd6 Kd7",
            "r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1" to "O-O O-O-O",
            "4k3/P7/8/8/8/8/8/4K3 w - - 0 1" to "a8=Q+ Kf7"
        )) {
            val board = Board().apply { loadFromFen(before) }
            MoveList(before).apply { loadFromSan(moves) }.forEach { check(board.doMove(it)) }
            assertTrue(moves, LegalObservationMatcher().matches(before, probabilities(board.fen)))
        }
        val noRight = "4k3/8/8/3pP3/8/8/8/4K3 w - - 0 1"
        val impossible = "4k3/8/3P4/8/8/8/8/4K3 b - - 0 1"
        assertFalse(LegalObservationMatcher().matches(noRight, probabilities(impossible)))
    }

    @Test fun recordedCropContradictionCanRecoverUsingMeasuredFullFrameWithoutWeakeningGuards() {
        val matcher = LegalObservationMatcher()
        val before = fen(seed)
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/rxd8-crop-missed.tsv.gz"))).bufferedReader().useLines { lines ->
            var count = 0
            lines.forEach { line ->
                val p = line.substringAfter('\t').split(',').map { it.toFloat() }.toFloatArray()
                assertFalse("Missing rook must trigger another measured input",matcher.matches(before,p))
                count++
            }
            assertEquals(80,count)
        }
        val full = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/rxd8-full-frame.txt.gz")))
            .bufferedReader().use { it.readText() }.split(',').map { it.toFloat() }.toFloatArray()
        assertTrue(matcher.matches(before,full))
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val filter = ProvisionalMoveFilter()
        var shown = tracker.snapshot()
        repeat(24) { i -> shown = filter.apply(tracker.update(full,i*700L),full,i*700L) }
        assertEquals(fen("$seed Bxe5"),shown.fen)
        assertEquals("Rxd8",shown.provisionalSan)
    }
}
