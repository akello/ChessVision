package dev.chessvision.app.camera

import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.Point
import org.junit.Assert.*
import org.junit.Test

class BoardSetupCheckTest {
    private val fit=BoardFit(listOf(Point(80.0,100.0),Point(400.0,100.0),Point(400.0,500.0),Point(80.0,500.0)),64,.2)
    private fun feed(check:BoardSetupCheck,time:Long,board:BoardFit?=fit,matches:Boolean=true,stamp:Long=(time+1)*1_000_000)=
        check.observe(time,stamp,board,480,640,matches)
    private fun baseline(check:BoardSetupCheck,from:Long=0) { for(t in from..from+10_000 step 500) feed(check,t) }
    private fun ready():BoardSetupCheck {
        val c=BoardSetupCheck();baseline(c)
        c.beginOcclusion(10_000)
        for(t in 10_500L..12_500L step 500) feed(c,t,null,false)
        assertEquals(BoardSetupCheck.Stage.UNCOVER,c.state.stage)
        baseline(c,13_000)
        assertTrue(c.state.canStart(23_000));return c
    }
    @Test fun startNeedsStableBoardOcclusionAndFreshReacquisition() {
        val c=BoardSetupCheck();baseline(c)
        assertEquals(BoardSetupCheck.Stage.AWAIT_OCCLUSION,c.state.stage)
        assertFalse(c.state.canStart(10_000))
        val passed=ready();assertTrue(passed.state.canStart(24_000));assertFalse(passed.state.canStart(26_001))
    }
    @Test fun oneFrameOrLatchedPositionMatchNeverPasses() {
        val c=BoardSetupCheck();feed(c,0);feed(c,11_000)
        assertFalse(c.state.canStart(11_000));assertEquals(BoardSetupCheck.Problem.FRAME_GAP,c.state.problem)
        baseline(c,12_000);feed(c,22_500,matches=false)
        assertEquals(BoardSetupCheck.Stage.STABILIZING,c.state.stage)
        assertEquals(BoardSetupCheck.Problem.POSITION,c.state.problem)
    }
    @Test fun lostFramesAndDuplicateImagesInvalidatePreviousPass() {
        val c=ready();feed(c,23_500,stamp=23_001_000_000)
        assertEquals(BoardSetupCheck.Problem.FRAME_GAP,c.state.problem)
        assertFalse(c.state.canStart(23_500))
        val d=ready();feed(d,26_001)
        assertEquals(BoardSetupCheck.Stage.STABILIZING,d.state.stage)
    }
    @Test fun wrongPositionAfterCoverDoesNotCountAsRecovered() {
        val c=BoardSetupCheck();baseline(c)
        c.beginOcclusion(10_000)
        for(t in 10_500L..12_500L step 500) feed(c,t,null,false)
        feed(c,13_000,matches=false)
        assertEquals(BoardSetupCheck.Problem.POSITION,c.state.problem)
        assertFalse(c.state.canStart(13_000))
    }
    @Test fun cameraMovementRequiresTheEntireCheckAgain() {
        val c=ready();feed(c,23_500,fit.copy(corners=fit.corners.map { Point(it.x+20,it.y) }))
        assertEquals(BoardSetupCheck.Problem.MOVING,c.state.problem)
        assertFalse(c.state.canStart(23_500))
    }
    @Test fun boundsSizeAndPerspectiveHaveActionableFailures() {
        val c=BoardSetupCheck()
        feed(c,0,fit.copy(corners=fit.corners.map { Point(it.x-80,it.y) }))
        assertEquals(BoardSetupCheck.Problem.EDGE,c.state.problem)
        feed(c,500,fit.copy(corners=fit.corners.map { Point(it.x/4+100,it.y/4+100) }))
        assertEquals(BoardSetupCheck.Problem.TOO_SMALL,c.state.problem)
        val oblique=fit.copy(corners=listOf(Point(170.0,80.0),Point(310.0,80.0),Point(450.0,560.0),Point(30.0,560.0)))
        feed(c,1000,oblique)
        assertEquals(BoardSetupCheck.Problem.PERSPECTIVE,c.state.problem)
    }
    @Test fun ordinaryBriefLossCannotCompleteDeliberateOcclusionTest() {
        val c=BoardSetupCheck();baseline(c)
        c.beginOcclusion(10_000)
        feed(c,10_500,null,false);feed(c,11_000)
        assertEquals(BoardSetupCheck.Stage.COVER,c.state.stage)
        assertFalse(c.state.canStart(11_000))
    }
    @Test fun accidentalLossCannotImpersonateTheUserOcclusionCheck() {
        val c=BoardSetupCheck();baseline(c)
        for(t in 10_500L..12_500L step 500) feed(c,t,null,false)
        baseline(c,13_000)
        assertEquals(BoardSetupCheck.Stage.AWAIT_OCCLUSION,c.state.stage)
        assertFalse(c.state.canStart(23_000))
        c.beginOcclusion(26_001) // Expired observations cannot arm the check either.
        assertEquals(BoardSetupCheck.Stage.AWAIT_OCCLUSION,c.state.stage)
    }
}
