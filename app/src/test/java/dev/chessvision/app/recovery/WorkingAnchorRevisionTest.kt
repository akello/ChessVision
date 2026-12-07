package dev.chessvision.app.recovery

import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class WorkingAnchorRevisionTest {
    private val start="7k/8/8/8/8/3b4/8/K7 w - - 0 1"
    private fun p(sans:String)=HistoryRecovery.labels(GameHistory.replay(start,sans).fen).let { labels ->
        FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) .999f else .001f/12 }
    }
    @Test fun laterVisibleBishopRewindsBeforeItsSpeculativeCapture() {
        val beam=SpeculativeMoveBeam(start,width=2)
        for(sans in listOf("","Ka2","Ka2 Bb1+","Ka2 Bb1+ Kxb1")) repeat(4) { beam.observe(p(sans)) }
        assertEquals(listOf("Ka2","Bb1+","Kxb1"),beam.best())
        val observed=p("Ka2 Bf1 Kb1")
        repeat(32) { beam.observe(observed) }
        println("ANCHOR_REPAIR ${beam.repairDiagnostic} ${beam.best()}")
        assertEquals(GameHistory.replay(start,"Ka2 Bf1 Kb1").fen.substringBefore(' '),beam.bestFen().substringBefore(' '))
        assertTrue(beam.rollbacks>0)
        assertTrue(requireNotNull(beam.lastRollbackFrom)<3)
    }
}
