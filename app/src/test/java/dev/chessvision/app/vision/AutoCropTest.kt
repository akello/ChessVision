package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test

/** Mirrors board acquisition, motion and loss cases in ChessCamRecorder v0.4.2 autoCrop.test.ts. */
class AutoCropTest {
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
