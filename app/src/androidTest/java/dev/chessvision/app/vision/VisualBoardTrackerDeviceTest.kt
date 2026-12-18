package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.*
import org.junit.Test

/** Exercises the bundled native LK/RANSAC on the device, not mocked geometry outputs. */
class VisualBoardTrackerDeviceTest {
    private val fit = BoardFit(listOf(Point(60.0, 60.0), Point(420.0, 60.0),
        Point(420.0, 420.0), Point(60.0, 420.0)), 64, 0.3)

    private fun board(dx: Float = 0f, dy: Float = 0f): Bitmap {
        val image = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.GRAY)
        canvas.translate(dx, dy)
        val paint = Paint()
        for (r in 0..7) for (c in 0..7) {
            paint.color = if ((r + c) % 2 == 0) Color.LTGRAY else Color.DKGRAY
            canvas.drawRect(60f + c * 45, 60f + r * 45, 105f + c * 45, 105f + r * 45, paint)
            // Deterministic non-periodic marks prevent an uninformative checkerboard-only fixture.
            paint.color = if ((r + c) % 2 == 0) Color.BLACK else Color.WHITE
            canvas.drawCircle(71f + c * 45 + (r * 7 + c * 3) % 19,
                73f + r * 45 + (r * 3 + c * 5) % 17, 3f + (r + c * 2) % 5, paint)
        }
        return image
    }

    @Test fun testTracksFreshFramesThroughProlongedModelFailureAndSmallCameraMotion() {
        val original = board()
        val shifted = board(7f, 5f)
        try {
            VisualBoardTracker().use { tracker ->
                assertNotNull(tracker.resolve(original, fit, 0))
                for (i in 1..20) {
                    val result = tracker.resolve(shifted, fit.copy(sigma = 0.85), i * 1000L)
                    assertNotNull("Model failure at second $i must use image evidence", result)
                    assertEquals("optical-flow", tracker.source)
                    assertEquals(67.0, result!!.corners[0].x, 1.5)
                    assertEquals(65.0, result.corners[0].y, 1.5)
                }
            }
        } finally { original.recycle(); shifted.recycle() }
    }

    @Test fun testLongOcclusionRecoversOnlyAfterFreshVisualMatchDespiteWeakModel() {
        val original = board()
        val covered = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            VisualBoardTracker().use { tracker ->
                assertNotNull(tracker.resolve(original, fit, 0))
                assertNull(tracker.resolve(covered, null, 500))
                assertNull(tracker.resolve(covered, null, 4000))
                assertNull(tracker.resolve(covered, fit.copy(sigma = 0.9), 50_000))
                assertEquals("lost", tracker.source)
                assertNotNull(tracker.resolve(original, fit.copy(sigma = 0.9), 50_500))
                assertEquals("optical-flow", tracker.source)
                assertNull(tracker.resolve(covered, null, 51_000))
            }
        } finally { original.recycle(); covered.recycle() }
    }

    @Test fun historicalTranslationRequiresNewImageEvidence() {
        val original=board()
        val moved=board(42f,17f)
        val hidden=Bitmap.createBitmap(480,480,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            VisualBoardTracker(historical=true).use { tracker ->
                assertNotNull(tracker.resolve(original,fit,0))
                assertNull(tracker.resolve(hidden,null,1000))
                val measured=tracker.resolve(moved,null,2000)
                assertNotNull(tracker.diagnostic,measured)
                assertEquals("historical-orb-grid",tracker.source)
                assertEquals(102.0,measured!!.corners.first().x,3.0)
                assertNull(tracker.resolve(hidden,null,3000))
            }
        } finally { original.recycle();moved.recycle();hidden.recycle() }
    }

    @Test fun testLargeDisplacementIsRejectedInsteadOfUsingStaleCrop() {
        val original = board()
        // Keep the entire moved board inside the image: x=480 is outside the pixel domain.
        // 45 px still exceeds the 36 px motion allowance, requiring model reacquisition.
        val moved = board(45f, 0f)
        try {
            VisualBoardTracker().use { tracker ->
                assertNotNull(tracker.resolve(original, fit, 0))
                assertNull(tracker.resolve(moved, null, 1000))
                assertNull(tracker.resolve(moved, fit.copy(sigma = 0.9), 10_000))
                val movedFit = fit.copy(corners = fit.corners.map { Point(it.x + 45, it.y) })
                assertNotNull(tracker.resolve(moved, movedFit, 10_500))
                assertEquals("model-anchor", tracker.source)
            }
        } finally { original.recycle(); moved.recycle() }
    }
    @Test fun statisticallyGoodOutsideContourAndTexturedNonBoardCannotSeedTracking() {
        val real = board()
        val texture = Bitmap.createBitmap(480,480,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(texture);canvas.drawColor(Color.GRAY)
        val paint=Paint().apply { color=Color.WHITE }
        for(r in 0..15) for(c in 0..15) canvas.drawCircle(15f+c*29,15f+r*29,4f,paint)
        try {
            VisualBoardTracker().use { tracker ->
                val outside=fit.copy(corners=listOf(Point(-10.58,60.0),Point(420.0,60.0),Point(420.0,420.0),Point(60.0,420.0)))
                assertTrue(BoardGeometry.goodFit(outside))
                assertNull(tracker.resolve(real,outside,0))
                assertNull(tracker.resolve(texture,fit,4000))
                assertNotNull(tracker.resolve(real,fit,8000))
                assertNull(tracker.resolve(texture,null,12000))
            }
        } finally { real.recycle();texture.recycle() }
    }

}
