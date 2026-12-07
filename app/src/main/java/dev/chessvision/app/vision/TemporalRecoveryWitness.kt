package dev.chessvision.app.vision

import kotlin.math.hypot

/** A legal two-ply endpoint seen through different piece inputs on different fresh images.
 * Stores only the endpoint key, input name, time and board corners; no image or probability. */
internal class TemporalRecoveryWitness(
    private val maxGapMs: Long = 3_000,
    private val minSeparationMs: Long = 150,
    private val maxCornerShift: Double = .04,
) {
    private data class Vote(val key: String, val source: String, val atMs: Long, val corners: List<Point>)
    private val votes = mutableListOf<Vote>()
    private var lastAtMs: Long? = null

    fun clear() { votes.clear(); lastAtMs = null }

    fun observe(key: String, source: String, atMs: Long, fit: BoardFit): Boolean {
        if (lastAtMs?.let { atMs <= it } == true) clear()
        lastAtMs = atMs
        votes.removeAll { atMs - it.atMs > maxGapMs }
        if (votes.any { it.key != key || !sameBoard(it.corners, fit.corners) }) votes.clear()
        val supported = votes.any { it.source != source && atMs - it.atMs in minSeparationMs..maxGapMs }
        votes.removeAll { it.source == source }
        votes += Vote(key, source, atMs, fit.corners.toList())
        return supported
    }

    private fun sameBoard(previous: List<Point>, current: List<Point>): Boolean {
        if (previous.size != 4 || current.size != 4) return false
        val side = previous.indices.minOf { i ->
            val next = (i + 1) % 4
            hypot(previous[i].x - previous[next].x, previous[i].y - previous[next].y)
        }
        return side > 0 && previous.indices.all { i ->
            hypot(previous[i].x - current[i].x, previous[i].y - current[i].y) <= side * maxCornerShift
        }
    }
}
