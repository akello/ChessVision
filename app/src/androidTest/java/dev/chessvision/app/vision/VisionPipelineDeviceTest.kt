package dev.chessvision.app.vision

import android.graphics.Bitmap
import org.junit.Assert.*
import org.junit.Test

class VisionPipelineDeviceTest {
    @Test fun usesValidatedGeometryAndExpiresRoiWhenObservationsAreMissing() {
        val fit = BoardFit(listOf(Point(50.0, 50.0), Point(350.0, 50.0),
            Point(350.0, 350.0), Point(50.0, 350.0)), 64, 0.3)
        var available = true
        val classifier = object : FrameClassifier {
            override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?): ChessQObservation =
                ChessQObservation(FloatArray(832) { if (available) 1f / 13 else Float.NaN },
                    FloatArray(128), FloatArray(192) { Float.NaN }, 1.0,
                    Roi(0.0, 0.0, 400.0, 400.0), 400, 400,
                    effectiveFit = if (available) fit else null,
                    geometrySource = if (available) "optical-flow" else "lost")
            override fun close() = Unit
        }
        val image = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        try {
            val pipeline = VisionPipeline(classifier)
            val first = pipeline.analyze(image, 0, 0)
            assertNotNull("Valid optical fit must not be replaced by bad raw model geometry", first.probabilities)
            assertTrue(first.cropActive)
            available = false
            val missing = pipeline.analyze(image, 0, 500)
            assertNull(missing.probabilities)
            assertTrue(missing.cropActive)
            assertFalse("NaN early return must expire the stale search ROI", pipeline.analyze(image, 0, 3500).cropActive)
            available = true
            assertNotNull(pipeline.analyze(image, 0, 4000).probabilities)
        } finally { image.recycle() }
    }
}
