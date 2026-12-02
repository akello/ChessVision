package dev.chessvision.app.vision

/** Inverse of Android's clockwise quarter-turn bitmap transform, in image-edge coordinates. */
object GeometryRotation {
    fun toUpright(fit: BoardFit, clockwise: Int, width: Int, height: Int): BoardFit {
        require(clockwise in listOf(0, 90, 180, 270))
        return fit.copy(corners = fit.corners.map { p ->
            when (clockwise) {
                90 -> Point(p.y, height - p.x)
                180 -> Point(width - p.x, height - p.y)
                270 -> Point(width - p.y, p.x)
                else -> p
            }
        })
    }
}
