package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.*
import java.nio.FloatBuffer
import kotlin.math.exp

/** Offline, worker-owned interpreter; never used as a live camera observation. */
class LiteReviewEngine(context: Context): AutoCloseable {
    private val environment=OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val session=OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(1);options.setInterOpNumThreads(1)
        environment.createSession(context.assets.open("chessq-lite-v6.onnx").use { it.readBytes() },options)
    }
    init {
        val input=session.inputInfo.getValue("image").info as TensorInfo
        val output=session.outputInfo.getValue("logits").info as TensorInfo
        require(input.type==OnnxJavaType.FLOAT && input.shape.contentEquals(longArrayOf(1,3,644,644)))
        require(output.type==OnnxJavaType.FLOAT && output.shape.contentEquals(longArrayOf(1,64,13)))
    }
    fun classify(image: Bitmap): FloatArray {
        val pixels=IntArray(image.width*image.height)
        image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
        val input=NanoInput.prepare(pixels,image.width,image.height,644)
        val logits=OnnxTensor.createTensor(environment,FloatBuffer.wrap(input),longArrayOf(1,3,644,644)).use { tensor ->
            session.run(mapOf("image" to tensor)).use { result ->
                FloatArray(832).also { (result.get("logits").get() as OnnxTensor).floatBuffer.get(it) }
            }
        }
        return FloatArray(832).also { p -> for(s in 0..63) {
            val start=s*13;val max=(0..12).maxOf { logits[start+it] }
            val sum=(0..12).sumOf { val v=exp((logits[start+it]-max).toDouble());p[start+it]=v.toFloat();v }
            for(t in 0..12) p[start+t]=(p[start+t]/sum).toFloat()
        } }
    }
    override fun close() = session.close()
}
