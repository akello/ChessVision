package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test

/** Mirrors board acquisition, motion and loss cases in ChessCamRecorder v0.4.2 autoCrop.test.ts. */
class AutoCropTest {
    @Test fun tightAcquisitionKeepsOriginalBoxAndDoesNotReplaceEstablishedCrop() {
        val crop = AutoCrop(1.4)
        val rough = fit(100.0, 120.0, size = 200.0, sigma = 0.9)
        assertEquals(Roi(100.0, 120.0, 200.0, 200.0), crop.proposeTight(rough, 480, 640))
        assertTrue(crop.propose(rough, 480, 640)!!.width > crop.proposeTight(rough, 480, 640)!!.width)
        assertNull(crop.proposeTight(rough.copy(sigma = 2.0), 480, 640))
        assertNull(crop.proposeTight(rough.copy(inliers = 20), 480, 640))
        crop.update(rough.copy(sigma = 0.3), 480, 640, 0)
        assertNull(crop.proposeTight(rough, 480, 640))
    }
    @Test fun wideReadKeepsCentreAndDoesNotGrowOnRepeatedFits() {
        val crop = AutoCrop(1.4)
        val board = fit(500.0, 300.0)
        val proposal = crop.propose(board, 1280, 720)!!
        crop.update(board, 1280, 720, 0)
        val base = crop.roi!!
        assertEquals(base.width * 1.4, crop.readRoi!!.width, 1e-9)
        assertEquals(base.x + base.width / 2, crop.readRoi!!.x + crop.readRoi!!.width / 2, 1e-9)
        assertEquals(proposal, crop.readRoi)
        repeat(20) { crop.update(board, 1280, 720, (it + 1) * 250L) }
        assertEquals(proposal, crop.readRoi)
        crop.update(null, 1280, 720, 9000)
        assertNull(crop.readRoi)
        crop.update(board, 1280, 720, 9250)
        assertEquals(proposal, crop.readRoi)
    }

    @Test fun wideReadFollowsMovedBoardWithoutCompoundingScale() {
        val crop = AutoCrop(1.4)
        crop.update(fit(500.0, 300.0), 1280, 720, 0)
        val initial = crop.readRoi!!
        repeat(3) { crop.update(fit(530.0, 300.0), 1280, 720, (it + 1) * 250L) }
        assertEquals(initial.x + 30, crop.readRoi!!.x, 1e-9)
        assertEquals(initial.width, crop.readRoi!!.width, 1e-9)
    }
    private fun fit(x: Double, y: Double, size: Double = 200.0, inliers: Int = 64, sigma: Double = 0.1) =
        BoardFit(listOf(Point(x, y), Point(x + size, y), Point(x + size, y + size), Point(x, y + size)), inliers, sigma)

    @Test fun acquiresCropButDoesNotUseWholeFrame() {
        val crop = AutoCrop()
        assertFalse(crop.update(fit(500.0, 300.0), 1280, 720, 0))
        assertEquals(AutoCrop.padBox(Roi(500.0, 300.0, 200.0, 200.0)), crop.roi)
        assertEquals(260.0, crop.roi!!.width, 1e-9)
    }

    @Test fun rejectsWeakAndCrossedFits() {
        val crop = AutoCrop()
        assertFalse(crop.update(null, 1280, 720, 0))
        assertFalse(crop.update(fit(500.0, 300.0, inliers = 20), 1280, 720, 250))
        assertFalse(crop.update(fit(500.0, 300.0, size = 10.0), 1280, 720, 500))
        assertFalse(crop.update(fit(500.0, 300.0, sigma = 3.2), 1280, 720, 750))
        val f = fit(500.0, 300.0)
        val crossed = f.copy(corners = listOf(f.corners[0], f.corners[2], f.corners[1], f.corners[3]))
        assertFalse(crop.update(crossed, 1280, 720, 1000))
        assertNull(crop.roi)
    }

    @Test fun movesCropAfterRepeatedDrift() {
        val crop = AutoCrop()
        crop.update(fit(500.0, 300.0), 1280, 720, 0)
        crop.update(fit(530.0, 300.0), 1280, 720, 250)
        crop.update(fit(530.0, 300.0), 1280, 720, 500)
        assertEquals(470.0, crop.roi!!.x, 1e-9)
        crop.update(fit(530.0, 300.0), 1280, 720, 750)
        assertEquals(AutoCrop.padBox(Roi(530.0, 300.0, 200.0, 200.0)), crop.roi)
    }

    @Test fun dropsLostBoardAndProposesWeakCrop() {
        val crop = AutoCrop()
        val rough = fit(500.0, 300.0, sigma = 1.2)
        assertNotNull(crop.propose(rough, 1280, 720))
        assertFalse(crop.update(rough, 1280, 720, 0))
        assertNull(crop.roi)
        crop.update(fit(500.0, 300.0), 1280, 720, 0)
        crop.update(null, 1280, 720, AutoCrop.LOST_MS - 250)
        assertNotNull(crop.roi)
        crop.update(null, 1280, 720, AutoCrop.LOST_MS + 250)
        assertNull(crop.roi)
    }
}
