package dev.chessvision.app.session

import org.junit.Assert.*
import org.junit.Test

class GameSummaryTest {
    private val draft=SavedGame("draft",0,0)

    @Test fun homeHidesEmptyDraftsOnly() {
        assertTrue(draft.emptyDraft())
        assertFalse(draft.copy(moves=listOf(SavedMove("e4",1))).emptyDraft())
        assertFalse(draft.copy(provisionalSan="e4").emptyDraft())
        assertFalse(draft.copy(status=SessionStatus.FINISHED).emptyDraft())
        for(status in VideoStatus.entries) {
            assertFalse(draft.copy(videos=listOf(SavedVideo("game.mp4",0,status))).emptyDraft())
        }
    }

    @Test fun resultDoesNotDependOnRecognizedMoveCount() {
        assertEquals("Черновик",draft.resultLabel())
        for((score,label) in mapOf("1-0" to "Белые выиграли","0-1" to "Чёрные выиграли","1/2-1/2" to "Ничья")) {
            val game=draft.copy(result=score)
            assertFalse(game.emptyDraft())
            assertEquals(label,game.resultLabel())
        }
    }
}
