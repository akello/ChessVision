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
    @Test fun isolatedFalseTwoPlyInputCannotRecoverHistoryOrAccumulateWitnesses() {
        val i=InstrumentationRegistry.getInstrumentation()
        val falseInput=i.context.assets.open("qxg7-false-recovery.txt").bufferedReader().use { it.readText() }
            .split(',').map(String::toFloat).toFloatArray()
        val fen="6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val matcher=LegalObservationMatcher()
        assertNotNull(matcher.recoveryKey(fen,falseInput))
        val image=android.graphics.Bitmap.createBitmap(200,200,android.graphics.Bitmap.Config.ARGB_8888)
        val fit=BoardFit(listOf(Point(20.0,20.0),Point(180.0,20.0),Point(180.0,180.0),Point(20.0,180.0)),64,.3)
        val unknown=FloatArray(832){1f/13}
        var primaryFalse=false
        val classifier=object:FrameClassifier {
            override val alternativeInputs=AlternativePieceInput.entries.toList()
            override fun classify(bitmap:android.graphics.Bitmap,rotationDegrees:Int,roi:Roi?)=ChessQObservation(
                if(primaryFalse) falseInput else unknown,FloatArray(128),FloatArray(192),1.0,
                Roi(0.0,0.0,200.0,200.0),200,200,effectiveFit=fit)
            override fun classifyAlternative(bitmap:android.graphics.Bitmap,rotationDegrees:Int,validated:ChessQObservation,input:AlternativePieceInput)=
                validated.copy(classes=if(!primaryFalse && input==AlternativePieceInput.WIDE_270) falseInput else unknown)
            override fun close()=Unit
        }
        try {
            for (primary in listOf(false,true)) {
                primaryFalse=primary
                val pipeline=VisionPipeline(classifier)
                repeat(12) { n ->
                    val measured=mutableListOf<Pair<String,FloatArray>>()
                    val result=pipeline.analyze(image,0,n*1000L,
                        onMeasured={ source, observation -> measured += source to observation.classes },
                        recoveryKey={matcher.recoveryKey(fen,it)}){matcher.matches(fen,it)}
                    assertTrue(result.inferenceCount<=5)
                    assertEquals(result.inferenceCount,measured.size)
                    assertEquals("primary",measured.first().first)
                    assertSame(if(primary) falseInput else unknown,measured.first().second)
                    assertTrue(measured.drop(1).all { it.first.startsWith("alternative:") })
                    if(primary) assertNull(result.probabilities) else assertSame(unknown,result.probabilities)
                }
            }
        } finally { image.recycle() }
    }

    @Test fun measuredCropSearchRecoversCaptureWithoutChangingProbabilitiesOrGeometry() {
        val i = InstrumentationRegistry.getInstrumentation()
        val rows = JSONArray()
        val fen = "6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val matcher = LegalObservationMatcher()
        NanoChessQEngine(i.targetContext).use { engine ->
            for (name in listOf("qxg7", "qxg7-second", "qxg7-unlocked")) {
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
                        if (input == AlternativePieceInput.CROP_180) {
                            assertFalse(matcher.matches(fen,p)); rejected=p
                        }
                        if (input == AlternativePieceInput.COMPACT_90) {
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
                    for(n in 0..7) {
                        val result=pipeline.analyze(bitmap,0,n*2000L,recoveryKey={matcher.recoveryKey(fen,it)}){matcher.matches(fen,it)}
                        assertTrue(result.inferenceCount<=5)
                        if(result.probabilities?.let { matcher.matches(fen,it) } == true) { recovered=result; break }
                    }
                    assertNotNull(recovered)
                    assertEquals(matcher.uniquePlacement(fen,p),matcher.uniquePlacement(fen,recovered!!.probabilities!!))
                    val again=pipeline.analyze(bitmap,0,20000,recoveryKey={matcher.recoveryKey(fen,it)}){matcher.matches(fen,it)}
                    assertEquals(3,again.inferenceCount)
                    assertNotSame(recovered.probabilities,again.probabilities)
                    assertEquals(matcher.uniquePlacement(fen,recovered.probabilities!!),matcher.uniquePlacement(fen,again.probabilities!!))
                } finally { bitmap.recycle() }
            }
        }
        File(i.targetContext.filesDir,"qxg7-inputs.json").writeText(rows.toString(2))
        assertEquals(36,rows.length())
    }
}
