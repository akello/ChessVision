package dev.chessvision.app.video

/** Cheap image-change prepass. Each retained settled position contributes two
 * distinct capture times, 0.6–3 s apart, as required by HistoryRecovery.
 * A longer settled interval receives periodic pairs so subtle moves cannot
 * disappear behind the motion threshold. Raw archive rows remain untouched. */
object ArchiveFrameSelector {
    fun choose(elapsedMs:LongArray,change:DoubleArray,threshold:Double=1.2,minPairMs:Long=600,
        includeSparseFrames:Boolean=false):IntArray {
        require(elapsedMs.size==change.size && threshold>0 && minPairMs in 600..3000)
        if(elapsedMs.isEmpty()) return intArrayOf()
        require(elapsedMs.indices.drop(1).all { elapsedMs[it]>elapsedMs[it-1] })
        val chosen=sortedSetOf<Int>()
        fun pair(start:Int,end:Int) {
            val previous=(end-1 downTo start).firstOrNull { elapsedMs[end]-elapsedMs[it] in minPairMs..3000 }
                ?: (end-1 downTo start).firstOrNull { elapsedMs[end]-elapsedMs[it] in 600..3000 }
            if(previous!=null) { chosen+=previous;chosen+=end }
        }
        fun settled(start:Int,end:Int) {
            if(start<0 || end<=start) return
            pair(start,end)
            var target=elapsedMs[start]+10_000
            while(target<elapsedMs[end]-1_000) {
                val middle=(start..end).firstOrNull { elapsedMs[it]>=target } ?: break
                pair(start,middle)
                target+=10_000
            }
        }
        var start=0
        for(index in 1..elapsedMs.size) {
            val closed=index==elapsedMs.size || change[index]>threshold ||
                elapsedMs[index]-elapsedMs[index-1]>3000
            if(closed) {
                settled(start,index-1)
                start=if(index<elapsedMs.size && change[index]<=threshold) index else index+1
            }
        }
        if(includeSparseFrames) {
            // After retention, isolated samples may all differ because a move
            // happened between them. Requiring a settled pair here would erase
            // that entire interval before the model/search can inspect it.
            // Selecting a real frame grants no stability/legality confidence.
            for(index in elapsedMs.indices) {
                val before=index==0 || elapsedMs[index]-elapsedMs[index-1]>=600
                val after=index==elapsedMs.lastIndex || elapsedMs[index+1]-elapsedMs[index]>=600
                if(before && after) chosen+=index
            }
        }
        chosen+=elapsedMs.lastIndex // EOF is always audited, even if the board was disturbed.
        return chosen.toIntArray()
    }
}
