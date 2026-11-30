package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test

class VisualBoardPolicyTest {
    private val corners = listOf(Point(50.0, 50.0), Point(450.0, 50.0), Point(450.0, 450.0), Point(50.0, 450.0))
    @Test fun rejectsSingleRegionAndNonFiniteGeometry() {
        assertFalse(VisualBoardTracker.distributed(List(100) { Point(100.0, 100.0) }, corners))
        assertFalse(VisualBoardTracker.safeMotion(corners, corners.map { Point(Double.NaN, it.y) }, 500, 500))
    }
    @Test fun requiresSmallMotionWithoutCornerOrderChanges() {
        assertTrue(VisualBoardTracker.safeMotion(corners, corners.map { Point(it.x + 5, it.y + 3) }, 500, 500))
        assertFalse(VisualBoardTracker.safeMotion(corners, corners.drop(1) + corners.first(), 500, 500))
        assertFalse(VisualBoardTracker.safeMotion(corners, corners.map { Point(it.x + 50, it.y) }, 500, 500))
    }
}
