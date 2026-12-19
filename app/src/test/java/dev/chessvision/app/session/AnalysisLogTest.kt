package dev.chessvision.app.session

import dev.chessvision.app.video.AnalysisProgress
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class AnalysisLogTest {
    @get:Rule val dir=TemporaryFolder()
    @Test fun progressIsReadableAfterRestartAndSeparatedByGame() {
        val log=AnalysisLog(dir.root)
        log.start("one",4)
        val progress=AnalysisProgress(AnalysisProgress.Stage.JOURNAL,12000,30000,plies=3,lastMove="Nc3")
        log.update("one",progress)
        log.update("one",progress.copy(positionMs=13000))
        assertEquals(2,log.read("one").size)
        assertTrue(log.read("one").last().text.contains("Nc3"))
        log.update("one",progress.copy(positionMs=45000,missingSinceMs=14000))
        assertEquals(14000L,log.read("one").last().offsetMs)
        assertTrue(log.read("two").isEmpty())
        assertEquals(3,AnalysisLog(dir.root).read("one").size)
        repeat(365) { log.add("one","Ход $it") }
        assertEquals(360,log.read("one").size)
        log.start("one",7)
        assertEquals(241,log.read("one").size)
        assertEquals("Ход 364",AnalysisLog(dir.root).read("one")[239].text)
    }
    @Test fun legalChoicePreservesTheRestOrRefusesWithoutTruncation() {
        val game=SavedGame("game",0,0)
        val choices=HistoryEditing.choices(game.startFen)
        assertEquals(20,choices.size)
        assertTrue("d4" in choices)
        assertFalse("e5" in choices)
        val line="e4 e5 Nf3 Nc6".split(" ")
        assertEquals("d4 e5 Nf3 Nc6",HistoryEditing.suggest(game,line,0,"d4"))
        assertThrows(IllegalArgumentException::class.java) { HistoryEditing.suggest(game,line+"Bb5",0,"d4") }
        assertTrue(game.moves.isEmpty())
    }
}
