package dev.chessvision.app.video

import android.content.Context
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryResult

/** One archive, one incremental historical proof chain. Worker confined. */
class ArchiveReviewSession(context:Context, val gameId:String, val clipName:String,
    startFen:String,val anchorSans:List<String> = emptyList(),val firstIndex:Int=0,
    val issueId:String=""):AutoCloseable {
    data class Advance(val state:String,val processed:Int,val total:Int,
        val sans:List<String>,val proof:RecoveryResult?,val endpoint:FrameArchive.Row?)
    private val observations=ArchiveObservations(context,gameId,clipName,firstIndex)
    private var latestProof:RecoveryResult?=null
    private val history=VideoHistory(startFen) { _,proof -> latestProof=proof }

    fun advance(cancelled:()->Boolean={false}):Advance {
        val progress=observations.process(cancelled=cancelled) { history.accept(it) }
        if(progress.processed>0 && progress.state=="READY") history.finish()
        val proof=latestProof?.takeIf { it.status=="UNIQUE" &&
            history.provedThrough==progress.processed.toLong() &&
            it.references.lastOrNull()?.sequence==progress.processed.toLong() }
        return Advance(progress.state,progress.processed,progress.total,anchorSans+history.sans,
            proof,progress.lastRow.takeIf { proof!=null })
    }
    override fun close()=observations.close()
}
