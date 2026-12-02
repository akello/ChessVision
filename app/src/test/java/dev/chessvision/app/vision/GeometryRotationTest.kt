package dev.chessvision.app.vision

import org.junit.Assert.*
import org.junit.Test

class GeometryRotationTest {
    @Test fun mapsAllQuarterTurnsBackInNonSquareImages() {
        val fit = BoardFit(listOf(Point(20.0,30.0),Point(300.0,40.0),
            Point(320.0,500.0),Point(10.0,510.0)), 53, 0.4)
        for (turn in listOf(0,90,180,270)) {
            val rotated = fit.copy(corners = fit.corners.map { p -> when (turn) {
                90 -> Point(640-p.y, p.x)
                180 -> Point(480-p.x, 640-p.y)
                270 -> Point(p.y, 480-p.x)
                else -> p
            } })
            assertEquals(fit, GeometryRotation.toUpright(rotated, turn, 480, 640))
        }
    }
}
