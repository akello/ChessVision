package dev.chessvision.app.video

import dev.chessvision.app.data.HistoryRevisionRow
import dev.chessvision.app.data.VideoAnalysisRow
import org.junit.Assert.*
import org.junit.Test

class WorkingMeasurementsTest {
    private val old=VideoAnalysisRow("a","game","clip","hash",100,20,30,"fen","e4",null,
        "*",false,1,"run:time:300:false","CANCELLED")
    private val fresh=old.copy(id="b",basisMoves="e4 e5",revisions=2,state="RUNNING")
    private val append=HistoryRevisionRow("id","game","run",32,"RECOVERY_OBSERVED_V3 issue=x",
        "e4","e4 e5",null,null,"*")

    @Test fun reuseMeasurementsAcrossOneAutomaticAppendOnly() {
        assertTrue(compatibleMeasurements(old,old.copy(id="b"),null))
        assertTrue(compatibleMeasurements(old,fresh,append))
        assertTrue(compatibleMeasurements(old.copy(basisResult="1/2-1/2"),fresh,append))
        assertFalse(compatibleMeasurements(old,fresh,null))
        assertFalse(compatibleMeasurements(old,fresh,append.copy(origin="MANUAL_REVIEW_V1")))
        assertFalse(compatibleMeasurements(old,fresh.copy(revisions=3),append))
        assertFalse(compatibleMeasurements(old,fresh.copy(basisMoves="d4 d5"),append.copy(afterMoves="d4 d5")))
        assertFalse(compatibleMeasurements(old,fresh,append.copy(beforeMoves="")))
        assertFalse(compatibleMeasurements(old,fresh,append.copy(afterCandidate="Nf3")))
        assertFalse(compatibleMeasurements(old,fresh.copy(basisFinished=true),append))
    }

    @Test fun deferredDecisionStillAllowsExactlyOneAutomaticAppend() {
        val v4=append.copy(origin="RECOVERY_OBSERVED_V4 issue=x deferredMs=3500-e5")
        assertTrue(compatibleMeasurements(old,fresh,v4))
        assertFalse(compatibleMeasurements(old,fresh.copy(revisions=3),v4))
        assertFalse(compatibleMeasurements(old,fresh,v4.copy(beforeMoves="d4")))
        assertFalse(compatibleMeasurements(old,fresh,v4.copy(origin="RECOVERY_OBSERVED_V40 issue=x")))
    }

    @Test fun measurementsCannotCrossClipsJournalsOrPositions() {
        for(other in listOf(old.copy(gameId="other"),old.copy(sha256="changed"),
            old.copy(fileName="other"),old.copy(fileSize=120),old.copy(startFen="different"),
            old.copy(journalBoundary="other"),old.copy(basisCandidate="e5"),
            old.copy(basisFinished=true))) {
            assertFalse(compatibleMeasurements(other,fresh,append))
            assertFalse(compatibleMeasurements(other,old.copy(id="b"),null))
        }
    }
}
