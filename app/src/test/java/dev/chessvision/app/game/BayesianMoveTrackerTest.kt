package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Square
import com.github.bhlangonijr.chesslib.move.Move
import org.junit.Assert.*
import org.junit.Test

class BayesianMoveTrackerTest {
    private val symbols = ".PNBRQKpnbrqk"
    private fun oneHot(fen: String): FloatArray {
        val classes = FloatArray(64 * 13) { (1f - 0.999f) / 12 }
        var square = 0
        for (piece in fen.substringBefore(' ')) {
            when {
                piece == '/' -> Unit
                piece in '1'..'8' -> repeat(piece.digitToInt()) { classes[(square++) * 13] = 0.999f }
                else -> classes[(square++) * 13 + symbols.indexOf(piece)] = 0.999f
            }
        }
        assertEquals(64, square)
        return classes
    }

    private fun feed(tracker: BayesianMoveTracker, fen: String, startMs: Long, frames: Int): BayesianMoveTracker.Snapshot {
        var snapshot = tracker.snapshot()
        val classes = oneHot(fen)
        repeat(frames) { snapshot = tracker.update(classes, startMs + it * 250) }
        return snapshot
    }

    @Test fun startPositionShowsNoMove() {
        val tracker = BayesianMoveTracker()
        val state = feed(tracker, Board().fen, 0, 24)
        assertEquals("", state.moves)
        assertNull(state.provisionalSan)
    }

    @Test fun confirmsE4OnlyAfterReply() {
        val board = Board()
        val tracker = BayesianMoveTracker()
        feed(tracker, board.fen, 0, 12)
        assertTrue(board.doMove(Move(Square.E2, Square.E4)))
        val afterE4 = feed(tracker, board.fen, 3000, 12)
        assertEquals("", afterE4.moves)
        assertEquals("e4", afterE4.provisionalSan)
        assertTrue(board.doMove(Move(Square.E7, Square.E5)))
        val afterE5 = feed(tracker, board.fen, 6000, 12)
        assertTrue(afterE5.moves.contains("e4"))
    }

    @Test fun twoFalseWhiteMovesDoNotBecomeConfirmedGame() {
        val tracker = BayesianMoveTracker()
        val wrong = "rnbqkbnr/pppppppp/8/8/8/5N1P/PPPPPPP1/RNBQKB1R w KQkq - 0 1"
        val state = feed(tracker, wrong, 0, 80)
        assertEquals("", state.moves)
        assertEquals(Board().fen, state.fen)
    }

    @Test fun manualCorrectionReplaysMovesAndRejectsIllegalText() {
        val tracker = BayesianMoveTracker()
        val fixed = tracker.replaceMoves("e4 e5")
        assertTrue(fixed.moves.contains("e4 e5"))
        assertEquals("rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR", fixed.fen.substringBefore(' '))
        try {
            tracker.replaceMoves("e4 e4")
            fail("Illegal SAN must fail")
        } catch (_: Exception) {
            assertEquals(fixed.fen, tracker.snapshot().fen)
        }
    }
}
