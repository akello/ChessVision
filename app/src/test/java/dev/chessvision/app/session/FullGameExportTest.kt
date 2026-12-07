package dev.chessvision.app.session

import com.github.bhlangonijr.chesslib.pgn.PgnHolder
import dev.chessvision.app.journal.ProtocolIssue
import org.junit.Assert.*
import org.junit.Test

/** Export regression only. The manually verified SAN fixture is NOT recognition evidence. */
class FullGameExportTest {
    private val expected = requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-expected.san"))
        .bufferedReader().use { it.readText().trim().split(Regex("\\s+")) }
    private fun game(count: Int = expected.size): SavedGame {
        val blank = SavedGame("export-fixture", 0, 0)
        return GameHistory.withObservation(blank,
            GameHistory.replay(blank.startFen, expected.take(count).joinToString(" ")), 1)
    }
    private fun parse(pgn: String): List<String> = PgnHolder().apply { loadPgn(pgn) }
        .games.single().halfMoves.toSanArray().toList()

    @Test fun all117VerifiedMovesRoundTripIncludingPromotionsAndDraw() {
        val game = game().copy(result = "1/2-1/2")
        assertEquals(117, expected.size)
        val pgn = GameExport.create(game, ExportFormat.PGN).text
        assertEquals(expected, parse(pgn))
        assertTrue(pgn.contains("[Result \"1/2-1/2\"]"))
        assertTrue(pgn.trimEnd().endsWith("1/2-1/2"))
        val replayed = GameHistory.replay(game.startFen, parse(pgn).joinToString(" "))
        assertEquals("8/8/6P1/8/7N/3K4/kq2n3/8 b - - 3 59", replayed.fen)
        assertEquals(replayed.fen + "\n", GameExport.create(game, ExportFormat.FEN).text)
    }

    @Test fun unresolvedOpeningPreventsCompleteHistoryAndDrawFromLeakingIntoPgn() {
        val anchor = game(2).snapshot()
        val game = game().copy(result = "1/2-1/2", uncertainties = listOf(
            ProtocolIssue("opening", 1, 2, "CONFLICT", anchor.moves, anchor.fen, "UNRESOLVED")))
        val pgn = GameExport.create(game, ExportFormat.PGN).text
        assertEquals(expected.take(2), parse(pgn))
        assertEquals(2, GameExport.verifiedPrefixCount(game))
        assertTrue(pgn.contains("unresolved observation interval"))
        assertTrue(pgn.contains("[Result \"*\"]"))
        assertFalse(pgn.contains("1/2-1/2"))
    }

    @Test fun finalCandidateIsNotAutomaticallyAddedToReach117() {
        val game = game(116).copy(provisionalSan = expected.last())
        assertEquals(expected.take(116), parse(GameExport.create(game, ExportFormat.PGN).text))
        assertEquals(116, GameExport.verifiedPrefixCount(game))
        assertEquals(game.snapshot().fen + "\n", GameExport.create(game, ExportFormat.FEN).text)
        assertNotEquals(game().snapshot().fen, game.snapshot().fen)
    }
}
