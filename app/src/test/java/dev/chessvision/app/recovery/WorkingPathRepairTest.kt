package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory
import org.junit.Test
import org.junit.Assert.*

class WorkingPathRepairTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun probabilities(fen:String)=HistoryRecovery.labels(fen).let { labels ->
        FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
    }
    @Test fun searchesLegalPathsWithoutInventingCapturedMaterial() {
        val anchor=GameHistory.replay(start,"e4 d5 exd5 Qxd5").fen
        val result=WorkingPathRepair().search(anchor,listOf(WorkingPathRepair.Observation(1,1,listOf(probabilities(start)))))
        assertTrue(result.paths.isEmpty());assertFalse(result.cutoff)
    }
    @Test fun cutoffCannotBeMistakenForACompleteRepair() {
        val target=GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen
        val p=probabilities(target);val original=p.copyOf()
        val result=WorkingPathRepair(maxNodes=1).search(start,listOf(WorkingPathRepair.Observation(1,1,listOf(p))))
        assertTrue(result.cutoff);assertTrue(result.paths.isEmpty());assertArrayEquals(original,p,0f)
    }
    @Test fun laterFramesDisfavorTheWrongKingRoute() {
        val anchor="6k1/8/8/8/8/8/8/R3K3 w - - 0 1"
        val correct=listOf(anchor,GameHistory.replay(anchor,"Ra2").fen,GameHistory.replay(anchor,"Ra2 Kh7").fen)
        val falseRoute=listOf(anchor,GameHistory.replay(anchor,"Kd2").fen,GameHistory.replay(anchor,"Kd2 Kh7").fen)
        val frames=(correct+correct.last()).mapIndexed { i,fen -> WorkingPathRepair.Observation(i.toLong(),i*1000L,listOf(probabilities(fen))) }
        assertTrue(WorkingPathRepair.alignmentCost(correct,frames)<WorkingPathRepair.alignmentCost(falseRoute,frames))
    }
    @Test fun singleMissingPieceTriggersReviewEvenWhenTotalErrorLooksSmall() {
        val p=probabilities(start)
        val square=48 // a2, in a8..h1 tensor order
        for(label in 0..12) p[square*13+label]=if(label==0) 1f else 0f
        assertEquals(1.0,WorkingPathRepair.cost(start,listOf(p)),0.0)
        assertTrue(WorkingPathRepair.strongConflict(start,listOf(p)))
        assertFalse(WorkingPathRepair.strongConflict(start,listOf(p,probabilities(start))))
    }
    @Test fun conflictDetectionDoesNotMergeDifferentCropsIntoOneBoard() {
        val a=probabilities(start);val b=a.copyOf()
        for(label in 0..12) {
            a[48*13+label]=if(label==0) 1f else 0f
            b[49*13+label]=if(label==0) 1f else 0f
        }
        assertTrue(WorkingPathRepair.strongConflict(start,listOf(a,b)))
        assertFalse(WorkingPathRepair.strongConflict(start,emptyList()))
    }
    @Test fun unobservedKnightRoundTripsAreNotUsedToFillAHistoricalGap() {
        val route=listOf("Nf3","Nf6","Ng1","Ng8")
        assertFalse(WorkingPathRepair.observedDetours(start,route,emptyList()))
        val seen=GameHistory.replay(start,"Nf3 Nf6").fen
        assertTrue(WorkingPathRepair.observedDetours(start,route,
            listOf(WorkingPathRepair.Observation(1,1000,listOf(probabilities(seen))))))
    }
    @Test fun castlingMovesBothPieceIdentitiesBeforeTheRookContinues() {
        val anchor=GameHistory.replay(start,"Nf3 Nf6 g3 g6 Bg2 Bg7").fen
        assertTrue(WorkingPathRepair.observedDetours(anchor,listOf("O-O","O-O","Re1"),emptyList()))
    }
}
