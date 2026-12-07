package dev.chessvision.app.recovery

/** Holds only signatures/timestamps, never cached tensors or an accepted chess position. */
class RecoveryEndpointHint {
    private data class Sample(val sequence: Long, val elapsed: Long, val stamp: Long, val key: String)
    private val recent=java.util.ArrayDeque<Sample>()
    private var generation: Pair<String,Long>?=null
    private val reader=HistoryRecovery()

    fun observe(epoch: Long, frame: RecoveryFrame): Boolean {
        val current=frame.runId to epoch
        if(generation!=current) { recent.clear();generation=current }
        val key=reader.endpointKey(frame)
        if(key==null) { recent.clear();return false }
        val prior=recent.peekLast()
        if(prior!=null && (frame.sequence!=prior.sequence+1 || key!=prior.key ||
                frame.imageTimestampNs<=prior.stamp || frame.elapsedMs-prior.elapsed !in 1..3000)) recent.clear()
        while(recent.isNotEmpty() && frame.elapsedMs-recent.first().elapsed>3000) recent.removeFirst()
        val ready=recent.any { frame.elapsedMs-it.elapsed>=500 }
        recent.addLast(Sample(frame.sequence,frame.elapsedMs,frame.imageTimestampNs,key))
        while(recent.size>512) recent.removeFirst()
        return ready
    }
}
