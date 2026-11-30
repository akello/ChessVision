package dev.chessvision.app.vision

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class NanoInputTest {
    @Test fun matchesPillowFloatAntialiasedResizeForDownUpAndMixedScales() {
        for ((width,height) in listOf(19 to 11, 5 to 3, 19 to 3)) {
            val pixels = IntArray(width * height) { i ->
                val x = i % width; val y = i / width
                (255 shl 24) or (((x*43+y*17)%256) shl 16) or (((x*13+y*61)%256) shl 8) or ((x*71+y*7)%256)
            }
            val bytes = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/nano-resize-${width}x${height}.f32.gz"))).use { it.readBytes() }
            val expected = FloatArray(3*7*7)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(expected)
            assertArrayEquals("${width}x${height}", expected, NanoInput.prepare(pixels,width,height,7), 3e-6f)
        }
    }
}
