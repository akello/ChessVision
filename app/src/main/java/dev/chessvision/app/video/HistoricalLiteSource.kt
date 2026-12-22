package dev.chessvision.app.video

import android.content.Context
import android.graphics.BitmapFactory
import dev.chessvision.app.vision.NanoChessQEngine
import android.media.MediaMetadataRetriever
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryFrame
import java.io.File

/** Reuses each usable archive interval; decodes only the missing media ranges. */
class HistoricalLiteSource(private val context:Context,private val liteThreads:Int=1,
    private val timer:AnalysisTimer?=null) {
    fun read(gameId:String,clipName:String,file:File,passId:String,cancelled:()->Boolean,
        fromUs:Long=0,throughUs:Long=Long.MAX_VALUE,measuredTimes:List<Long> = emptyList(),
        videoStepUs:Long=1_000_000,denseTerminal:Boolean=true,
        allowOpeningReferenceScan:Boolean=true,
        jpegSpacingMs:Long?=null,refineJpegTimes:List<Long>?=null,onRange:(HistoricalMediaPlan.Range)->Unit={},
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
        val start=(fromUs+999)/1000
        val end=if(throughUs==Long.MAX_VALUE) duration else throughUs/1000
        // The targeted pass may start/end between two photos. Do not open
        // a decoder just for sub-second margins at a covered window edge.
        val local=if(jpegSpacingMs!=null) rows.filter { it.elapsedMs in start..end } else emptyList()
        val first=local.firstOrNull()?.elapsedMs?.takeIf { it-start<1000 } ?: start
        val last=local.lastOrNull()?.elapsedMs?.takeIf { end-it<1000 } ?: end
        val ranges=HistoricalMediaPlan.plan(measuredTimes,rows.map { it.elapsedMs },duration,first,last,
            unavailableJpeg=scan.droppedIntervals,refineJpegTimes=refineJpegTimes)
        val anchor=FrameArchive.anchor(context,gameId,clipName)
        // Estimate unopened ranges at the nominal sampling interval. Replace the
        // current JPEG estimate with the actual count after motion selection.
        val estimates=ranges.map { range ->
            when(range.source) {
                HistoricalMediaPlan.Source.CACHE -> 0L
                HistoricalMediaPlan.Source.JPEG -> 1+(range.throughMs-range.fromMs)/1000
                HistoricalMediaPlan.Source.VIDEO -> 1+(range.throughMs-range.fromMs)*1000/videoStepUs.coerceAtLeast(1)
            }
        }
        var later=estimates.sum()
        var sequence=0L
        var lastPts=fromUs-1
        var complete=false
        fun accept(frame:RecoveryFrame) {
            check(!cancelled()) { "VIDEO_CANCELLED" }
            val pts=frame.imageTimestampNs/1000
            check(pts>=fromUs && pts<=throughUs && pts>lastPts) { "Invalid historical media time" }
            consume(frame.copy(sequence=++sequence,runId=passId))
            timer?.advance(pts/1000,frame.inputs.any(dev.chessvision.app.recovery.WorkingHistoryReplay::valid))
            lastPts=pts
        }
        // Keep a single verified JPEG reference across MP4 holes. Decoder
        // images have a different aspect ratio and their own tracker.
        var jpegGeometry:NanoChessQEngine?=null
        fun geometry():NanoChessQEngine {
            return jpegGeometry ?: NanoChessQEngine(context,historical=true).also { engine ->
                jpegGeometry=engine
                if(anchor!=null) BitmapFactory.decodeFile(anchor.image.absolutePath)?.let { image ->
                    try { engine.seedArchivedAnchor(image,anchor.fit) } finally { image.recycle() }
                }
            }
        }
        try {
            for((index,range) in ranges.withIndex()) {
                check(!cancelled()) { "VIDEO_CANCELLED" }
                val final=index==ranges.lastIndex
                onRange(range)
                if(range.source==HistoricalMediaPlan.Source.CACHE) continue
                later-=estimates[index]
                if(range.source==HistoricalMediaPlan.Source.VIDEO)
                    timer?.media(AnalysisProgress.Stage.VIDEO,estimates[index],later,range.fromMs)
                android.util.Log.i("ChessVision","HISTORICAL_RANGE source=${range.source} fromMs=${range.fromMs} throughMs=${range.throughMs}")
                val end=when(range.source) {
                    HistoricalMediaPlan.Source.JPEG -> ArchiveLiteObservations(context,liteThreads,timer).read(gameId,clipName,passId,
                        cancelled,endMs=range.throughMs,startMs=range.fromMs,laterFrames=later,
                        sharedGeometry=geometry(),sampleSpacingMs=jpegSpacingMs,progress=::accept)
                    HistoricalMediaPlan.Source.VIDEO -> VideoLiteObservations(context,liteThreads).read(file,passId,cancelled,
                        endUs=if(final && throughUs==Long.MAX_VALUE) Long.MAX_VALUE else minOf(throughUs,(range.throughMs+1)*1000-1),
                        startUs=range.fromMs*1000,anchor=anchor,sampleStepUs=videoStepUs,denseTerminal=denseTerminal,
                        allowOpeningReferenceScan=allowOpeningReferenceScan,onVideoRead=onVideoRead,consume=::accept)
                    HistoricalMediaPlan.Source.CACHE -> error("Cache intervals must not be read")
                }
                if(final && (throughUs==Long.MAX_VALUE || throughUs>=duration*1000))
                    complete=if(range.source==HistoricalMediaPlan.Source.JPEG) end.ptsUs>=0 else end.complete
            }
        } finally { jpegGeometry?.close() }
        return VideoFrames.End(lastPts,complete)
    }
}
