package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import ai.onnxruntime.*
import java.nio.FloatBuffer
import kotlin.math.exp

/** Offline, worker-owned interpreter; never used as a live camera observation. */
class LiteReviewEngine(context: Context, intraOpThreads:Int=1,
    private val onTiming:(String,Long)->Unit={_,_->}): AutoCloseable {
    companion object {
        internal const val ASSET="chessq-lite-v6.onnx"
        // Opt-in for the stopped game's working analysis, not live camera work.
        val postGameThreads:Int get()=minOf(4,Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
    }
    private val environment=OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val options=OrtSession.SessionOptions().apply {
        require(intraOpThreads>0)
        setIntraOpNumThreads(intraOpThreads);setInterOpNumThreads(1)
    }
    private val session=try {
        environment.createSession(context.assets.open(ASSET).use { it.readBytes() },options)
    } catch(error:Exception) { options.close();throw error }
    private fun <T> timed(stage:String,block:()->T):T {
        val started=System.nanoTime()
        try { return block() } finally { onTiming(stage,System.nanoTime()-started) }
    }
    init {
        val input=session.inputInfo.getValue("image").info as TensorInfo
        val output=session.outputInfo.getValue("logits").info as TensorInfo
        require(input.type==OnnxJavaType.FLOAT && input.shape.contentEquals(longArrayOf(1,3,644,644)))
        require(output.type==OnnxJavaType.FLOAT && output.shape.contentEquals(longArrayOf(1,64,13)))
    }
    fun classify(image: Bitmap): FloatArray {
        val input=timed("prepare") {
            val pixels=IntArray(image.width*image.height)
            image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
            NanoInput.prepare(pixels,image.width,image.height,644)
        }
        val logits=timed("inference") { OnnxTensor.createTensor(environment,FloatBuffer.wrap(input),longArrayOf(1,3,644,644)).use { tensor ->
            session.run(mapOf("image" to tensor)).use { result ->
                FloatArray(832).also { (result.get("logits").get() as OnnxTensor).floatBuffer.get(it) }
            }
        } }
        return timed("softmax") { FloatArray(832).also { p -> for(s in 0..63) {
            val start=s*13;val max=(0..12).maxOf { logits[start+it] }
            val sum=(0..12).sumOf { val v=exp((logits[start+it]-max).toDouble());p[start+it]=v.toFloat();v }
            for(t in 0..12) p[start+t]=(p[start+t]/sum).toFloat()
        } } }
    }
    override fun close() { try { session.close() } finally { options.close() } }
}
