package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BeamMoveTracker
import dev.chessvision.app.game.LegalObservationMatcher
import dev.chessvision.app.game.ProvisionalMoveFilter
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RotatedPiecesDeviceTest {
    private val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4"
    private val truth = "r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1"

    @Test fun measuredRotatedCropRecoversWholeNb6BoardAndRemainsFresh() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.context.assets.open("nb6-upright.png").use { BitmapFactory.decodeStream(it) }!!
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val initial = tracker.snapshot()
        val filter = ProvisionalMoveFilter()
        val matcher = LegalObservationMatcher()
        val rows = JSONArray()
        try {
            NanoChessQEngine(instrumentation.targetContext).use { engine ->
                val primary = engine.classify(bitmap,0)
                assertTrue(BoardGeometry.goodFit(primary.effectiveFit))
                assertFalse(matcher.matches(initial.fen,primary.classes))
                for (input in engine.alternativeInputs) {
                    val observed = requireNotNull(engine.classifyAlternative(bitmap,0,primary,input))
                    val placement = VisionPipeline.decodeCandidate(observed.classes).piecePlacement
                    rows.put(JSONObject().apply {
                        put("input",input.label);put("placement",placement)
                        put("accepted",matcher.matches(initial.fen,observed.classes))
                        put("classes",JSONArray(observed.classes.toList()))
                    })
                    if (input == AlternativePieceInput.CROP_90 || input == AlternativePieceInput.CROP_270) {
                        assertEquals(truth,placement)
                        assertTrue(matcher.matches(initial.fen,observed.classes))
                    }
                }
                val pipeline = VisionPipeline(engine)
                repeat(16) { i ->
                    val result = pipeline.analyze(bitmap,0,i*900L) { matcher.matches(tracker.snapshot().fen,it) }
                    assertEquals("board-crop-90",result.observation?.pieceInput)
                    assertEquals(truth,result.candidate?.piecePlacement)
                    assertEquals(if(i==0) 3 else 2,result.inferenceCount)
                    val p = requireNotNull(result.probabilities)
                    val shown = filter.apply(tracker.update(p,i*900L),p,i*900L)
                    assertEquals(initial.fen,shown.fen)
                    if(i>=2) assertEquals("Nb6",shown.provisionalSan)
                }
                assertNull(engine.classifyAlternative(bitmap,0,primary.copy(geometrySource="lost"),AlternativePieceInput.CROP_90))
                assertNull(engine.classifyAlternative(bitmap,0,primary.copy(effectiveFit=null),AlternativePieceInput.CROP_90))
            }
        } finally {
            File(instrumentation.targetContext.filesDir,"nb6-rotated-inputs.json").writeText(rows.toString(2))
            bitmap.recycle()
        }
    }

    @Test fun alternativesMustQualifyAndPreferenceNeverCachesProbabilities() {
        val bitmap = Bitmap.createBitmap(200,200,Bitmap.Config.ARGB_8888)
        val fit = BoardFit(listOf(Point(20.0,20.0),Point(180.0,20.0),Point(180.0,180.0),Point(20.0,180.0)),64,0.3)
        val primary = FloatArray(832) { .01f }
        var wanted = FloatArray(832) { .02f }
        var valid = true
        val calls = mutableListOf<AlternativePieceInput>()
        val classifier = object: FrameClassifier {
            override val alternativeInputs = AlternativePieceInput.entries.toList()
            override fun classify(bitmap: Bitmap,rotationDegrees: Int,roi: Roi?) = ChessQObservation(
                primary,FloatArray(128),FloatArray(192),1.0,Roi(0.0,0.0,200.0,200.0),200,200,
                effectiveFit=if(valid)fit else null)
            override fun classifyAlternative(bitmap: Bitmap,rotationDegrees: Int,validated: ChessQObservation,input: AlternativePieceInput): ChessQObservation {
                calls+=input
                return validated.copy(classes=if(input==AlternativePieceInput.CROP_90)wanted else primary,pieceInput=input.label)
            }
            override fun close()=Unit
        }
        try {
            val pipeline=VisionPipeline(classifier)
            assertSame(primary,pipeline.analyze(bitmap,0,0){true}.probabilities)
            assertTrue(calls.isEmpty())
            assertSame(wanted,pipeline.analyze(bitmap,0,500){it===wanted}.probabilities)
            assertEquals(listOf(AlternativePieceInput.FULL_FRAME,AlternativePieceInput.CROP_90),calls)
            calls.clear();wanted=FloatArray(832){.03f}
            assertSame(wanted,pipeline.analyze(bitmap,0,1000){it===wanted}.probabilities)
            assertEquals(listOf(AlternativePieceInput.CROP_90),calls)
            assertSame(primary,pipeline.analyze(bitmap,0,1500){false}.probabilities)
            calls.clear();valid=false
            pipeline.analyze(bitmap,0,2000){true}
            assertTrue(calls.isEmpty())
        } finally {bitmap.recycle()}
    }
}
