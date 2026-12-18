package dev.chessvision.app.video

import dev.chessvision.app.session.analysisLabel
import dev.chessvision.app.video.AnalysisProgress.Stage
import org.junit.Assert.*
import org.junit.Test

class AnalysisTimerTest {
    private var now = 0L
    private val events = mutableListOf<AnalysisProgress>()
    private val timer = AnalysisTimer({ now }) { events += it }

    @Test fun durationUsesSelectedFramesAndWorkTimeInsteadOfMediaClock() {
        timer.media(Stage.JPEG, 10, 2, 540_000)
        now = 50_000 // model startup excluded
        timer.advance(541_000)
        repeat(2) { now += 5_000; timer.advance(550_000L + it) }
        assertNull(events.last().remainingMs)
        now += 5_000
        timer.advance(700_000)
        assertEquals(40_000L,events.last().remainingMs) // six JPEGs plus two video samples
        now += 5_000
        timer.advance(800_000)
        assertEquals(35_000L,events.last().remainingMs)
        assertTrue(analysisLabel(events.last()).contains("13:20"))
        timer.media(Stage.VIDEO, 2, 0, 2_000_000)
        now += 120_000 // cached jump and seek do not count as samples
        timer.advance(2_000_000)
        assertEquals(5_000L,events.last().remainingMs)
    }

    @Test fun initialReplayAndSelectionAreStagesAndFinalReplayHasItsOwnClock() {
        timer.begin(Stage.JOURNAL, 10)
        repeat(10) {
            now += 1_000
            timer.advance(it * 60_000L)
            if (it == 4) assertTrue(analysisLabel(events.last()).contains("До конца этапа"))
        }
        timer.begin(Stage.SELECT, 100)
        repeat(10) { now += 100; timer.advance(1_000L + it) }
        assertEquals(9_000L,events.last().remainingMs)
        timer.media(Stage.JPEG,6,0,1_000)
        repeat(4) { now += 2_000; timer.advance(2_000L + it) }
        assertEquals(20_000L,events.last().remainingMs) // 2 * 2s + (10 + 6) * 1s
        timer.begin(Stage.FINAL, 12)
        assertNull(events.last().remainingMs)
        repeat(4) { now += 3_000; timer.advance(it * 100L) }
        assertEquals(24_000L,events.last().remainingMs)
        timer.saving()
        assertNull(events.last().remainingMs)
        assertTrue(analysisLabel(events.last()).contains("сохраняем"))
    }

    @Test fun fastCallbacksAreThrottledAndRestartCannotReuseAnEstimate() {
        timer.begin(Stage.CACHE, 100)
        repeat(99) { now += 5; timer.advance(it.toLong()) }
        assertEquals(1,events.size)
        timer.advance(100)
        assertNull(events.last().remainingMs)
        val restart = AnalysisTimer({ now }) { events += it }
        restart.media(Stage.JPEG,5,0,100)
        now += 10_000
        restart.advance(100)
        assertNull(events.last().remainingMs)
        val p = AnalysisProgress(Stage.FINAL,2_258_000,3_660_000)
        assertEquals("Пересчитываем ходы · 37:38\nСверяем варианты по новым кадрам.\nДо конца анализа ≈ 1 ч 1 мин",analysisLabel(p))
    }
}
