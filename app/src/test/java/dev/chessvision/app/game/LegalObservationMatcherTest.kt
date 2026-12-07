package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import org.junit.Assert.*
import org.junit.Test
import java.util.zip.GZIPInputStream

class LegalObservationMatcherTest {
    @Test fun alternatingFenCacheNeverCarriesAVisualDecisionOrChangesRecoveryClassification() {
        val matcher=LegalObservationMatcher()
        val moves="e4 e5 Nf3 Nc6 Bc4 Bc5 Nc3 Nf6 d3 d6 Bg5 Be6 Bxe6 fxe6 O-O h6 Bxf6 Qxf6 h3 O-O-O".split(" ")
        val fens=(0..moves.size).map { fen(moves.take(it).joinToString(" ")) }
        for(i in fens.indices.reversed()+fens.indices+fens.indices.reversed()) {
            val p=probabilities(fens[minOf(i+1,fens.lastIndex)])
            val fresh=LegalObservationMatcher()
            assertEquals(fresh.uniquePlacement(fens[i],p),matcher.uniquePlacement(fens[i],p))
            assertEquals(fresh.recoveryKey(fens[i],p),matcher.recoveryKey(fens[i],p))
            val missing=p.copyOf().apply { fill(0f,0,13) }
            assertNull(matcher.uniquePlacement(fens[i],missing))
        }
    }
    @Test fun typedEvidenceDistinguishesTwoCapturePathsWithIdenticalColorMaps() {
        val before = "6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val queenCapture = "6k1/p5Q1/2p1p2p/2Pn4/8/8/P4PPP/R5K1"
        val otherCapture = "6k1/p5B1/2p1p2p/2Pn4/8/8/P4QPP/R5K1"
        val matcher = LegalObservationMatcher()
        for ((placement, first, second) in listOf(Triple(queenCapture,"Rxg7","Qxg7+"),Triple(otherCapture,"Rxf2","Qxf2"))) {
            val observed = probabilities(placement)
            val unique = matcher.uniquePlacement(before, observed)
            assertNotNull(unique)
            val board = Board().apply { loadFromFen(before) }
            check(board.doMove(MoveList(before).apply { loadFromSan(first) }.single()))
            val tracker = BayesianMoveTracker(before,requireOccupancyEvidence=true)
            val filter = ProvisionalMoveFilter()
            repeat(20) { n ->
                val shown=filter.apply(tracker.update(observed,n*900L),observed,n*900L)
                if(n<2) assertEquals(before,shown.fen)
                assertTrue(shown.fen==before || shown.fen==board.fen)
            }
            assertEquals(board.fen,tracker.snapshot().fen)
            assertEquals(second,tracker.snapshot().provisionalSan)
            assertEquals(unique,matcher.uniquePlacement(before,FloatArray(832) { observed[(63-it/13)*13+it%13] }))
        }
        // Both color maps are identical, but this measured rook on g7 fits neither.
        assertNull(matcher.uniquePlacement(before,probabilities(queenCapture.replace("p5Q1","p5R1"))))
        assertFalse(matcher.matches(before,probabilities(queenCapture.replace("6k1","3r2k1"))))
        // The knight's appearance does not distinguish the two legal capture paths.
        val wrongKnight=probabilities(queenCapture.replace("2Pn4","2Pr4"))
        assertEquals(matcher.uniquePlacement(before,probabilities(queenCapture)),matcher.uniquePlacement(before,wrongKnight))
        assertNotNull(matcher.recoveryKey(before,wrongKnight))
        assertNull(matcher.recoveryKey("6k1/p5r1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 w - - 0 28",wrongKnight))
    }

    @Test fun infersUniqueBishopMoveFromEmptySourceAndWhiteDestinationDespiteWrongType() {
        val before = "r5k1/p5pp/2p1p3/3n4/2P5/5Q2/P4PPP/R1B3K1 b - - 0 21"
        val actual = "r5k1/p5pp/1np1p3/8/2P5/4BQ2/P4PPP/R5K1 b - - 2 22"
        val observed = probabilities(actual.replace("4BQ2", "4PQ2"))
        assertTrue(LegalObservationMatcher().matches(before,observed))
        val tracker = BayesianMoveTracker(before,requireOccupancyEvidence=true)
        val filter = ProvisionalMoveFilter()
        repeat(24) { i ->
            val time=i*1500L
            filter.apply(tracker.update(observed,time),observed,time)
        }
        val state=tracker.snapshot()
        assertEquals("r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1 w - - 1 22", state.fen)
        assertEquals("Be3",state.provisionalSan)
    }

    @Test fun colorMatchingStillRejectsMissingPiecesWrongSideAndAmbiguousPromotion() {
        val matcher = LegalObservationMatcher()
        val before = "r5k1/p5pp/2p1p3/3n4/2P5/5Q2/P4PPP/R1B3K1 b - - 0 21"
        val observed = probabilities("r5k1/p5pp/1np1p3/8/2P5/4PQ2/P4PPP/R5K1")
        assertTrue(matcher.matches(before,FloatArray(832) { observed[(63-it/13)*13+it%13] }))
        // The a8 rook cannot disappear in this two-ply transition.
        assertFalse(matcher.matches(before,probabilities("6k1/p5pp/1np1p3/8/2P5/4PQ2/P4PPP/R5K1")))
        assertFalse(matcher.matches(before,probabilities("r5k1/p5pp/1np1p3/8/2P5/4pQ2/P4PPP/R5K1")))
        val promoting = "4k3/P7/8/8/8/8/8/4K3 w - - 0 1"
        // White occupancy on a8 cannot distinguish Q/R/B/N. A pawn there is no legal result.
        assertFalse(matcher.matches(promoting,probabilities("P3k3/8/8/8/8/8/8/4K3")))
        assertTrue(matcher.matches(promoting,probabilities("N3k3/8/8/8/8/8/8/4K3")))
    }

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
