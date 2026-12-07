package dev.chessvision.app.camera

import kotlin.math.abs

/** Selects camera images before inference can drop them. No chess probabilities enter this policy. */
class FrameSamplePolicy {
    private var previous: IntArray? = null
    private var lastStored = -1L
    private var denseUntil = -1L

    fun accept(elapsedMs: Long, gray: IntArray): Boolean {
        require(gray.size == 256)
        val old = previous
        val changed = old == null || old.indices.sumOf { abs(gray[it] - old[it]).toDouble() } / gray.size >= 3.0
        previous = gray.copyOf()
        if (changed) denseUntil = elapsedMs + 1_500
        val keep = lastStored < 0 || elapsedMs <= denseUntil || elapsedMs - lastStored >= 1_000
        if (keep) lastStored = elapsedMs
        return keep
    }
}
