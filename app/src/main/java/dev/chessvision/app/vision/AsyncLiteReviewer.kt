package dev.chessvision.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.os.Process
import android.util.Log
import dev.chessvision.app.journal.*
import java.util.UUID
import java.util.concurrent.Executors

/** One job, at most two owned camera images, no growing queue and no image files. */
class AsyncLiteReviewer(private val context: Context, private val completed: (ReviewedBatch)->Unit): AutoCloseable {
    private data class Sample(val sequence: Long,val elapsed: Long,val timestamp: Long,val epoch: Long,
        val image: Bitmap,val fit: BoardFit,val geometrySource: String)
    private val worker=Executors.newSingleThreadExecutor()
    private var engine: LiteReviewEngine?=null // accessed only by worker
    private var first: Sample?=null
    private var busy=false
    private var closed=false
    private var generation=0L
    private var nextAttempt=0L
    private var conflictSince: Long?=null

    @Synchronized fun offer(sequence: Long,elapsed: Long,timestamp: Long,epoch: Long,
        conflict: Boolean,fit: BoardFit?,geometrySource: String,copyUpright: ()->Bitmap) {
        if(closed || busy || elapsed<nextAttempt) return
        if(!BoardGeometry.goodFit(fit) || timestamp<=0) { clearPending();conflictSince=null;return }
        val pending=first
        if(pending==null) {
            if(!conflict) { conflictSince=null;return }
            val since=conflictSince ?: elapsed.also { conflictSince=it }
            if(elapsed-since<2000) return
            val image=copyUpright()
            if(image.width.toLong()*image.height>1_500_000) { image.recycle();nextAttempt=elapsed+10000;return }
            first=Sample(sequence,elapsed,timestamp,epoch,image,requireNotNull(fit),geometrySource)
            return
        }
        if(epoch!=pending.epoch || elapsed-pending.elapsed !in 1..3000 || sequence<=pending.sequence || timestamp<=pending.timestamp) {
            clearPending();conflictSince=null;return
        }
        if(elapsed-pending.elapsed<500) return
        val second=Sample(sequence,elapsed,timestamp,epoch,copyUpright(),requireNotNull(fit),geometrySource)
        first=null;busy=true;nextAttempt=elapsed+15000;conflictSince=null
        val version=generation
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val started=SystemClock.elapsedRealtime()
            try {
                val classifier=engine ?: LiteReviewEngine(context).also { engine=it }
                val reads=listOf(pending,second).map { sample ->
                    val crop=PieceCrop.create(sample.image,sample.fit) ?: error("Invalid review crop")
                    try {
                        val geometry=doubleArrayOf(0.0,0.0,sample.image.width.toDouble(),sample.image.height.toDouble())+
                            sample.fit.corners.flatMap { listOf(it.x,it.y) }.toDoubleArray()
                        fun input(name: String,image: Bitmap)=MeasuredInput("lite-review",name,sample.geometrySource,
                            sample.fit.sigma,sample.fit.inliers,sample.image.width,sample.image.height,0,geometry,classifier.classify(image))
                        ReviewedFrame(sample.sequence,sample.elapsed,sample.timestamp,
                            listOf(input("lite-full",sample.image),input("lite-crop",crop)))
                    } finally { crop.recycle() }
                }
                val end=SystemClock.elapsedRealtime()
                val batch=ReviewedBatch(UUID.randomUUID().toString(),epoch,started,end,reads)
                // The controller also checks camera token/epoch before persisting.
                synchronized(this) { if(!closed && version==generation) {
                    completed(batch)
                    Log.i("ChessVision","LITE_REVIEW completed seq=${pending.sequence},${second.sequence} age=${end-second.elapsed} ms=${end-started}")
                } }
            } catch(error: Exception) { Log.w("ChessVision","LITE_REVIEW_FAILED",error) }
            finally {
                pending.image.recycle();second.image.recycle()
                synchronized(this) { busy=false }
            }
        }
    }
    private fun clearPending() { first?.image?.recycle();first=null }
    @Synchronized fun invalidate() { generation++;clearPending();conflictSince=null }
    @Synchronized override fun close() {
        if(closed) return
        closed=true;invalidate()
        worker.execute { engine?.close();engine=null }
        worker.shutdown()
    }
}
