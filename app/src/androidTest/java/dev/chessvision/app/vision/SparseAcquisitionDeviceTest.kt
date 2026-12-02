package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BeamMoveTracker
import dev.chessvision.app.game.LegalObservationMatcher
import dev.chessvision.app.game.ProvisionalMoveFilter
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SparseAcquisitionDeviceTest {
    @Test fun acquiresSparseBoardThenRequiresFreshGeometryAndRecognizesCapture() {
        val name = InstrumentationRegistry.getArguments().getString("sparseImage")
        require(name == null || name == File(name).name)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = requireNotNull(if (name != null) BitmapFactory.decodeFile(File(context.filesDir,name).path)
            else InstrumentationRegistry.getInstrumentation().context.assets.open("fxe6-upright.png")
                .use { BitmapFactory.decodeStream(it) })
        val black = Bitmap.createBitmap(bitmap.width,bitmap.height,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6"
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val initial = tracker.snapshot()
        val filter = ProvisionalMoveFilter()
        val matcher = LegalObservationMatcher()
        val rows = JSONArray()
        try {
            ChessQEngine(context).use { raw ->
                val obs = raw.classify(bitmap,0)
                assertFalse("Fixture must reproduce failed original orientation",
                    BoardGeometry.goodFit(BoardGeometry.fitBoard(obs.positions,obs.readRect)))
            }
            NanoChessQEngine(context).use { engine ->
                val pipeline = VisionPipeline(engine)
                var shown = initial
                repeat(16) { i ->
                    val result = pipeline.analyze(bitmap,0,i*1050L) { matcher.matches(tracker.snapshot().fen,it) }
                    assertNotNull("Frame $i",result.probabilities)
                    if(i==0) assertEquals(90,result.observation?.localizationRotation)
                    else assertEquals("optical-flow",result.observation?.geometrySource)
                    shown = filter.apply(tracker.update(result.probabilities!!,i*1050L),result.probabilities,i*1050L)
                    assertEquals(initial.fen,shown.fen)
                    assertTrue(shown.provisionalSan==null || shown.provisionalSan=="fxe6")
                    rows.put(JSONObject().apply {
                        put("placement",result.candidate?.piecePlacement)
                        put("rotation",result.observation?.localizationRotation)
                        put("source",result.observation?.geometrySource)
                        put("sigma",result.fit?.sigma)
                        put("corners",JSONArray(result.fit!!.corners.map { JSONArray(listOf(it.x,it.y)) }))
                        put("candidate",shown.provisionalSan ?: JSONObject.NULL)
                    })
                }
                assertEquals("fxe6",shown.provisionalSan)
                assertNull(pipeline.analyze(black,0,20000).probabilities)
                assertNull(pipeline.analyze(black,0,25000).probabilities)
                val recovered = pipeline.analyze(bitmap,0,26000)
                assertNotNull(recovered.probabilities)
                assertEquals("optical-flow",recovered.observation?.geometrySource)
            }
        } finally {
            File(context.filesDir,"sparse-acquisition.json").writeText(rows.toString(2))
            bitmap.recycle();black.recycle()
        }
    }
}
