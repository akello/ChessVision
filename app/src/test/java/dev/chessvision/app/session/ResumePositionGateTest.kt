package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.game.BeamMoveTracker
import org.junit.Assert.*
import org.junit.Test

class ResumePositionGateTest {
    private fun snapshot(san:String)=GameHistory.replay(BayesianMoveTracker.START_FEN,san)
    private fun p(fen:String):FloatArray {
        val result=FloatArray(832){.0001f};var index=0
        for(c in fen.substringBefore(' ')) when {
            c=='/' -> Unit
            c.isDigit() -> repeat(c.digitToInt()){result[index++*13]=.9988f}
            else -> result[index++*13+".PNBRQKpnbrqk".indexOf(c)]=.9988f
        }
        return result
    }
    @Test fun historicalRebaseNeedsFreshStableLegalContinuation() {
        val saved=snapshot("e4 d5 exd5 Qxd5 Nc3 Qxg2")
        val current=p(snapshot("e4 d5 exd5 Qxd5 Nc3 Qxg2 Bxg2").fen)
        val gate=ResumePositionGate(saved,allowLegalContinuation=true)
        assertTrue(gate.accepts(current))
        assertFalse(ResumePositionGate(saved).accepts(current))
        assertFalse(gate.observe(current,0));assertFalse(gate.observe(current,250))
        assertFalse(gate.observe(null,400));assertFalse(gate.observe(current,500))
        assertFalse(gate.observe(current,750));assertTrue(gate.observe(current,1000))
        val illegal=current.copyOf().apply { this[0]=0f;this[1]=1f }
        assertFalse(ResumePositionGate(saved,true).accepts(illegal))
        assertEquals(listOf("e4","d5","exd5","Qxd5","Nc3","Qxg2"),GameHistory.sans(saved.moves))
    }
    @Test fun savedCandidateMayMatchPhysicalBoardButNeverBecomesConfirmedByRestore() {
        val saved=snapshot("e4").copy(provisionalSan="e5")
        val gate=ResumePositionGate(saved);val board=p(snapshot("e4 e5").fen)
        assertFalse(gate.observe(board,0));assertFalse(gate.observe(board,250));assertTrue(gate.observe(board,500))
        assertEquals(snapshot("e4").fen,saved.fen)
        assertEquals("e5",saved.provisionalSan)
    }
    @Test fun unchangedOrRotatedBoardMatchesOnlyAfterDistinctFreshFrames() {
        val saved=snapshot("e4 e5");val original=p(saved.fen)
        val rotated=FloatArray(832){original[(63-it/13)*13+it%13]}
        val gate=ResumePositionGate(saved)
        repeat(5){assertFalse(gate.observe(rotated,0))}
        assertFalse(gate.observe(rotated,250));assertTrue(gate.observe(rotated,500))
    }
    @Test fun unseenMovesWrongBoardMissingAndLongGapCannotResume() {
        val saved=snapshot("e4").copy(provisionalSan="e5");val gate=ResumePositionGate(saved)
        repeat(4){assertFalse(gate.observe(p(snapshot("e4 e5 Nf3").fen),it*500L))}
        val good=p(saved.fen)
        assertFalse(gate.observe(good,3000));assertFalse(gate.observe(good,3500))
        assertFalse(gate.observe(null,3600));assertFalse(gate.observe(good,3700))
        assertFalse(gate.observe(good,8000));assertFalse(gate.observe(good,8500));assertTrue(gate.observe(good,9000))
    }
    @Test fun customStartingFenRestoresChessStateIncludingRights() {
        val fen="4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1"
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true,startFen=fen)
        tracker.replaceMoves("exd6 Kd7")
        assertEquals(GameHistory.replay(fen,"exd6 Kd7").fen,tracker.snapshot().fen)
    }
}
