package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Square
import com.github.bhlangonijr.chesslib.move.Move
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic replay scenarios from ChessCamRecorder v0.4.2 beamTracker.test.ts. */
class BeamMoveTrackerTest {
    private val symbols = ".PNBRQKpnbrqk"

    private fun oneHot(fen: String): FloatArray {
        val result = FloatArray(64 * 13) { (1f - 0.999f) / 12 }
        var square = 0
        for (piece in fen.substringBefore(' ')) {
            when {
                piece == '/' -> Unit
                piece in '1'..'8' -> repeat(piece.digitToInt()) { result[(square++) * 13] = 0.999f }
                else -> result[(square++) * 13 + symbols.indexOf(piece)] = 0.999f
            }
        }
        return result
    }

    private fun scene(tracker: BeamMoveTracker, fen: String, time: Long, frames: Int): Long {
        val probabilities = oneHot(fen)
        repeat(frames) { tracker.update(probabilities, time + it * 250) }
        return time + frames * 250L
    }

    @Test fun playsMoveAndReply() {
        val board = Board()
        val tracker = BeamMoveTracker()
        var time = scene(tracker, board.fen, 0, 12)
        assertTrue(board.doMove(Move(Square.E2, Square.E4)))
        time = scene(tracker, board.fen, time, 12)
        assertTrue(board.doMove(Move(Square.E7, Square.E5)))
        scene(tracker, board.fen, time, 12)
        assertEquals("1. e4 ", tracker.snapshot().moves)
        assertEquals("e5", tracker.snapshot().provisionalSan)
    }

    @Test fun canReplaceProvisionalMoveAfterPause() {
        val board = Board()
        val tracker = BeamMoveTracker()
        var time = scene(tracker, board.fen, 0, 8)
        assertTrue(board.doMove(Move(Square.E2, Square.E4)))
        time = scene(tracker, board.fen, time, 4)
        assertEquals("e4", tracker.snapshot().provisionalSan)
        board.undoMove()
        assertTrue(board.doMove(Move(Square.D2, Square.D4)))
        scene(tracker, board.fen, time, 12)
        assertEquals("d4", tracker.snapshot().provisionalSan)
    }

    @Test fun correctionIsFinalForNewBeam() {
        val tracker = BeamMoveTracker()
        val corrected = tracker.replaceMoves("e4 e5")
        assertTrue(corrected.moves.contains("e4 e5"))
        scene(tracker, Board().fen, 0, 12)
        assertEquals(corrected.moves, tracker.snapshot().moves)
    }

}
