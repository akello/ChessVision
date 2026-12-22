package dev.chessvision.app.video

/** Inclusive media milliseconds, independent of board positions or expected SAN.
 * Cache coverage wins; JPEGs fill its holes; only remaining holes need decoding. */
object HistoricalMediaPlan {
    enum class Source { CACHE, JPEG, VIDEO }
    data class Range(val source:Source,val fromMs:Long,val throughMs:Long)

    fun plan(measuredTimes:List<Long>,jpegTimes:List<Long>,durationMs:Long,
        fromMs:Long=0,throughMs:Long=durationMs,unavailableJpeg:List<LongRange> = emptyList(),
        refineJpegTimes:List<Long>?=null):List<Range> {
        require(fromMs>=0 && throughMs>=0 && durationMs>=0)
        val end=minOf(durationMs,throughMs)
        if(fromMs>end) return emptyList()
        // When a video-only measurement missed a transition, seek an
        // independent JPEG view. Never re-decode covered MP4 intervals.
        if(refineJpegTimes!=null && jpegTimes.isNotEmpty()) {
            val images=plan(refineJpegTimes,jpegTimes,durationMs,fromMs,end,unavailableJpeg)
            return images.flatMap { range ->
                if(range.source!=Source.VIDEO) listOf(range)
                else plan(measuredTimes,emptyList(),durationMs,range.fromMs,range.throughMs)
            }
        }
        // Plan the full cache first, then intersect: starting BETWEEN two cached
        // samples must not turn their already measured interval into a new hole.
        val cache=ArchiveCoverage.plan(measuredTimes.distinct().sorted(),durationMs,maxGapMs=4000)
        return buildList {
            for(range in cache) {
                val first=maxOf(fromMs,range.fromMs);val last=minOf(end,range.throughMs)
                if(first>last) continue
                if(range.source==ArchiveCoverage.Source.JPEG) add(Range(Source.CACHE,first,last))
                else for(part in ArchiveCoverage.plan(jpegTimes,last,first)) {
                    if(part.source==ArchiveCoverage.Source.VIDEO) add(Range(Source.VIDEO,part.fromMs,part.throughMs))
                    else {
                        var cursor=part.fromMs
                        for(gap in unavailableJpeg.sortedBy { it.first }) {
                            val a=maxOf(cursor,gap.first);val b=minOf(part.throughMs,gap.last)
                            if(a>b) continue
                            if(cursor<a) add(Range(Source.JPEG,cursor,a-1))
                            add(Range(Source.VIDEO,a,b));cursor=b+1
                        }
                        if(cursor<=part.throughMs) add(Range(Source.JPEG,cursor,part.throughMs))
                    }
                }
            }
        }
    }
}
