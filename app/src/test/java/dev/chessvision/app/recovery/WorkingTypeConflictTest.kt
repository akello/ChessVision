package dev.chessvision.app.recovery

import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class WorkingTypeConflictTest {
    private val start="2r2rk1/5pp1/p3p3/2P4p/3p1qbP/2N1N3/PPP2P2/2K2QRR w - - 0 21"
    private fun position(san:String)=GameHistory.replay(start,san).fen
    private val exchange=position("Ne2 Bxe2 Qxe2")
    private val alternative=position("Ne2 Qf3 Rxg4 Qf4 Qg1")

    private fun observation(fen:String,extra:Char?=null):FloatArray {
        val labels=HistoryRecovery.labels(fen).toCharArray()
        if(extra!=null) labels[4*8+6]=extra // g4
        return FloatArray(832) { index ->
            if(".PNBRQKpnbrqk"[index%13]==labels[index/13]) 1f else 0f
        }
    }

    @Test fun surplusPawnDoesNotExplainRookAndQueenSwap() {
        val noisy=observation(exchange,'P')
        val original=noisy.copyOf()
        val guard=WorkingTypeConflict(exchange,listOf(noisy))
        assertTrue(guard.unsupported(alternative,HistoricalMoveGraph.colors(alternative)))
        val reply=position("Ne2 Bxe2 Qxe2 Rxc5")
        assertFalse(guard.unsupported(reply,HistoricalMoveGraph.colors(reply)))
        assertArrayEquals(original,noisy,0f)
    }

    @Test fun oneCompatibleAlternativeOrSingleTypeErrorKeepsTheRouteAvailable() {
        val colors=HistoricalMoveGraph.colors(alternative)
        val noisy=observation(exchange,'P')
        assertFalse(WorkingTypeConflict(exchange,listOf(noisy,observation(alternative))).unsupported(alternative,colors))
        assertFalse(WorkingTypeConflict(exchange,listOf(observation(exchange,'R'))).unsupported(alternative,colors))
        assertFalse(WorkingTypeConflict(exchange,listOf(observation(alternative,'P'))).unsupported(alternative,colors))
    }

    @Test fun repeatedPhantomDoesNotUndoTheExchangeOrBlockARealReply() {
        val beam=SpeculativeMoveBeam(start)
        for (san in listOf("","Ne2","Ne2 Bxe2","Ne2 Bxe2 Qxe2")) {
            repeat(2) { beam.observe(observation(position(san))) }
        }
        repeat(12) { beam.observe(observation(exchange,'P')) }
        assertEquals(listOf("Ne2","Bxe2","Qxe2"),beam.best())
        repeat(2) { beam.observe(observation(position("Ne2 Bxe2 Qxe2 Rxc5"))) }
        assertEquals(listOf("Ne2","Bxe2","Qxe2","Rxc5"),beam.best())
    }
}
