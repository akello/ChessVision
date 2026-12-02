package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class RuleGuidedGameReplayTest {
    @Test fun measuredRookPawnKnightAndBishopMovesConfirmInOrderWithoutOtherCandidates() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6"
        replay(seed, "Be3 Rd8 c5 Nd5 Bd4", "/after-be3-live.tsv.gz")
    }

    @Test fun measuredContinuationConfirmsBd4DespitePieceTypeErrors() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4 Nb6 Be3 Rd8 c5 Nd5"
        replay(seed, "Bd4 h6 Qg3 Rd7 Be5", "/after-bd4-live.tsv.gz")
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
