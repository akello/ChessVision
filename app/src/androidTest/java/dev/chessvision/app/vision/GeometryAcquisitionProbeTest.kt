package dev.chessvision.app.vision

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Assert.*
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/** Opt-in diagnostic on identical captured bytes; no camera interaction or production tuning. */
class GeometryAcquisitionProbeTest {
    @Test fun probeOpenCvGrid() {
        val name = InstrumentationRegistry.getArguments().getString("geometryImage")
        assumeTrue(name != null)
        require(name == File(name!!).name)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = requireNotNull(BitmapFactory.decodeFile(File(context.filesDir, name).path))
        check(OpenCVLoader.initLocal())
        val rgba = Mat(); val gray = Mat(); val corners = MatOfPoint2f()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val start = System.nanoTime()
            val found = Calib3d.findChessboardCornersSB(gray, Size(7.0, 7.0), corners,
                Calib3d.CALIB_CB_NORMALIZE_IMAGE or Calib3d.CALIB_CB_EXHAUSTIVE or Calib3d.CALIB_CB_ACCURACY)
            File(context.filesDir, "opencv-grid-probe.json").writeText(JSONObject().apply {
                put("found", found); put("ms", (System.nanoTime()-start)/1e6)
                put("corners", JSONArray(corners.toArray().map { JSONArray(listOf(it.x,it.y)) }))
            }.toString(2))
        } finally { bitmap.recycle(); rgba.release(); gray.release(); corners.release() }
    }
    @Test fun verifyCapturedStartingPositionThroughProductionPipeline() {
        val name = InstrumentationRegistry.getArguments().getString("geometryImage")
        assumeTrue("Pass labelled initial-position geometryImage", name != null)
        require(name == File(name!!).name)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = requireNotNull(BitmapFactory.decodeFile(File(context.filesDir, name).path))
        try {
            NanoChessQEngine(context).use { engine ->
                val pipeline = VisionPipeline(engine)
                val first = pipeline.analyze(bitmap, 0, 0)
                val second = pipeline.analyze(bitmap, 0, 500)
                File(context.filesDir, "geometry-acquisition.json").writeText(JSONObject().apply {
                    put("firstCalls", first.inferenceCount); put("secondCalls", second.inferenceCount)
                    put("placement", second.candidate?.piecePlacement)
                    put("sigma", second.fit?.sigma); put("source", second.observation?.geometrySource)
                    put("classes", second.probabilities?.let { JSONArray(it.toList()) })
                }.toString(2))
                assertNotNull(second.probabilities)
                assertEquals("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR", second.candidate?.piecePlacement)
                assertTrue(BoardGeometry.goodFit(second.fit))
                assertEquals("optical-flow", second.observation?.geometrySource)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun sweepCapturedImage() {
        val name = InstrumentationRegistry.getArguments().getString("geometryImage")
        assumeTrue("Pass -e geometryImage <file in app filesDir>", name != null)
        require(name == File(name!!).name)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = requireNotNull(BitmapFactory.decodeFile(File(context.filesDir, name).path))
        val rows = JSONArray()
        try {
            ChessQEngine(context).use { engine ->
                val full = engine.classify(bitmap, 0)
                val fit = requireNotNull(BoardGeometry.fitBoard(full.positions, full.readRect))
                val box = BoardGeometry.boundingBox(fit.corners)
                val candidates = mutableListOf<Pair<String, Roi?>>("full-frame" to null)
                for (padding in listOf(0.0, 0.05, 0.10, 0.15, 0.25)) {
                    val padded = AutoCrop.padBox(box, padding, padding)
                    candidates += "padding=$padding" to padded
                }
                for (scale in listOf(0.8, 1.0, 1.2, 1.4)) {
                    val padded = AutoCrop.padBox(box)
                    candidates += "upstream-scale=$scale" to Roi(padded.x-padded.width*(scale-1)/2,
                        padded.y-padded.height*(scale-1)/2, padded.width*scale, padded.height*scale)
                }
                for ((label, roi) in candidates) {
                    val observation = engine.classify(bitmap, 0, roi)
                    val current = BoardGeometry.fitBoard(observation.positions, observation.readRect)
                    rows.put(JSONObject().apply {
                        put("name", label)
                        put("roi", roi?.let { JSONArray(listOf(it.x,it.y,it.width,it.height)) } ?: JSONObject.NULL)
                        put("good", BoardGeometry.goodFit(current)); put("sigma", current?.sigma)
                        put("inliers", current?.inliers)
                        put("corners", current?.let { JSONArray(it.corners.map { p -> JSONArray(listOf(p.x,p.y)) }) })
                    })
                }
                val root = JSONObject().put("width", bitmap.width).put("height",bitmap.height).put("rows", rows)
                for (rotation in listOf(90, 180, 270)) {
                    val observation = engine.classify(bitmap, rotation)
                    val current = BoardGeometry.fitBoard(observation.positions, observation.readRect)
                    rows.put(JSONObject().apply {
                        put("name", "rotation=$rotation"); put("sigma", current?.sigma)
                        put("good", BoardGeometry.goodFit(current)); put("inliers", current?.inliers)
                        put("corners",current?.let { JSONArray(it.corners.map { p -> JSONArray(listOf(p.x,p.y)) }) })
                    })
                }
                File(context.filesDir, "geometry-sweep.json").writeText(root.toString(2))
            }
        } finally { bitmap.recycle() }
    }
}
