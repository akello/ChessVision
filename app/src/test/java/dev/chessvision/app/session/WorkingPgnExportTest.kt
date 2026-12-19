package dev.chessvision.app.session

import com.github.bhlangonijr.chesslib.pgn.PgnHolder
import org.junit.Assert.*
import org.junit.Test

class WorkingPgnExportTest {
    @Test fun revisedWorkingHistoryPrecedesLongerOldGuessAndKeepsReportedDraw() {
        val game=SavedGame("replayed",0,1,result="1/2-1/2")
        val result=GameExport.workingBundle(game,listOf(
            WorkingPgnCandidate(listOf("e4","e5","Nf3","Nc6"),"live",0,256,0),
            WorkingPgnCandidate(listOf("d4","d5"),"replay",0,16,4000),
        ))
        val parsed=PgnHolder().apply { loadPgn(result.text) }.games
        assertEquals(listOf("d4","d5"),parsed.first().halfMoves.toSanArray().toList())
        assertTrue(result.text.contains("[Result \"1/2-1/2\"]"))
        assertTrue(result.text.contains("revised historical working hypothesis"))
        assertTrue(game.moves.isEmpty())
    }
    @Test fun exportsEveryDistinctLegalTopHistoryWithoutChangingConfirmedGame() {
        val blank=SavedGame("working-export",0,1)
        val game=GameHistory.withObservation(blank,GameHistory.replay(blank.startFen,"e4 e5"),1)
        val candidates=listOf(
            WorkingPgnCandidate(listOf("e4","e5","Nf3","Nc6"),"video:LITE_WINDOW_LIMIT",2,64,4000),
            WorkingPgnCandidate(listOf("e4","e5","Bc4"),"live",2,32,0),
            WorkingPgnCandidate(listOf("e4","e5","Nf3","Nc6"),"duplicate",0,4,0),
        )
        val payload=GameExport.workingBundle(game,candidates)
        val parsed=PgnHolder().apply { loadPgn(payload.text) }.games
        assertEquals(2,parsed.size)
        assertEquals(listOf("e4","e5","Nf3","Nc6"),parsed[0].halfMoves.toSanArray().toList())
        assertEquals(listOf("e4","e5","Bc4"),parsed[1].halfMoves.toSanArray().toList())
        assertTrue(payload.name.endsWith("-working.pgn"))
        assertTrue(payload.text.contains("working hypothesis, not a verified game"))
        assertTrue(payload.text.contains("[ChessVisionVerifiedPlies \"2\"]"))
        assertEquals(listOf("e4","e5"),game.moves.map { it.san })
    }

    @Test fun noGuessProducesAnExplicitlyLimitedWorkingFile() {
        val game=SavedGame("empty",0,1)
        val payload=GameExport.workingBundle(game,emptyList())
        assertTrue(payload.text.contains("no longer working continuation"))
        assertEquals(1,PgnHolder().apply { loadPgn(payload.text) }.games.size)
    }
    @Test fun videoInferredHistoryRemainsVisibleAndMarkedInBothPgnFormats() {
        val blank=SavedGame("inferred",0,1)
        val game=GameHistory.withObservation(blank,GameHistory.replay(blank.startFen,"e4 e5 Qh5 Nc6 Bc4 Nf6 Qxf7#"),1)
        val working=GameExport.workingBundle(game,emptyList(),inferredFromPly=1)
        assertTrue(working.text.contains("Moves after ply 1 may be wrong"))
        assertEquals(7,PgnHolder().apply { loadPgn(working.text) }.games.single().halfMoves.size)
        val ordinary=GameExport.create(game,ExportFormat.PGN,inferredFromPly=1)
        assertTrue(ordinary.text.contains("[ChessVisionVideoInferredFromPly \"2\"]"))
        assertTrue(ordinary.text.contains("moves after ply 1 were inferred from video"))
    }

    @Test fun shorterLiveBranchSurvivesDisagreementWithoutChangingStrictExport() {
        val game=SavedGame("game",0,0,moves=listOf(SavedMove("e4",0),SavedMove("e5",0)))
        val candidate=requireNotNull(WorkingPgnCandidate.live(game.startFen,listOf("d4"),listOf("e4","e5"),16))
        val working=GameExport.workingBundle(game,listOf(candidate)).text
        assertTrue("1. d4" in working && "ChessVisionVerifiedPlies \"0\"" in working)
        assertTrue("1. e4 e5" in GameExport.create(game,ExportFormat.PGN).text)
        assertNull(WorkingPgnCandidate.live(game.startFen,listOf("e4"),listOf("e4"),16))
    }
}
