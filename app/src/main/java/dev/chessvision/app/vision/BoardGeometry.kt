package dev.chessvision.app.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sign
import kotlin.math.sqrt

/** Port of ChessCamRecorder v0.4.2 src/vision/board.ts (MIT, Copyright (c) 2026 ChessCam). */
data class Point(val x: Double, val y: Double)
data class Roi(val x: Double, val y: Double, val width: Double, val height: Double)
data class BoardFit(val corners: List<Point>, val inliers: Int, val sigma: Double)

object BoardGeometry {
    const val MIN_INLIERS = 40
    const val MAX_SIGMA = 0.6
    private const val INLIER_SIGMAS = 3.0
    private const val ITERATIONS = 10
    private const val CAUCHY_SCALE = 2.0
    private val centres = List(64) { Point((it % 8) + 0.5, (it / 8) + 0.5) }
    private val outer = listOf(Point(0.0, 0.0), Point(8.0, 0.0), Point(8.0, 8.0), Point(0.0, 8.0))

    fun convex(corners: List<Point>): Boolean {
        if (corners.size != 4) return false
        val turns = corners.indices.map { i ->
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]
            (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        }
        return turns.all { it > 0 } || turns.all { it < 0 }
    }

    fun goodFit(fit: BoardFit?): Boolean = fit != null && fit.inliers >= MIN_INLIERS &&
        fit.sigma <= MAX_SIGMA && convex(fit.corners)

    /** Android acquisition/tracking bounds; raw recorder goodFit remains unchanged. */
    fun inFrame(fit: BoardFit?, width: Int, height: Int): Boolean = goodFit(fit) &&
        fit!!.corners.all { it.x.isFinite() && it.y.isFinite() &&
            it.x in 0.0..(width - 1.0) && it.y in 0.0..(height - 1.0) }

    fun boundingBox(corners: List<Point>): Roi {
        val xs = corners.map { it.x }
        val ys = corners.map { it.y }
        val x = xs.min()
        val y = ys.min()
        return Roi(x, y, xs.max() - x, ys.max() - y)
    }

    fun boardDirection(corners: List<Point>): Point {
        val a8 = corners[0]
        val h8 = corners[1]
        val h1 = corners[2]
        val a1 = corners[3]
        val x = (a8.x + h8.x - h1.x - a1.x) / 2
        val y = (a8.y + h8.y - h1.y - a1.y) / 2
        val norm = hypot(x, y).takeIf { it != 0.0 } ?: 1.0
        return Point(x / norm, y / norm)
    }

