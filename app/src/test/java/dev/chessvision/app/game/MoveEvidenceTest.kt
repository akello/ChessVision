package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class MoveEvidenceTest {
    private val seed = "e4 e5 d4 exd4 Qxd4 Nc6 Qd1 Nf6 Nc3 Bb4 Nf3 O-O"
    private fun fen(moves: String): String = Board().apply {
        MoveList().apply { loadFromSan(moves) }.forEach { check(doMove(it)) }
    }.fen
    private fun classes(fen: String): FloatArray {
        val p = FloatArray(832) { .001f / 12 }
        var square = 0
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { p[square++ * 13] = .999f }
            else -> p[square++ * 13 + ".PNBRQKpnbrqk".indexOf(c)] = .999f
        }
        return p
    }

    @Test fun rejectsRecordedFalseFirstMoveDespiteStrongReply() {
        val raw = BeamMoveTracker().apply { replaceMoves(seed) }
        val guarded = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
        val allowed = setOf(fen(seed), fen("$seed Be2"), fen("$seed Be2 d6"))
        var reproduced = false
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/bishop-before-guard.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val old = raw.update(p, time.toLong())
                reproduced = reproduced || old.fen !in allowed
                val current = guarded.update(p, time.toLong())
                assertTrue("Unsupported confirmed history: $current", current.fen in allowed)
            }
        }
        assertTrue("Fixture must reproduce the false confirmation", reproduced)
    }

    @Test fun nanoSequenceRecoversBishopAndKeepsReplyWithoutInventedMoves() {
        val tracker = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
        val filter = ProvisionalMoveFilter()
        val before = fen(seed); val bishop = fen("$seed Be2"); val reply = fen("$seed Be2 d6")
        var replySeen = false
        var frames = 0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/bishop-nano.tsv.gz"))).bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (time, values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val shown = filter.apply(tracker.update(p, time.toLong()), p, time.toLong())
                assertTrue("False history: $shown", shown.fen in setOf(before, bishop, reply))
                assertTrue("False candidate: $shown", shown.provisionalSan == null ||
                    (shown.fen == before && shown.provisionalSan == "Be2") ||
                    (shown.fen == bishop && shown.provisionalSan == "d6"))
                if (replySeen && shown.fen == bishop) assertEquals("d6 must not flicker", "d6", shown.provisionalSan)
                replySeen = replySeen || shown.provisionalSan == "d6" || shown.fen == reply
                frames++
            }
        }
        assertEquals(80, frames)
        assertTrue(replySeen)
        assertTrue(tracker.snapshot().moves.contains("Be2"))
    }

    @Test fun seesBishopAndCanRecoverTwoSupportedPlies() {
        for (turned in listOf(false, true)) {
            val tracker = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
            fun read(moves: String, start: Long) {
                val p = classes(fen(moves))
                val input = if (turned) FloatArray(832) { p[(63 - it / 13) * 13 + it % 13] } else p
                repeat(20) { tracker.update(input, start + it * 250L) }
            }
            read("$seed Be2", 0)
            assertEquals("Be2", tracker.snapshot().provisionalSan)
            read("$seed Be2 d6", 5000)
            assertTrue(tracker.snapshot().moves.contains("Be2"))
            assertTrue(tracker.snapshot().fen in setOf(fen("$seed Be2"), fen("$seed Be2 d6")))
        }
        val skipped = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
        repeat(30) { skipped.update(classes(fen("$seed Be2 d6")), it * 250L) }
        assertTrue(skipped.snapshot().moves.contains("Be2"))
    }

    @Test fun rejectsBothPawnAndKnightHallucinationsWhenSourceStillOccupied() {
        for ((falseMove, source, destination) in listOf(
            Triple("g3", 54, 46), Triple("Nh4", 45, 39)
        )) {
            val raw = BeamMoveTracker().apply { replaceMoves(seed) }
            val guarded = BeamMoveTracker(requireOccupancyEvidence = true).apply { replaceMoves(seed) }
            val p = classes(fen("$seed $falseMove d6"))
            // The model confuses the source piece's type, yet still sees an occupied source.
            // Relative type likelihood plus a real reply must not turn this into a move.
            for (label in 0 until 13) p[source * 13 + label] = .001f / 11
            p[source * 13] = .399f
            p[source * 13 + 3] = .6f
            val correctDestination = if (falseMove == "g3") 1 else 2
            for (label in 0 until 13) p[destination * 13 + label] = .001f / 11
            p[destination * 13] = .399f
            p[destination * 13 + correctDestination] = .6f
            var rawWrong = false
            repeat(60) {
                rawWrong = raw.update(p, it * 250L).moves.contains(falseMove) || rawWrong
                assertEquals(fen(seed), guarded.update(p, it * 250L).fen)
            }
            assertTrue("Must exercise raw $falseMove confirmation", rawWrong)
        }
    }

    @Test fun supportsSpecialMovesAndReplyCapturingMovedPiece() {
        for ((start, sequence) in listOf(
            "r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1" to "O-O O-O-O",
            "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1" to "exd6 Kd7",
            "4k3/P7/8/8/8/8/8/4K3 w - - 0 1" to "a8=Q+ Kf7",
            "4k3/8/8/3p4/4P3/8/8/4K3 w - - 0 1" to "e5 d4",
            "4k3/8/2p5/3p4/4P3/8/8/4K3 w - - 0 1" to "exd5 cxd5"
        )) {
            val tracker = BayesianMoveTracker(start, requireOccupancyEvidence = true)
            val board = Board().apply { loadFromFen(start) }
            val moves = MoveList(start).apply { loadFromSan(sequence) }
            var time = 0L
            moves.forEach { move ->
                check(board.doMove(move))
                repeat(16) { tracker.update(classes(board.fen), time); time += 250 }
            }
            assertTrue("$sequence: ${tracker.snapshot()}", tracker.snapshot().moves.isNotBlank())
        }
    }
}
