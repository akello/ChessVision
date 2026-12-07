package dev.chessvision.app.video

/** Inclusive media-clock ranges. Missing JPEG intervals use video; a LIMIT
 * marker does not invalidate earlier images. No model decisions enter this plan. */
object ArchiveCoverage {
    enum class Source { JPEG, VIDEO }
    data class Range(val source:Source,val fromMs:Long,val throughMs:Long)
    fun plan(times:List<Long>,durationMs:Long,fromMs:Long=0,maxGapMs:Long=3000):List<Range> {
        require(durationMs>=0 && fromMs>=0 && maxGapMs>0)
        require(times.zipWithNext().all { (a,b)->b>a } && times.all { it>=0 })
        if(fromMs>durationMs) return emptyList()
        val rows=times.filter { it in fromMs..durationMs }
        val out=mutableListOf<Range>()
        var cursor=fromMs
        var index=0
        while(index<rows.size) {
            val first=rows[index]
            var last=first
            while(index+1<rows.size && rows[index+1]-last<=maxGapMs) last=rows[++index]
            if(cursor<first) out+=Range(Source.VIDEO,cursor,first-1)
            out+=Range(Source.JPEG,first,last)
            cursor=last+1
            index++
        }
        if(cursor<=durationMs) out+=Range(Source.VIDEO,cursor,durationMs)
        return out
    }
}
