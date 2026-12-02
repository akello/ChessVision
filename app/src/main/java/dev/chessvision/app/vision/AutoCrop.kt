package dev.chessvision.app.vision

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Port of ChessCamRecorder v0.4.2 src/vision/autoCrop.ts (MIT, Copyright (c) 2026 ChessCam). */
class AutoCrop(private val readScale: Double = 1.0) {
    init { require(readScale.isFinite() && readScale >= 1.0) }
    companion object {
        const val PAD = 0.15
        const val TOP_WIDTH_PAD = 0.25
        const val EDGE_GAP = 0.03
        const val MAX_SHIFT = 0.1
        const val MAX_SIZE_CHANGE = 1.2
        const val AVERAGE_FITS = 3
        const val LOST_MS = 3000L
        const val PROPOSE_SIGMA = 1.5

        fun padBox(box: Roi, pad: Double = PAD, topWidthPad: Double = TOP_WIDTH_PAD): Roi {
            val padTop = max(pad * box.height, topWidthPad * box.width)
            return Roi(
                box.x - pad * box.width,
                box.y - padTop,
                (1 + 2 * pad) * box.width,
                box.height + padTop + pad * box.height,
            )
        }

        private fun plausible(box: Roi, width: Int, height: Int): Boolean =
            listOf(box.x, box.y, box.width, box.height).all { it.isFinite() } &&
                box.width >= 32 && box.height >= 32 &&
                box.width <= 2 * width && box.height <= 2 * height

        private fun average(fits: List<BoardFit>): List<Point> = (0 until 4).map { i ->
            Point(fits.sumOf { it.corners[i].x } / fits.size, fits.sumOf { it.corners[i].y } / fits.size)
        }
    }

    var roi: Roi? = null
        private set
    // Keep tracking geometry in the upstream ROI; expand only the rectangle read by the model.
    val readRoi: Roi? get() = roi?.let(::expandForRead)

    private fun expandForRead(rect: Roi): Roi = Roi(
        rect.x - rect.width * (readScale - 1) / 2,
        rect.y - rect.height * (readScale - 1) / 2,
        rect.width * readScale, rect.height * readScale,
    )
    private var anchor: Roi? = null
    private val recent = ArrayDeque<BoardFit>()
    private var lastGood = 0L

    fun reset() {
        roi = null
        anchor = null
        recent.clear()
    }

    fun propose(fit: BoardFit?, width: Int, height: Int): Roi? {
        val box = acquisitionBox(fit, width, height) ?: return null
        return expandForRead(padBox(box))
    }

    /** Extra localization-only attempt: small/diagonal boards lose detail in a padded wide read.
     * Nano still uses its independently padded piece crop after a validated fit.
     */
    fun proposeTight(fit: BoardFit?, width: Int, height: Int): Roi? = acquisitionBox(fit, width, height)

    private fun acquisitionBox(fit: BoardFit?, width: Int, height: Int): Roi? {
        if (roi != null || fit == null || fit.inliers < BoardGeometry.MIN_INLIERS ||
            fit.sigma > PROPOSE_SIGMA || !BoardGeometry.convex(fit.corners)
        ) return null
        val box = BoardGeometry.boundingBox(fit.corners)
        return if (plausible(box, width, height)) box else null
    }

    /** Returns whether this cropped read can be passed to the piece tracker. */
    fun update(fit: BoardFit?, width: Int, height: Int, nowMs: Long): Boolean {
        val good = BoardGeometry.goodFit(fit) &&
            plausible(BoardGeometry.boundingBox(fit!!.corners), width, height)
        if (roi == null) {
            if (good) setCrop(fit!!.corners, nowMs)
            return false
        }
        if (!good) {
            if (nowMs - lastGood > LOST_MS) reset()
            return false
        }
        lastGood = nowMs
        recent.addLast(fit!!)
        while (recent.size > AVERAGE_FITS) recent.removeFirst()
        if (recent.size == AVERAGE_FITS) {
            val corners = average(recent.toList())
            if (drifted(corners)) setCrop(corners, nowMs)
        }
        return true
    }

    private fun setCrop(corners: List<Point>, nowMs: Long) {
        anchor = BoardGeometry.boundingBox(corners)
        roi = padBox(anchor!!)
        recent.clear()
        lastGood = nowMs
    }

    private fun drifted(corners: List<Point>): Boolean {
        val crop = roi!!
        val initial = anchor!!
        val box = BoardGeometry.boundingBox(corners)
        val gap = min(
            min((box.x - crop.x) / crop.width, (crop.x + crop.width - box.x - box.width) / crop.width),
            min((box.y - crop.y) / crop.height, (crop.y + crop.height - box.y - box.height) / crop.height),
        )
        val shift = hypot(
            box.x + box.width / 2 - initial.x - initial.width / 2,
            box.y + box.height / 2 - initial.y - initial.height / 2,
        ) / initial.width
        val size = box.width / initial.width
        return gap < EDGE_GAP || shift > MAX_SHIFT || size > MAX_SIZE_CHANGE || size < 1 / MAX_SIZE_CHANGE
    }
}
