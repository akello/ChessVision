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
        // Reuse the actual false-candidate probabilities also at double-inference cadence.
        for (slowCadence in listOf(false, true)) {
            val tracker = BeamMoveTracker().apply { replaceMoves(history) }
            val filter = ProvisionalMoveFilter()
            var rawFalse = 0
            var frame = 0L
            GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/false-qd1.tsv.gz"))).bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val (time, values) = line.split('\t')
                    val p = values.split(',').map { it.toFloat() }.toFloatArray()
                    val now = if (slowCadence) frame++ * 1050L else time.toLong()
                    val raw = tracker.update(p, now)
                    if (raw.provisionalSan == "Qd1") rawFalse++
                    val shown = filter.apply(raw, p, now)
                    assertNull(shown.provisionalSan)
                    assertEquals(position(history), shown.fen)
                }
            }
            assertTrue("Must reproduce original failure", rawFalse > 0)
        }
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

    @Test fun realCastlingSequenceDoesNotInventAnotherMove() {
        val before = "e4 e5 d4 exd4 Qxd4 Nc6 Qd1 Nf6 Nc3 Bb4 Nf3"
        val tracker = BeamMoveTracker().apply { replaceMoves(before) }
        val filter = ProvisionalMoveFilter()
        val beforeFen = position(before)
        val afterFen = position("$before O-O")
        var count = 0
        var castleSeen = false
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/stable-castling.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val shown = filter.apply(tracker.update(p, time.toLong()), p, time.toLong())
                assertTrue(shown.fen == beforeFen || shown.fen == afterFen)
                assertTrue(shown.provisionalSan == null || (shown.fen == beforeFen && shown.provisionalSan == "O-O"))
                castleSeen = castleSeen || shown.provisionalSan == "O-O" || shown.fen == afterFen
                count++
            }
        }
        assertEquals(80, count)
        assertTrue(castleSeen)
    }

    private fun validatedQueen(): Pair<ProvisionalMoveFilter, BayesianMoveTracker.Snapshot> {
        val filter = ProvisionalMoveFilter()
        val state = BayesianMoveTracker.Snapshot(position(history), history, "Qd1")
        val p = probabilities(position("$history Qd1"))
        filter.apply(state, p, 0); filter.apply(state, p, 250)
        assertEquals("Qd1", filter.apply(state, p, 500).provisionalSan)
        return filter to state
    }

    @Test fun holdsBriefRawRetractionButExpiresWithoutRenewedSupport() {
        val (filter, state) = validatedQueen()
        val p = probabilities(position("$history Qd1"))
        assertEquals("Qd1", filter.apply(state.copy(provisionalSan = null), p, 750).provisionalSan)
        assertEquals("Qd1", filter.apply(state.copy(provisionalSan = null), p, 1250).provisionalSan)
        assertNull(filter.apply(state.copy(provisionalSan = null), p, 1501).provisionalSan)
        assertNull(filter.apply(state, p, 1750).provisionalSan)
        assertNull(filter.apply(state, p, 2000).provisionalSan)
        assertEquals("Qd1", filter.apply(state, p, 2250).provisionalSan)
    }

    @Test fun toleratesAmbiguousOccupancyButNotStrongContradiction() {
        val (filter, state) = validatedQueen()
        val p = probabilities(position("$history Qd1"))
        val source = 35 * 13 // d4 is expected to be empty after Qd1.
        for (j in 0 until 13) p[source + j] = if (j == 0) .49f else .51f / 12
        assertEquals("Qd1", filter.apply(state, p, 750).provisionalSan)
        assertEquals("Qd1", filter.apply(state, p, 1000).provisionalSan)
        assertNull(filter.apply(state, probabilities(position(history)), 1100).provisionalSan)
    }

    @Test fun expiresOnLostBoardAndNeverCarriesAcrossConfirmedMoveOrClockReset() {
        val (filter, state) = validatedQueen()
        assertEquals("Qd1", filter.missing(state, 1000).provisionalSan)
        assertNull(filter.missing(state, 1501).provisionalSan)
        val (confirmedFilter, oldState) = validatedQueen()
        val confirmed = oldState.copy(fen = position("$history Qd1"), moves = "$history Qd1", provisionalSan = null)
        assertNull(confirmedFilter.apply(confirmed, probabilities(confirmed.fen), 750).provisionalSan)
        val (clockFilter, clockState) = validatedQueen()
        assertNull(clockFilter.apply(clockState, probabilities(position("$history Qd1")), 100).provisionalSan)
    }

    @Test fun competingCandidateMustQualifyIndependently() {
        val (filter, state) = validatedQueen()
        val p = probabilities(position("$history h3"))
        val other = state.copy(provisionalSan = "h3")
        assertNull(filter.apply(other, p, 750).provisionalSan)
        assertNull(filter.apply(other, p, 1000).provisionalSan)
        assertEquals("h3", filter.apply(other, p, 1250).provisionalSan)
    }

    @Test fun supportedCaptureSurvivesSlowInferenceWithoutExtendingMissingEvidenceGrace() {
        val fen = "r5k1/p4ppp/2p1Bn2/8/8/2P5/P4PPP/R1BQ2K1 b - - 0 19"
        val state = BayesianMoveTracker.Snapshot(fen, "", "fxe6")
        // Diagnostic UI on 2026-12-02 mislabelled both black pawns as bishops.
        // This is synthetic occupancy evidence, not a captured probability vector.
        val p = probabilities("r5k1/p5pp/2b1bn2/8/8/2P5/P4PPP/R1BQ2K1")
        val filter = ProvisionalMoveFilter()
        assertNull(filter.apply(state, p, 0).provisionalSan)
        assertNull(filter.apply(state, p, 1050).provisionalSan)
        assertEquals("fxe6", filter.apply(state, p, 2100).provisionalSan)
        for (time in listOf(3050L, 4100L, 5050L, 6120L))
            assertEquals("fresh supported frame at $time", "fxe6", filter.apply(state, p, time).provisionalSan)
        assertNull(filter.missing(state, 7121).provisionalSan)
        assertNull(filter.apply(state, p, 7200).provisionalSan)
        assertNull(filter.apply(state, p, 8250).provisionalSan)
        assertEquals("fxe6", filter.apply(state, p, 9300).provisionalSan)
        assertNull(filter.apply(state, probabilities(fen), 10350).provisionalSan)
    }

    @Test fun longObservationPauseStillRequiresThreeFreshFrames() {
        val (filter, state) = validatedQueen()
        val p = probabilities(position("$history Qd1"))
        assertNull(filter.apply(state, p, 3501).provisionalSan)
        assertNull(filter.apply(state, p, 4551).provisionalSan)
        assertEquals("Qd1", filter.apply(state, p, 5601).provisionalSan)
    }

    @Test fun freshSlowFramesKeepCandidateButDoNotExtendMissingEvidenceGrace() {
        val (filter,state)=validatedQueen()
        val p=probabilities(position("$history Qd1"))
        for(time in listOf(3000L,5500L,8000L))
            assertEquals("Qd1",filter.apply(state,p,time).provisionalSan)
        assertNull(filter.missing(state,9001).provisionalSan)
    }

    @Test fun publishedMoveDoesNotBlinkWhenNextSupportedFrameTakesOverASecond() {
        val (filter, state) = validatedQueen()
        val p = probabilities(position("$history Qd1"))
        assertEquals("Qd1", filter.apply(state, p, 1550).provisionalSan)
        // A slow frame without the raw candidate must not renew the grace period.
        assertNull(filter.apply(state.copy(provisionalSan = null), p, 2600).provisionalSan)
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
