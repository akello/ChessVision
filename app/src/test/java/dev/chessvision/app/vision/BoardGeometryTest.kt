package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot

/** Mirrors the deterministic cases in ChessCamRecorder v0.4.2 board.test.ts. */
class BoardGeometryTest {
    private val h = arrayOf(
        doubleArrayOf(60.0, 18.0, 400.0),
        doubleArrayOf(0.0, 30.0, 250.0),
        doubleArrayOf(0.0, 0.04, 1.0),
    )
    private val rect = Roi(300.0, 150.0, 600.0, 500.0)

    private fun positions(sigma: Float = 0.01f): FloatArray = FloatArray(64 * 3).also { out ->
        for (i in 0 until 64) {
            val p = BoardGeometry.project(h, Point((i % 8) + 0.5, (i / 8) + 0.5))
            out[3 * i] = ((p.x - rect.x) / rect.width).toFloat()
            out[3 * i + 1] = ((p.y - rect.y) / rect.height).toFloat()
            out[3 * i + 2] = sigma
        }
    }

    private fun assertCorners(fit: BoardFit, tolerance: Double) {
        val outer = listOf(Point(0.0, 0.0), Point(8.0, 0.0), Point(8.0, 8.0), Point(0.0, 8.0))
        for (i in 0 until 4) {
            val expected = BoardGeometry.project(h, outer[i])
            val actual = fit.corners[i]
            assertTrue(hypot(actual.x - expected.x, actual.y - expected.y) < tolerance)
        }
    }

    @Test fun findsPerspectiveBoard() {
        val fit = BoardGeometry.fitBoard(positions(), rect)!!
        assertEquals(64, fit.inliers)
        assertCorners(fit, 0.05)
        assertTrue(fit.sigma > 0.05 && fit.sigma < 0.2)
        assertTrue(BoardGeometry.goodFit(fit))
    }

    @Test fun rejectsUncertainBoard() {
        val fit = BoardGeometry.fitBoard(positions(0.3f), rect)!!
        assertEquals(64, fit.inliers)
        assertFalse(BoardGeometry.goodFit(fit))
    }

    @Test fun toleratesOccludedSquares() {
        val values = positions()
        for (i in listOf(3, 10, 17, 30, 41, 42, 50, 63)) {
            values[3 * i] += 0.2f
            values[3 * i + 1] -= 0.15f
        }
        val fit = BoardGeometry.fitBoard(values, rect)!!
        assertEquals(56, fit.inliers)
        assertCorners(fit, 1.0)
    }

    @Test fun rejectsRandomAndNonfinitePositions() {
        var seed = 1L
        val random = FloatArray(64 * 3) { k ->
            if (k % 3 == 2) 0.005f else {
                seed = seed * 16807 % 2147483647
                (seed.toDouble() / 2147483647).toFloat()
            }
        }
        assertTrue((BoardGeometry.fitBoard(random, rect)?.inliers ?: 0) < 20)
        val values = positions()
        values[5] = Float.NaN
        assertNull(BoardGeometry.fitBoard(values, rect))
    }

    @Test fun boxesAndPointsToRankEight() {
        val corners = listOf(Point(100.0, 50.0), Point(300.0, 60.0), Point(320.0, 260.0), Point(90.0, 240.0))
        assertEquals(Roi(90.0, 50.0, 230.0, 210.0), BoardGeometry.boundingBox(corners))
        assertTrue(BoardGeometry.boardDirection(corners).y < -0.99)
    }
}
