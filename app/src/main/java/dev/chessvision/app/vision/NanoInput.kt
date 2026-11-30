package dev.chessvision.app.vision

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Float RGB resize with a separable antialiased triangle filter, then ImageNet CHW.
 * Matches the published Nano V6 contract's Pillow float-channel BILINEAR preprocessing.
 * No intermediate 8-bit resize/rounding. Verified against Pillow fixtures.
 */
object NanoInput {
    private data class Tap(val index: Int, val weight: Double)
    private fun taps(input: Int, output: Int): List<List<Tap>> {
        val scale = input.toDouble() / output
        val support = max(1.0, scale)
        return List(output) { out ->
            val center = (out + .5) * scale
            val start = max(0, floor(center - support).toInt())
            val end = minOf(input, ceil(center + support).toInt())
            val raw = (start until end).map { i -> Tap(i, max(0.0, 1 - abs((i + .5 - center) / support))) }
            val sum = raw.sumOf { it.weight }
            raw.map { it.copy(weight = it.weight / sum) }
        }
    }

    fun prepare(pixels: IntArray, width: Int, height: Int, size: Int = 384): FloatArray {
        require(width > 0 && height > 0 && size > 0 && pixels.size == width * height)
        val horizontal = taps(width, size)
        val vertical = taps(height, size)
        val intermediate = FloatArray(3 * height * size)
        for (channel in 0..2) for (y in 0 until height) for (x in 0 until size) {
            val shift = 16 - 8 * channel
            intermediate[(channel * height + y) * size + x] = horizontal[x].sumOf { tap ->
                (((pixels[y * width + tap.index] shr shift) and 255) / 255f).toDouble() * tap.weight
            }.toFloat()
        }
        val mean = floatArrayOf(.485f, .456f, .406f)
        val std = floatArrayOf(.229f, .224f, .225f)
        return FloatArray(3 * size * size) { index ->
            val channel = index / (size * size)
            val y = index / size % size
            val x = index % size
            val value = vertical[y].sumOf { tap ->
                intermediate[(channel * height + tap.index) * size + x].toDouble() * tap.weight
            }.toFloat()
            (value - mean[channel]) / std[channel]
        }
    }
}
