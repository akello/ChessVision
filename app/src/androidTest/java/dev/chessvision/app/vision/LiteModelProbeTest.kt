package dev.chessvision.app.vision

import ai.onnxruntime.*
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.exp

/** Opt-in file probe, never installs or enables another production classifier. */
class LiteModelProbeTest {
    @Test fun compareFullAndCropOnPinnedLocalLiteModel() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liteProbe")=="true")
        val root=InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val model=File(root,"lite-probe.onnx")
        val digest=MessageDigest.getInstance("SHA-256").digest(model.readBytes()).joinToString(""){"%02x".format(it)}
        assertEquals("b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51",digest)
        val truth=dev.chessvision.app.recovery.HistoryRecovery.labels("rnb1kbnr/ppp1pppp/8/8/8/2N5/PPPP1PqP/R1BQKBNR")
        val results=JSONArray();val env=OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            env.createSession(model.path,options).use { session ->
                assertArrayEquals(longArrayOf(1,3,644,644),(session.inputInfo.getValue("image").info as TensorInfo).shape)
                assertArrayEquals(longArrayOf(1,64,13),(session.outputInfo.getValue("logits").info as TensorInfo).shape)
                for (name in listOf("fresh","crop")) {
                    val bitmap=requireNotNull(InstrumentationRegistry.getInstrumentation().context.assets.open("g2-$name.png").use { BitmapFactory.decodeStream(it) })
                    try {
                        val started=System.nanoTime()
                        val pixels=IntArray(bitmap.width*bitmap.height)
                        bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
                        val input=NanoInput.prepare(pixels,bitmap.width,bitmap.height,644)
                        val prepareMs=(System.nanoTime()-started)/1e6
                        val times=JSONArray();var p=FloatArray(832)
                        OnnxTensor.createTensor(env,FloatBuffer.wrap(input),longArrayOf(1,3,644,644)).use { tensor ->
                            repeat(3) {
                                val began=System.nanoTime()
                                val logits=session.run(mapOf("image" to tensor)).use { output ->
                                    FloatArray(832).also { (output.get("logits").get() as OnnxTensor).floatBuffer.get(it) }
                                }
                                times.put((System.nanoTime()-began)/1e6)
                                p=FloatArray(832)
                                for(s in 0..63) {
                                    val offset=s*13;val max=(0..12).maxOf { logits[offset+it] }
                                    val sum=(0..12).sumOf { val v=exp((logits[offset+it]-max).toDouble());p[offset+it]=v.toFloat();v }
                                    for(t in 0..12) p[offset+t]=(p[offset+t]/sum).toFloat()
                                }
                            }
                        }
                        val predicted=(0..63).map { s -> ".PNBRQKpnbrqk"[(0..12).maxBy { p[s*13+it] }] }.joinToString("")
                        val correct=truth.indices.count { truth[it]==predicted[it] }
                        results.put(JSONObject().put("input",name).put("prepareMs",prepareMs).put("inferenceMs",times)
                            .put("correct",correct).put("placement",predicted).put("probabilities",JSONArray(p.toList())))
                    } finally { bitmap.recycle() }
                }
            }
        }
        File(root,"g2-lite-probe.json").writeText(JSONObject().put("modelSha256",digest).put("results",results).toString(2))
        for(i in 0 until results.length()) assertEquals(results.getJSONObject(i).getString("input"),64,results.getJSONObject(i).getInt("correct"))
    }
}
