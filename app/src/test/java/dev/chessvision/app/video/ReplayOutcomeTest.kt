package dev.chessvision.app.video

import dev.chessvision.app.session.analysisLabel
import dev.chessvision.app.session.replayLabel
import org.junit.Assert.*
import org.junit.Test

class ReplayOutcomeTest {
    @Test fun changeIsIndependentOfLengthAndFit() {
        val before=listOf("e4","e5")
        fun result(after:List<String>,last:Long?,conflict:Boolean=true)=
            ReplayOutcome.assess(before,after,1,last,10000,conflict)
        val changed=result(listOf("e4","c5"),10000)
        assertTrue(changed.changed)
        assertEquals(ReplayOutcome.End.CONFLICT,changed.end)
        assertEquals(changed,ReplayOutcome.parse(changed.state))
        assertTrue(replayLabel("${changed.state}:2").contains("Не удалось согласовать"))
        val same=result(before,10000,false)
        assertFalse(same.changed)
        assertTrue(replayLabel("${same.state}:2").contains("не изменил"))
        assertEquals(ReplayOutcome.End.GAP,result(before,6999).end)
        assertEquals(ReplayOutcome.End.NO_BOARD,result(before,null).end)
        assertEquals(ReplayOutcome.End.NO_MOVES,result(before.take(1),10000).end)
        assertTrue(ReplayOutcome.completed(ReplayOutcome.DONE))
        assertFalse(ReplayOutcome.completed("WORKING_REPLAY_CANCELLED"))
        assertTrue(replayLabel("WORKING_REPLAY_DONE:5").contains("Данных о точности"))
    }

    @Test fun lostBoardWarningClearsWhenEvidenceReturns() {
        var time=0L
        val events=mutableListOf<AnalysisProgress>()
        val timer=AnalysisTimer({time}) { events+=it }
        timer.media(AnalysisProgress.Stage.JPEG,50,0,10000)
        for(i in 0..30) { time+=1000;timer.advance(10000+time,false) }
        assertTrue(analysisLabel(events.last()).contains("С 0:11 доска"))
        time+=1000;timer.advance(10000+time,true)
        assertNull(events.last().missingSinceMs)
        timer.begin(AnalysisProgress.Stage.FINAL,80)
        for(i in 0..30) { time+=1000;timer.advance(i*1000L,true,true) }
        assertTrue(analysisLabel(events.last()).contains("позиция не сходится"))
        time+=1000;timer.advance(32000,true)
        assertNull(events.last().conflictSinceMs)
    }
}