    private fun multiply(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> =
        Array(a.size) { row -> DoubleArray(b[0].size) { col ->
            a[row].indices.sumOf { k -> a[row][k] * b[k][col] }
        } }

    private fun invert3(m: Array<DoubleArray>): Array<DoubleArray> {
        val (a, b, c) = m[0]
        val (d, e, f) = m[1]
        val (g, h, i) = m[2]
        val aa = e * i - f * h
        val bb = -(d * i - f * g)
        val cc = d * h - e * g
        val det = a * aa + b * bb + c * cc
        return arrayOf(
            doubleArrayOf(aa / det, -(b * i - c * h) / det, (b * f - c * e) / det),
            doubleArrayOf(bb / det, (a * i - c * g) / det, -(a * f - c * d) / det),
            doubleArrayOf(cc / det, -(a * h - b * g) / det, (a * e - b * d) / det),
        )
    }

    fun project(h: Array<DoubleArray>, point: Point): Point {
        val w = h[2][0] * point.x + h[2][1] * point.y + h[2][2]
        return Point(
            (h[0][0] * point.x + h[0][1] * point.y + h[0][2]) / w,
            (h[1][0] * point.x + h[1][1] * point.y + h[1][2]) / w,
        )
    }

    private fun normaliser(points: List<Point>): Array<DoubleArray> {
        val mx = points.sumOf { it.x } / points.size
        val my = points.sumOf { it.y } / points.size
        val mean = points.sumOf { hypot(it.x - mx, it.y - my) } / points.size
        val s = sqrt(2.0) / (mean.takeIf { it != 0.0 } ?: 1.0)
        return arrayOf(doubleArrayOf(s, 0.0, -s * mx), doubleArrayOf(0.0, s, -s * my), doubleArrayOf(0.0, 0.0, 1.0))
    }

    private fun smallestEigenvector(input: Array<DoubleArray>): DoubleArray {
        val n = input.size
        val a = Array(n) { input[it].copyOf() }
        val v = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }
        for (sweep in 0 until 50) {
            var off = 0.0
            for (p in 0 until n) for (q in p + 1 until n) off += a[p][q] * a[p][q]
            if (off < 1e-30) break
            for (p in 0 until n) for (q in p + 1 until n) {
                if (abs(a[p][q]) < 1e-300) continue
                val theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = sign(if (theta == 0.0) 1.0 else theta) /
                    (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val s = t * c
                for (k in 0 until n) {
                    val akp = a[k][p]
                    val akq = a[k][q]
                    a[k][p] = c * akp - s * akq
                    a[k][q] = s * akp + c * akq
                }
                for (k in 0 until n) {
                    val apk = a[p][k]
                    val aqk = a[q][k]
                    a[p][k] = c * apk - s * aqk
                    a[q][k] = s * apk + c * aqk
                }
                for (k in 0 until n) {
                    val vkp = v[k][p]
                    val vkq = v[k][q]
                    v[k][p] = c * vkp - s * vkq
                    v[k][q] = s * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (i in 1 until n) if (a[i][i] < a[best][best]) best = i
        return DoubleArray(n) { v[it][best] }
    }

    private fun weightedHomography(points: List<Point>, weights: DoubleArray): Array<DoubleArray> {
        val ta = normaliser(centres)
        val tb = normaliser(points)
        val ata = Array(9) { DoubleArray(9) }
        fun addRow(row: DoubleArray) {
            for (i in 0 until 9) for (j in i until 9) ata[i][j] += row[i] * row[j]
        }
        for (k in 0 until 64) {
            val board = project(ta, centres[k])
            val image = project(tb, points[k])
            val x = board.x
            val y = board.y
            val u = image.x
            val vv = image.y
            val w = weights[k]
            addRow(doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, -u).map { it * w }.toDoubleArray())
            addRow(doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -vv * x, -vv * y, -vv).map { it * w }.toDoubleArray())
        }
        for (i in 0 until 9) for (j in 0 until i) ata[i][j] = ata[j][i]
        val hv = smallestEigenvector(ata)
        val hn = arrayOf(hv.sliceArray(0..2), hv.sliceArray(3..5), hv.sliceArray(6..8))
        val h = multiply(multiply(invert3(tb), hn), ta)
        val scale = h[2][2]
        return Array(3) { row -> DoubleArray(3) { col -> h[row][col] / scale } }
    }

    /** Input positions are 64 × (x, y, sigma), in FEN order and normalized to the read rectangle. */
    fun fitBoard(positions: FloatArray, rect: Roi): BoardFit? {
        require(positions.size == 64 * 3)
        val scale = (rect.width + rect.height) / 2
        val points = List(64) { i ->
            Point(rect.x + positions[3 * i] * rect.width, rect.y + positions[3 * i + 1] * rect.height)
        }
        val sigmas = DoubleArray(64) { i -> max(positions[3 * i + 2] * scale, 1e-6) }
        if (points.any { !it.x.isFinite() || !it.y.isFinite() } || sigmas.any { !it.isFinite() }) return null
        var weights = DoubleArray(64) { 1 / sigmas[it] }
        var h = Array(3) { DoubleArray(3) }
        var residuals = DoubleArray(64)
        repeat(ITERATIONS) {
            h = weightedHomography(points, weights)
            residuals = DoubleArray(64) { k ->
                val projected = project(h, centres[k])
                hypot(projected.x - points[k].x, projected.y - points[k].y) / sigmas[k]
            }
            weights = DoubleArray(64) { k ->
                val ratio = residuals[k] / CAUCHY_SCALE
                (1 / sigmas[k]) / (1 + ratio * ratio)
            }
        }
        val corners = outer.map { project(h, it) }
        if (corners.any { !it.x.isFinite() || !it.y.isFinite() }) return null
        val side = corners.indices.sumOf { i ->
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            hypot(b.x - a.x, b.y - a.y)
        } / 32
        val sorted = sigmas.sorted()
        val sigma = (sorted[31] + sorted[32]) / 2 / side
        return BoardFit(corners, residuals.count { it < INLIER_SIGMAS }, sigma)
    }
}
