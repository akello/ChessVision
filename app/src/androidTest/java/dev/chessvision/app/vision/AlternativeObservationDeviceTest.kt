package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BeamMoveTracker
import dev.chessvision.app.game.LegalObservationMatcher
import dev.chessvision.app.game.ProvisionalMoveFilter
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AlternativeObservationDeviceTest {
    @Test fun alternativeCannotReplaceConsistentInputOrBypassLostGeometry() {
        val fit = BoardFit(listOf(Point(20.0,20.0),Point(180.0,20.0),Point(180.0,180.0),Point(20.0,180.0)),64,0.3)
        var primary = FloatArray(832) { .01f }
        var alternative = FloatArray(832) { .02f }
        var available = true
        var calls = 0
        val classifier = object : FrameClassifier {
            override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?) = ChessQObservation(
                if (available) primary else FloatArray(832) { Float.NaN }, FloatArray(128), FloatArray(192) { Float.NaN },
                1.0, Roi(0.0,0.0,200.0,200.0),200,200,effectiveFit=if(available) fit else null)
            override fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation): ChessQObservation {
                calls++
                return validated.copy(classes=alternative,pieceInput="full-frame")
            }
            override fun close() = Unit
        }
        val bitmap = Bitmap.createBitmap(200,200,Bitmap.Config.ARGB_8888)
        try {
            val pipeline = VisionPipeline(classifier)
            assertSame(primary, pipeline.analyze(bitmap,0,0) { true }.probabilities)
            assertEquals(0,calls)
            assertSame(alternative, pipeline.analyze(bitmap,0,500) { it === alternative }.probabilities)
            assertEquals(1,calls)
            // A coherent but stale-looking crop must not alternate with the recovered view.
            assertSame(alternative, pipeline.analyze(bitmap,0,750) { true }.probabilities)
            assertEquals(2,calls)
            assertSame(primary, pipeline.analyze(bitmap,0,1000) { false }.probabilities)
            assertEquals(3,calls)
            available=false
            assertNull(pipeline.analyze(bitmap,0,5000) { true }.probabilities)
            assertEquals(3,calls)
            available=true
            pipeline.analyze(bitmap,0,5500) // No rule callback: existing raw/parity callers unchanged.
            assertEquals(3,calls)
        } finally { bitmap.recycle() }
    }

    @Test fun capturedRxd8RecoversThroughProductionPipelineAndGuardedTracker() {
        val name = InstrumentationRegistry.getArguments().getString("rookImage")
        assumeTrue("Pass labelled physical Rxd8 image in app filesDir", name != null)
        require(name == File(name!!).name)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = requireNotNull(BitmapFactory.decodeFile(File(context.filesDir,name).path))
        val anchorName = InstrumentationRegistry.getArguments().getString("rookAnchor")
        require(anchorName != null && anchorName == File(anchorName).name)
        val anchorBitmap = requireNotNull(BitmapFactory.decodeFile(File(context.filesDir,anchorName).path))
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5"
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val filter = ProvisionalMoveFilter()
        val matcher = LegalObservationMatcher()
        var fullFrames = 0
        var last: VisionFrameResult? = null
        var shown = tracker.snapshot()
        try {
            NanoChessQEngine(context).use { engine ->
                val pipeline = VisionPipeline(engine)
                // Acquire on a saved, actually accepted camera frame. Its probabilities
                // are never fed to the tracker; only target-frame observations may move it.
                repeat(3) { pipeline.analyze(anchorBitmap,0,it*700L) }
                repeat(24) { i ->
                    val result = pipeline.analyze(bitmap,0,(i+3)*700L) { matcher.matches(tracker.snapshot().fen,it) }
                    last=result
                    if (result.observation?.pieceInput == "full-frame") fullFrames++
                    result.probabilities?.let { shown = filter.apply(tracker.update(it,i*700L),it,i*700L) }
                }
            }
            File(context.filesDir,"rook-alternative.json").writeText(JSONObject().apply {
                put("image",name); put("anchor",anchorName)
                put("fullFrames",fullFrames); put("placement",last?.candidate?.piecePlacement)
                put("moves",tracker.snapshot().moves); put("provisional",tracker.snapshot().provisionalSan)
            }.toString(2))
            assertEquals("r1bR1rk1/p4ppp/2p2n2/4b3/2B5/8/PP2QPPP/RNB3K1",last?.candidate?.piecePlacement)
            assertTrue("Must exercise recovery using the full frame",fullFrames>0)
            assertTrue(tracker.snapshot().moves.trim().endsWith("Bxe5"))
            assertEquals("Rxd8",tracker.snapshot().provisionalSan)
            assertEquals("Rxd8",shown.provisionalSan)
        } finally { bitmap.recycle(); anchorBitmap.recycle() }
    }
}
