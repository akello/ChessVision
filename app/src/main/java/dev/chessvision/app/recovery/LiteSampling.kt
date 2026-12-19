package dev.chessvision.app.recovery

import dev.chessvision.app.journal.ReviewedBatch

/** Scheduling only. No probabilities or expected pieces are carried into Lite. */
internal class LiteSampling {
    private var previous:String?=null
    private var last=-1L
    private val changes=java.util.TreeSet<Long>()
    private val offsets=LinkedHashMap<Long,Long>()

    private fun mark(ms:Long) {
        changes.add(ms)
        if(changes.size>8192) changes.pollFirst()
    }

    var requested=false
        private set

    fun observe(ms:Long,p:FloatArray?,diverged:Boolean,captured:Long=ms) {
        if(ms<0 || ms<=last) return
        offsets[captured]=ms
        if(offsets.size>256) offsets.remove(offsets.keys.first())
        val map=p?.let(WorkingObservationGate::colors)
        val before=previous
        if(map==null || before==null || ms-last>5000 || map.indices.count { map[it]!=before[it] }>=2) {
            mark(ms)
        }
        last=ms
        previous=map
        if(diverged && !requested) { requested=true;mark(ms) }
    }

    fun review(batch:ReviewedBatch) {
        val maps=batch.frames.flatMap { it.inputs }.map { it.probabilities?.let(WorkingObservationGate::colors) }
        if(maps.size==4 && (null in maps || maps.distinct().size>1)) {
            requested=true
            batch.frames.forEach { frame -> offsets[frame.elapsedMs]?.let(::mark) }
        }
    }

    /** Cover changed positions densely, with a periodic check even on a static
     * Nano map. Wait for the following observation before skipping a sample. */
    fun window():Window=Window(last,changes.toLongArray())

    class Window(val through:Long,private val changes:LongArray) {
        fun includes(ms:Long):Boolean {
            if(ms%12000<2000 || ms+3000>=through || changes.isEmpty() || ms<changes.first()) return true
            val i=changes.binarySearch(ms-3000)
            return i>=0 || (changes.getOrNull(-i-1) ?: Long.MAX_VALUE)<=ms+3000
        }
    }
}
