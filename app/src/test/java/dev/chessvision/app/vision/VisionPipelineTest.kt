package dev.chessvision.app.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionPipelineTest {
    @Test fun decodesModelClassesInFenOrder() {
        val expected = "rnbqkbnrpppppppp................................PPPPPPPPRNBQKBNR"
        val symbols = ".PNBRQKpnbrqk"
        val classes = FloatArray(64 * 13)
        expected.forEachIndexed { square, piece ->
            classes[square * 13 + symbols.indexOf(piece)] = 1f
        }
        val candidate = VisionPipeline.decodeCandidate(classes)
        assertEquals(expected, candidate.squaresFenOrder)
        assertEquals("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR", candidate.piecePlacement)
    }
}
