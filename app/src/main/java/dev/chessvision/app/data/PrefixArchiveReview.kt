package dev.chessvision.app.data

import android.content.Context
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.ObservedPrefix
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.video.ArchiveLiteObservations
import dev.chessvision.app.vision.LiteReviewEngine

/** Read-only, local to one paused audit. Selection depends on timestamps alone. */
internal class PrefixArchiveReview(
    private val context:Context, private val dao:JournalDao, private val run:JournalRunRow,
    private val clip:String, private val progress:(Long,Int)->Unit, private val cancelled:()->Boolean
):ObservedPrefix.Review {
    private val scan by lazy { FrameArchive.scan(context,run.gameId,clip) }

    private fun exact(frame:RecoveryFrame):FrameArchive.Row? {
        if(frame.runId!=run.id) return null
        val row=dao.frame(run.id,frame.sequence) ?: return null
        if(row.videoFile!=clip) return null
        return scan.rows.singleOrNull { it.timestampNs==frame.imageTimestampNs &&
            it.elapsedMs==row.videoOffsetMs && it.captureElapsedMs==frame.elapsedMs }
    }

    override fun read(first:RecoveryFrame,second:RecoveryFrame):List<RecoveryFrame> {
        check(!cancelled())
        try {
            if(scan.malformedRows!=0) return emptyList()
            val left=exact(first) ?: return emptyList()
            val right=exact(second) ?: return emptyList()
            if(scan.droppedIntervals.any { it.first<=right.elapsedMs && it.last>=left.elapsedMs }) return emptyList()
            val mid=scan.rows.asSequence().filter {
                it.elapsedMs in left.elapsedMs+500..right.elapsedMs-500 && it.captureElapsedMs!=null
            }.minByOrNull { kotlin.math.abs(it.elapsedMs-(left.elapsedMs+right.elapsedMs)/2) } ?: return emptyList()
            val images=mutableListOf<RecoveryFrame>()
            ArchiveLiteObservations(context,LiteReviewEngine.postGameThreads).measure(
                run.gameId,clip,listOf(left,mid,right),cancelled) { row,index,image ->
                progress(row.elapsedMs,index+1)
                images+=image
            }
            return images
        } catch(error:Exception) {
            if(cancelled()) throw error
            android.util.Log.w("ChessVision","PREFIX_ARCHIVE_UNAVAILABLE",error)
            return emptyList()
        }
    }
}
