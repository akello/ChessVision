package dev.chessvision.app.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.vision.*
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Same decoded pixels for all thread counts. No expected positions enter inference. */
class PostAnalysisPerformanceDeviceTest {
    @Test fun profileSavedFramesAndCompareCpuThreads() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("profilePostAnalysis")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game="041e3a23-40fb-4e6a-ac5c-44401334009c"
        val clip="chessvision-0cd7e886-52c9-4a28-99f3-dba97552bd0c.mp4"
        val output=File(context.filesDir,"postanalysis-performance").apply { mkdirs() }
        val frames=mutableListOf<Pair<Long,Bitmap>>()
        val images=mutableListOf<Bitmap>()
        val report=JSONObject();val trials=JSONArray();report.put("trials",trials)
        val decodeStarted=System.nanoTime()
        var copyNs=0L
        try {
            VideoFrames(File(context.filesDir,"recordings/$clip")).read(stepUs=3_000_000,
                startUs=1_455_187_000,endUs=1_470_300_000,denseTerminal=false) { sample ->
                val started=System.nanoTime()
                frames+=sample.ptsUs to sample.bitmap.copy(Bitmap.Config.ARGB_8888,false)
                copyNs+=System.nanoTime()-started
            }
            report.put("decodeAndRgbMs",(System.nanoTime()-decodeStarted-copyNs)/1e6)
            report.put("ptsUs",JSONArray(frames.map { it.first }))
            assertEquals(6,frames.size)
            val geometryStarted=System.nanoTime()
            NanoChessQEngine(context).use { geometry ->
                FrameArchive.anchor(context,game,clip)?.let { anchor ->
                    BitmapFactory.decodeFile(anchor.image.path)?.let { image ->
                        try { geometry.seedArchivedAnchor(image,anchor.fit) } finally { image.recycle() }
                    }
                }
                val fits=JSONArray()
                for((pts,bitmap) in frames) {
                    val started=System.nanoTime();val observation=geometry.locate(bitmap,0)
                    fits.put(JSONObject().put("ptsUs",pts).put("ms",(System.nanoTime()-started)/1e6)
                        .put("source",observation.geometrySource))
                    assertTrue(BoardGeometry.goodFit(observation.effectiveFit))
                    images+=bitmap
                    images+=requireNotNull(PieceCrop.create(bitmap,requireNotNull(observation.effectiveFit)))
                }
                report.put("geometryFrames",fits)
            }
            report.put("geometryAndSetupMs",(System.nanoTime()-geometryStarted)/1e6)
            val reference=mutableListOf<FloatArray>()
            for((trial,threads) in listOf(1,2,4,1).withIndex()) {
                File(output,"progress.json").writeText(JSONObject().put("trial",trial).put("threads",threads).toString())
                val stages=mutableMapOf<String,Long>()
                val started=System.nanoTime()
                var maxDifference=0.0;var changedCells=0
                val timings=JSONArray()
                LiteReviewEngine(context,threads) { stage,ns -> stages[stage]=(stages[stage] ?: 0L)+ns }.use { lite ->
                    val setupMs=(System.nanoTime()-started)/1e6
                    lite.classify(images.first()) // Warm-up excluded from timed samples.
                    stages.clear()
                    for((index,image) in images.withIndex()) {
                        val at=System.nanoTime();val p=lite.classify(image)
                        timings.put((System.nanoTime()-at)/1e6)
                        if(trial==0) reference+=p else {
                            val expected=reference[index]
                            maxDifference=maxOf(maxDifference,p.indices.maxOf { kotlin.math.abs(p[it]-expected[it]).toDouble() })
                            for(cell in 0..63) if((0..12).maxBy { p[cell*13+it] } !=
                                (0..12).maxBy { expected[cell*13+it] }) changedCells++
                        }
                    }
                    trials.put(JSONObject().put("threads",threads).put("setupMs",setupMs)
                        .put("sampleMs",timings).put("stagesMs",JSONObject(stages.mapValues { it.value/1e6 }))
                        .put("maxProbabilityDifference",maxDifference).put("changedArgmaxCells",changedCells))
                }
                File(output,"threads.json").writeText(report.toString(2))
                assertEquals(0,changedCells)
                assertTrue("Parallel inference changed probabilities: $maxDifference",maxDifference<1e-4)
            }
        } finally {
            images.distinct().forEach { it.recycle() }
            frames.map { it.second }.filterNot { it.isRecycled }.forEach { it.recycle() }
            File(output,"threads.json").writeText(report.toString(2))
        }
    }
}
