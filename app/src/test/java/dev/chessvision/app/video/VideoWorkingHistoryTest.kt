package dev.chessvision.app.video

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class VideoWorkingHistoryTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun frame(sequence:Long,sans:String):RecoveryFrame {
        val labels=HistoryRecovery.labels(GameHistory.replay(start,sans).fen)
        val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        val input=MeasuredInput("video","lite-crop","optical-flow",.2,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        return RecoveryFrame(sequence,sequence*1000,sequence*1_000_000_000,listOf(input),"pass")
    }
    @Test fun continuesPastCheckpointWithoutPromotingItToConfirmedHistory() {
        val checkpoint="e4 e5"
        val working=VideoWorkingHistory(GameHistory.replay(start,checkpoint).fen)
        working.accept(frame(3,"e4 e5 Nf3"))
        assertTrue(working.best().isEmpty())
        working.accept(frame(4,"e4 e5 Nf3"))
        assertEquals(listOf("Nf3"),working.best())
        assertEquals(1,working.updates)
        (5L..20L).forEach { working.accept(frame(it,"e4 e5 Nf3")) }
        assertEquals("Unchanged video must not expand the beam every few seconds",1,working.updates)
    }
}
