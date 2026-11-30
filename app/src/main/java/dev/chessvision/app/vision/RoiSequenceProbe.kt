package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.util.Log
import dev.chessvision.app.game.BeamMoveTracker
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Explicit debug-only paired experiment; uses the same bitmap for both reads, no images saved. */
class RoiSequenceProbe(private val classifier: FrameClassifier, private val output: File,
    private val fullFrame: Boolean = false, initialMoves: String = "") {
    private var count = 0
    private var start = 0L
    private val baselineTracker = BeamMoveTracker()
    private val wideTracker = BeamMoveTracker()
    init {
        baselineTracker.replaceMoves(initialMoves)
        wideTracker.replaceMoves(initialMoves)
    }

    fun observe(bitmap: Bitmap, rotation: Int, now: Long, result: VisionFrameResult) {
        if (count >= 80 || !result.cropActive) return
        val baseline = result.observation ?: return
        val roi = baseline.readRect
        // Skip full-frame search; compare only actual ROI reads.
        if (roi == Roi(0.0, 0.0, baseline.frameWidth.toDouble(), baseline.frameHeight.toDouble())) return
        val wideRoi = Roi(roi.x - roi.width * .2, roi.y - roi.height * .2, roi.width * 1.4, roi.height * 1.4)
        val wide = classifier.classify(bitmap, rotation, if (fullFrame) null else wideRoi)
        val wideFit = BoardGeometry.fitBoard(wide.positions, wide.readRect)
        val wideAccepted = BoardGeometry.goodFit(wideFit) && wide.classes.all { it.isFinite() }
        if (count == 0) { start = now; output.writeText("") }
        fun reading(observation: ChessQObservation, fit: BoardFit?, accepted: Boolean, tracker: BeamMoveTracker): JSONObject {
            val game = if (accepted) tracker.update(observation.classes, now - start) else tracker.snapshot()
            return JSONObject().apply {
                put("roi", JSONArray(listOf(observation.readRect.x, observation.readRect.y, observation.readRect.width, observation.readRect.height)))
                put("classes", JSONArray(observation.classes.toList()))
                put("accepted", accepted)
                put("inliers", fit?.inliers ?: 0)
                put("sigma", fit?.sigma?.takeIf { it.isFinite() } ?: JSONObject.NULL)
                put("inferenceMs", observation.inferenceMs)
                put("moves", game.moves)
                put("provisional", game.provisionalSan ?: JSONObject.NULL)
            }
        }
        val row = JSONObject().apply {
            put("frame", count)
            put("timeMs", now - start)
            put("baseline", reading(baseline, result.fit, result.probabilities != null, baselineTracker))
            put("wide", reading(wide, wideFit, wideAccepted, wideTracker))
        }
        output.appendText(row.toString() + "\n")
        count++
        if (count == 80) Log.i("ChessVision", "ROI_COMPARISON_COMPLETE frames=80")
    }
}
