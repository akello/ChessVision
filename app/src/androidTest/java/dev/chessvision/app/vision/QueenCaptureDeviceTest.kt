package dev.chessvision.app.vision

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.LegalObservationMatcher
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.game.ProvisionalMoveFilter
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QueenCaptureDeviceTest {
    @Test fun measuredCropSearchRecoversCaptureWithoutChangingProbabilitiesOrGeometry() {
        val i = InstrumentationRegistry.getInstrumentation()
        val rows = JSONArray()
        val fen = "6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val matcher = LegalObservationMatcher()
        NanoChessQEngine(i.targetContext).use { engine ->
            for (name in listOf("qxg7", "qxg7-second")) {
                val imageName = if (name == "qxg7") "qxg7-upright" else name
                val bitmap = i.context.assets.open("$imageName.png").use { BitmapFactory.decodeStream(it) }
                val j = JSONObject(i.context.assets.open("$name-fit.json").bufferedReader().use { it.readText() })
                val points = j.getJSONArray("corners")
                val fit = BoardFit((0..3).map { Point(points.getJSONArray(it).getDouble(0), points.getJSONArray(it).getDouble(1)) }, j.getInt("inliers"), j.getDouble("sigma"))
                val validated = ChessQObservation(FloatArray(832),FloatArray(128),FloatArray(192),0.0,
                    Roi(0.0,0.0,bitmap.width.toDouble(),bitmap.height.toDouble()),bitmap.width,bitmap.height,
                    effectiveFit=fit,geometrySource="optical-flow")
                try {
                    var acceptedWide: FloatArray? = null
                    var rejected: FloatArray? = null
                    for (input in engine.alternativeInputs) {
                        val p = requireNotNull(engine.classifyAlternative(bitmap,0,validated,input)).classes
                        rows.put(JSONObject().apply {
                            put("frame",name); put("input",input.label)
                            put("accepted",matcher.matches(fen,p)); put("unique",matcher.uniquePlacement(fen,p))
                            put("placement",VisionPipeline.decodeCandidate(p).piecePlacement)
                            put("classes",JSONArray(p.toList()))
                        })
                        if (input == AlternativePieceInput.CROP_270) {
                            assertFalse(matcher.matches(fen,p)); rejected=p
                        }
                        if (input == AlternativePieceInput.WIDE_270) {
                            assertTrue(matcher.matches(fen,p))
                            assertNotNull(matcher.uniquePlacement(fen,p))
                            acceptedWide=p
                        }
                    }
                    val tracker=BayesianMoveTracker(fen,requireOccupancyEvidence=true)
                    val filter=ProvisionalMoveFilter()
                    val p=requireNotNull(acceptedWide)
                    repeat(16) { n ->
                        val shown=filter.apply(tracker.update(p,n*900L),p,n*900L)
                        if(n<2) assertEquals(fen,shown.fen)
                        assertTrue(shown.fen==fen || shown.fen=="6k1/p5r1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 w - - 0 28")
                    }
                    assertEquals("Qxg7+",tracker.snapshot().provisionalSan)
                    // Replay the actual production search on a fixed, previously validated frame.
                    // This isolates input choice from model/LK acquisition (tested separately).
                    val wrapper=object: FrameClassifier {
                        override val alternativeInputs=engine.alternativeInputs
                        override fun classify(bitmap: android.graphics.Bitmap,rotationDegrees: Int,roi: Roi?)=validated.copy(classes=requireNotNull(rejected))
                        override fun classifyAlternative(bitmap: android.graphics.Bitmap,rotationDegrees: Int,validated: ChessQObservation,input: AlternativePieceInput)=engine.classifyAlternative(bitmap,rotationDegrees,validated,input)
                        override fun close()=Unit
                    }
                    val pipeline=VisionPipeline(wrapper)
                    var recovered: VisionFrameResult?=null
                    for(n in 0..2) {
                        val result=pipeline.analyze(bitmap,0,n*2000L){matcher.matches(fen,it)}
                        assertTrue(result.inferenceCount<=5)
                        if(matcher.matches(fen,requireNotNull(result.probabilities))) { recovered=result; break }
                    }
                    assertNotNull(recovered)
                    assertEquals("6k1/p5Q1/2p1p2p/2Pn4/8/8/P4PPP/R5K1",recovered!!.candidate!!.piecePlacement)
                    val again=pipeline.analyze(bitmap,0,6000){matcher.matches(fen,it)}
                    assertEquals(2,again.inferenceCount)
                    assertNotSame(recovered.probabilities,again.probabilities)
                    assertArrayEquals(recovered.probabilities,again.probabilities,0f)
                } finally { bitmap.recycle() }
            }
        }
        File(i.targetContext.filesDir,"qxg7-inputs.json").writeText(rows.toString(2))
        assertEquals(24,rows.length())
    }
}
