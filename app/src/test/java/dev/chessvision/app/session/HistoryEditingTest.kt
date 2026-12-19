package dev.chessvision.app.session

import com.github.bhlangonijr.chesslib.pgn.PgnHolder
import dev.chessvision.app.game.BayesianMoveTracker
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class HistoryEditingTest {
    private fun game(san: String, fen: String = BayesianMoveTracker.START_FEN): SavedGame {
        val blank = SavedGame("fixture", 0, 0, startFen = fen)
        return GameHistory.withObservation(blank, GameHistory.replay(fen, san), 1)
    }
    private fun service(san: String): SessionService = SessionService(SessionServiceTest.Memory()).apply { load(); create(san) }
    private fun rejects(action: () -> Unit) { try { action(); fail("Expected rejection") } catch (_: IllegalArgumentException) { } }

    @Test fun incompatibleContinuationNeedsExplicitConsentAndReopensFinishedGame() {
        val s = service("e4 e5 Nf3 Nc6 Bb5 a6")
        s.finish("1-0")
        val before = s.current!!
        val edit = HistoryEditing.preview(before, 0, "d4")
        assertEquals(4, edit.firstInvalidPly)
        assertEquals(2, edit.removedCount)
        assertEquals(listOf("d4", "e5", "Nf3", "Nc6"), edit.sans)
        rejects { s.applyEdit(edit, false) }
        assertEquals(before, s.current)
        s.applyEdit(edit, true)
        assertEquals(SessionStatus.PAUSED, s.current!!.status)
        assertEquals("*", s.current!!.result)
        assertEquals(game("d4 e5 Nf3 Nc6").snapshot().fen, s.current!!.snapshot().fen)
    }

    @Test fun compatibleReplacementPreservesFollowingMovesAndUndoRemovesWholeTail() {
        val s = service("e4 e5 Nf3 Nc6 Bb5")
        val old = s.current!!
        val edit = HistoryEditing.preview(old, 3, "Nf6")
        assertEquals(0, edit.removedCount)
        s.applyEdit(edit, false)
        assertEquals(old.moves.take(3), s.current!!.moves.take(3))
        assertEquals(listOf("e4", "e5", "Nf3", "Nf6", "Bb5"), s.current!!.moves.map { it.san })
        val undo = HistoryEditing.preview(s.current!!, 2, null)
        assertEquals(3, undo.removedCount)
        rejects { s.applyEdit(undo, false) }
        s.applyEdit(undo, true)
        assertEquals(game("e4 e5").snapshot().fen, s.current!!.snapshot().fen)
    }

    @Test fun staleReviewCannotOverwriteAnotherGameOrANewObservation() {
        val s = service("e4 e5")
        val edit = HistoryEditing.preview(s.current!!, 1, "c5")
        s.resume(); val token = s.runToken!!
        s.observe(token, game("e4 e5 Nf3").snapshot())
        rejects { s.applyEdit(edit, true) }
        assertEquals(3, s.current!!.moves.size)
        s.create("e4 e5")
        rejects { s.applyEdit(edit, true) }
    }

    @Test fun manualEditRejectsOldCameraTokenAndInvalidReplacementLeavesHistory() {
        val s = service("e4 e5")
        s.resume(); val token = s.runToken!!; val before = s.current!!
        rejects { HistoryEditing.preview(before, 0, "e5") }
        rejects { HistoryEditing.preview(before, 0, "d4 d5") }
        assertEquals(before, s.current)
        s.applyEdit(HistoryEditing.preview(before, 1, "c5"), false)
        s.observe(token, game("e4 e5 Nf3").snapshot())
        assertEquals(listOf("e4", "c5"), s.current!!.moves.map { it.san })
    }

    @Test fun followingMoveIdentityIsNotSilentlyReparsedAndSanIsRegenerated() {
        val fen = "6k1/8/8/8/8/8/4K3/R6R w - - 0 1"
        val canonical = com.github.bhlangonijr.chesslib.move.MoveList(fen).apply { loadFromSan("Ra2 Kg7 Rd1") }.toSanArray().toList()
        assertEquals(listOf("Ra2", "Kg7", "Rd1"), canonical)
        val original = game("Ra2 Kg7 Rd1", fen)
        // With the a-rook now on b1, the old h1-d1 move still exists, but must be Rhd1.
        val changed = HistoryEditing.preview(original, 0, "Rab1")
        assertEquals(listOf("Rab1", "Kg7", "Rhd1"), changed.sans)
        assertEquals(0, changed.removedCount)
    }

    @Test fun finishingRequiresCandidateDecisionAndAcceptsOnlyReviewedCandidate() {
        val s = service("e4"); s.resume()
        s.observe(s.runToken!!, s.current!!.snapshot().copy(provisionalSan = "e5"))
        val basis = HistoryBasis.of(s.current!!)
        rejects { s.finish("1/2-1/2") }
        s.finish("1/2-1/2", CandidateDecision.ACCEPT, basis)
        assertEquals(listOf("e4", "e5"), s.current!!.moves.map { it.san })
        assertNull(s.current!!.provisionalSan)
        val pgn = GameExport.create(s.current!!, ExportFormat.PGN, ZoneOffset.UTC).text
        assertTrue(pgn.contains("[Result \"1/2-1/2\"]"))
        assertTrue(pgn.endsWith("1. e4 e5 1/2-1/2\n"))
        rejects { s.finish("0-1", CandidateDecision.REJECT, basis) }
    }

    @Test fun pgnAndFenExcludeCandidateAndPgnRoundTripsThroughChesslib() {
        val g = game("e4 e5 Nf3 Nc6 Bb5 a6 Ba4 Nf6 O-O").copy(provisionalSan = "Be7")
        val pgn = GameExport.create(g, ExportFormat.PGN, ZoneOffset.UTC).text
        assertFalse(pgn.contains("Be7"))
        assertTrue(pgn.endsWith("O-O *\n"))
        assertEquals(g.snapshot().fen + "\n", GameExport.create(g, ExportFormat.FEN).text)
        val parsed = PgnHolder().apply { loadPgn(pgn) }.games.single()
        assertEquals(g.snapshot().fen, GameHistory.replay(g.startFen, parsed.halfMoves.toSan()).fen)
        assertEquals("1970.01.01", parsed.round.event.startDate)
    }

    @Test fun customBlackStartAndSpecialMovesExportWithCorrectNumbersAndSetup() {
        val blackFen = "4k3/8/8/3pP3/8/8/8/4K3 b - - 0 17"
        val black = game("Kd7 Kd2", blackFen)
        val pgn = GameExport.create(black, ExportFormat.PGN).text
        assertTrue(pgn.contains("[SetUp \"1\"]"))
        assertTrue(pgn.contains("[FEN \"$blackFen\"]"))
        assertTrue(pgn.endsWith("17... Kd7 18. Kd2 *\n"))
        val ep = game("exd6 Kd7", "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1")
        assertTrue(GameExport.create(ep, ExportFormat.PGN).text.endsWith("1. exd6 Kd7 *\n"))
        val promoted = game("a8=Q+ Kh7", "7k/P7/8/8/8/8/8/4K3 w - - 0 1")
        assertTrue(GameExport.create(promoted, ExportFormat.PGN).text.endsWith("1. a8=Q+ Kh7 *\n"))
        assertTrue(GameExport.create(game(""), ExportFormat.PGN).text.endsWith("\n\n*\n"))
    }

    @Test fun boardTargetsRespectOrientationSpecialMovesAndCheck() {
        fun options(fen:String,from:Int,to:Int)=HistoryEditing.destinations(fen)
            .filter { it.from==from && it.to==to }.map { it.san }
        assertEquals(listOf("e4"),options(BayesianMoveTracker.START_FEN,52,36))
        assertTrue(options(BayesianMoveTracker.START_FEN,52,28).isEmpty())
        assertEquals(listOf("O-O"),options("4k3/8/8/8/8/8/8/4K2R w K - 0 1",60,62))
        assertEquals(4,options("4k3/P7/8/8/8/8/8/4K3 w - - 0 1",8,0).size)
        assertEquals(listOf("exd6"),options("4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 2",28,19))
        assertTrue(options("k3r3/8/8/8/8/8/4R3/4K3 w - - 0 1",52,53).isEmpty())
    }
}
