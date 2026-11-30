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

    @Test fun testLargeDisplacementIsRejectedInsteadOfUsingStaleCrop() {
        val original = board()
        val moved = board(60f, 0f)
        try {
            VisualBoardTracker().use { tracker ->
                assertNotNull(tracker.resolve(original, fit, 0))
                assertNull(tracker.resolve(moved, null, 1000))
                assertNull(tracker.resolve(moved, fit.copy(sigma = 0.9), 10_000))
                val movedFit = fit.copy(corners = fit.corners.map { Point(it.x + 60, it.y) })
                assertNotNull(tracker.resolve(moved, movedFit, 10_500))
                assertEquals("model-anchor", tracker.source)
            }
        } finally { original.recycle(); moved.recycle() }
    }
}
