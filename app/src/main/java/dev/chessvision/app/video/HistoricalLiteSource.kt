package dev.chessvision.app.video

import android.content.Context
import android.media.MediaMetadataRetriever
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryFrame
import java.io.File

/** Reuses each usable archive interval; decodes only the missing media ranges. */
class HistoricalLiteSource(private val context:Context,private val liteThreads:Int=1) {
    fun read(gameId:String,clipName:String,file:File,passId:String,cancelled:()->Boolean,
        fromUs:Long=0,throughUs:Long=Long.MAX_VALUE,measuredTimes:List<Long> = emptyList(),
        videoStepUs:Long=1_000_000,denseTerminal:Boolean=true,
        allowOpeningReferenceScan:Boolean=true,
        onRange:(HistoricalMediaPlan.Range)->Unit={},
        onVideoRead:(Long,Long)->Unit={_,_->},consume:(RecoveryFrame)->Unit):VideoFrames.End {
        require(fromUs>=0 && throughUs>=fromUs)
        val duration=MediaMetadataRetriever().use { reader ->
            reader.setDataSource(file.absolutePath)
            requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
        }
        val scan=FrameArchive.scan(context,gameId,clipName)
        // Queue DROP uncertainty is bounded by neighboring image timestamps.
        // Corrupt index metadata remains conservative: its times cannot be trusted.
        val rows=if(scan.malformedRows==0) scan.rows else emptyList()
        val ranges=HistoricalMediaPlan.plan(measuredTimes,rows.map { it.elapsedMs },duration,
            (fromUs+999)/1000,if(throughUs==Long.MAX_VALUE) duration else throughUs/1000,
            unavailableJpeg=scan.droppedIntervals)
        val anchor=FrameArchive.anchor(context,gameId,clipName)
        var sequence=0L
        var lastPts=fromUs-1
        var complete=false
        fun accept(frame:RecoveryFrame) {
            check(!cancelled()) { "VIDEO_CANCELLED" }
            val pts=frame.imageTimestampNs/1000
            check(pts>=fromUs && pts<=throughUs && pts>lastPts) { "Invalid historical media time" }
            consume(frame.copy(sequence=++sequence,runId=passId))
            lastPts=pts
        }
        for((index,range) in ranges.withIndex()) {
            check(!cancelled()) { "VIDEO_CANCELLED" }
            val final=index==ranges.lastIndex
            onRange(range)
            if(range.source==HistoricalMediaPlan.Source.CACHE) continue
            android.util.Log.i("ChessVision","HISTORICAL_RANGE source=${range.source} fromMs=${range.fromMs} throughMs=${range.throughMs}")
            val end=when(range.source) {
                HistoricalMediaPlan.Source.JPEG -> ArchiveLiteObservations(context,liteThreads).read(gameId,clipName,passId,
                    cancelled,endMs=range.throughMs,startMs=range.fromMs,progress=::accept)
                HistoricalMediaPlan.Source.VIDEO -> VideoLiteObservations(context,liteThreads).read(file,passId,cancelled,
                    endUs=if(final && throughUs==Long.MAX_VALUE) Long.MAX_VALUE else minOf(throughUs,(range.throughMs+1)*1000-1),
                    startUs=range.fromMs*1000,anchor=anchor,sampleStepUs=videoStepUs,denseTerminal=denseTerminal,
                    allowOpeningReferenceScan=allowOpeningReferenceScan,onVideoRead=onVideoRead,consume=::accept)
                HistoricalMediaPlan.Source.CACHE -> error("Cache intervals must not be read")
            }
            if(final && (throughUs==Long.MAX_VALUE || throughUs>=duration*1000))
                complete=if(range.source==HistoricalMediaPlan.Source.JPEG) end.ptsUs>=0 else end.complete
        }
        return VideoFrames.End(lastPts,complete)
    }
}
