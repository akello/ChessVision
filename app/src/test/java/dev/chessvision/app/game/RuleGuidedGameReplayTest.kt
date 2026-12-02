package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class RuleGuidedGameReplayTest {
    @Test fun measuredContinuationConfirmsKingCaptureRookKingAndPawnMoves() {
        val seed="d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6 Be3 Rd8 c5 Nd5 Bd4 h6 Qg3 Rd7 Be5 Rf7 Bxg7 Rxg7 Qxg7+"
        replay(seed,"Kxg7 Re1 Kf6 f4 Nxf4","/after-kxg7-live.tsv.gz")
    }

    @Test fun measuredKingReplyConfirmsQueenCaptureWithoutInventingOtherMoves() {
        val before="6k1/p5r1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 w - - 0 28"
        val after="6k1/p5Q1/2p1p2p/2Pn4/8/8/P4PPP/R5K1 b - - 0 28"
        val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
        val filter=ProvisionalMoveFilter()
        val rows=GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/qxg7-reply-transition.tsv.gz")))
            .bufferedReader().use { it.readLines() }
        var queenSeen=false
        var kingSeen=false
        for(line in rows) {
            val (time,values)=line.split('\t')
            val p=values.split(',').map(String::toFloat).toFloatArray()
            val shown=filter.apply(tracker.update(p,time.toLong()),p,time.toLong())
            assertTrue(shown.fen==before || shown.fen==after)
            if(shown.fen==before) {
                assertTrue(shown.provisionalSan==null || shown.provisionalSan=="Qxg7+")
                if(shown.provisionalSan=="Qxg7+") queenSeen=true
            } else {
                assertTrue(shown.provisionalSan==null || shown.provisionalSan=="Kxg7")
                if(kingSeen) assertEquals("Kxg7",shown.provisionalSan)
                if(shown.provisionalSan=="Kxg7") kingSeen=true
            }
        }
        assertTrue(queenSeen)
        assertTrue(kingSeen)
        assertEquals(after,tracker.snapshot().fen)
    }

    @Test fun measuredLiveQueenRecoveryRemainsStableDespiteStationaryTypeErrors() {
        val before="6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val after="6k1/p5r1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 w - - 0 28"
        val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
        val filter=ProvisionalMoveFilter()
        val rows=GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/qxg7-live.tsv.gz")))
            .bufferedReader().use { it.readLines() }
        var appeared=false
        for(line in rows) {
            val (time,values)=line.split('\t')
            val p=values.split(',').map(String::toFloat).toFloatArray()
            val shown=filter.apply(tracker.update(p,time.toLong()),p,time.toLong())
            assertTrue(shown.fen==before || shown.fen==after)
            assertTrue(shown.provisionalSan==null || shown.provisionalSan=="Qxg7+")
            if(appeared) assertEquals("Qxg7+",shown.provisionalSan)
            if(shown.provisionalSan!=null) appeared=true
        }
        assertEquals(80,rows.size)
        assertTrue(appeared)
        assertEquals(after,tracker.snapshot().fen)
    }

    @Test fun capturedQueenInputsResolveColorAmbiguityWithoutAcceptingPhantomRook() {
        val before="6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val matcher=LegalObservationMatcher()
        val rows=GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/qxg7-inputs.tsv.gz")))
            .bufferedReader().use { it.readLines() }
        for(line in rows) {
            val (name,values)=line.split('\t')
            val p=values.split(',').map(String::toFloat).toFloatArray()
            if(name.endsWith("/board-crop-90") || name.endsWith("/board-crop-270"))
                assertNull(name,matcher.uniquePlacement(before,p))
            if(!name.endsWith("/wide-crop-270")) continue
            assertNotNull(name,matcher.uniquePlacement(before,p))
            val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
            val filter=ProvisionalMoveFilter()
            repeat(20) { n ->
                val shown=filter.apply(tracker.update(p,n*900L),p,n*900L)
                assertTrue(shown.fen==before || shown.fen=="6k1/p5r1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 w - - 0 28")
                assertTrue(shown.provisionalSan==null || shown.provisionalSan=="Qxg7+")
            }
            assertEquals("Qxg7+",tracker.snapshot().provisionalSan)
        }
    }

    @Test fun measuredRookPawnKnightAndBishopMovesConfirmInOrderWithoutOtherCandidates() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6"
        replay(seed, "Be3 Rd8 c5 Nd5 Bd4", "/after-be3-live.tsv.gz")
    }

    @Test fun measuredContinuationConfirmsBd4DespitePieceTypeErrors() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6 Be3 Rd8 c5 Nd5"
        replay(seed, "Bd4 h6 Qg3 Rd7 Be5", "/after-bd4-live.tsv.gz")
    }

    @Test fun measuredCapturesConfirmBe5DespiteRookClassifiedAsPawn() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6 Be3 Rd8 c5 Nd5 Bd4 h6 Qg3 Rd7"
        replay(seed, "Be5 Rf7 Bxg7 Rxg7", "/after-be5-live.tsv.gz")
    }

    @Test fun recoversCompletedCaptureAndRecaptureFromFreshWholeBoardEvidence() {
        val before = "6k1/p4rp1/2p1p2p/2PnB3/8/6Q1/P4PPP/R5K1 w - - 4 27"
        val afterBishopCapture = "6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val tracker = BayesianMoveTracker(before, requireOccupancyEvidence = true)
        val filter = ProvisionalMoveFilter()
        val matcher = LegalObservationMatcher()
        val lines = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/after-be5-live.tsv.gz")))
            .bufferedReader().use { it.readLines() }.filter { it.startsWith("Rxg7\t") }
        var shown = tracker.snapshot()
        lines.forEachIndexed { index, line ->
            val (_, timestamp, values) = line.split('\t')
            val p = values.split(',').map(String::toFloat).toFloatArray()
            assertTrue(matcher.matches(before,p))
            shown = filter.apply(tracker.update(p,timestamp.toLong()),p,timestamp.toLong())
            if(index<2) assertEquals(before,shown.fen)
            assertTrue(shown.fen == before || shown.fen == afterBishopCapture)
        }
        assertEquals(80,lines.size)
        assertEquals(afterBishopCapture,shown.fen)
        assertEquals("Rxg7",shown.provisionalSan)
    }

    private fun replay(seed: String, continuation: String, resource: String) {
        val expected = "$seed $continuation".split(' ')
        val tracker = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
        val filter = ProvisionalMoveFilter()
        val stages = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream(resource)))
            .bufferedReader().use { it.readLines() }.groupBy { it.substringBefore('\t') }
        assertEquals(continuation.split(' ').drop(1), stages.keys.toList())
        var shown = tracker.snapshot()
        stages.entries.forEachIndexed { index, (stage, lines) ->
            assertTrue("Need fresh repeated evidence for $stage", lines.size >= 3)
            for (line in lines) {
                val (_, timestamp, values) = line.split('\t')
                val p = values.split(',').map(String::toFloat).toFloatArray()
                val time = timestamp.toLong()
                shown = filter.apply(tracker.update(p, time), p, time)
                val played = shown.moves.replace(Regex("\\d+\\.(\\.\\.)?"), " ")
                    .trim().split(Regex("\\s+"))
                assertEquals("Confirmed history at $stage/$time", expected.take(played.size), played)
                assertTrue("No premature confirmation at $stage", played.size <= seed.split(' ').size + index + 1)
                shown.provisionalSan?.let { assertEquals("Candidate at $stage/$time", expected[played.size], it) }
            }
            val confirmed = expected.take(seed.split(' ').size + index + 1).joinToString(" ")
            val board = Board().apply {
                MoveList().apply { loadFromSan(confirmed) }.forEach { check(doMove(it)) }
            }
            assertEquals("Confirmation after $stage", board.fen, shown.fen)
            assertEquals("Stable next candidate", stage, shown.provisionalSan)
        }
    }
}
