package dev.chessvision.app.data

import android.content.Context
import dev.chessvision.app.recovery.ObservedPrefix
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.video.HistoricalLiteSource
import dev.chessvision.app.video.AnalysisTimer
import dev.chessvision.app.vision.LiteReviewEngine
import java.io.File

/** A local, independent measurement around the first unresolved observation.
 * Only recording offsets select samples. No moves from the working beam. */
internal data class PrefixMedia(val gameId:String,val clip:String,val fromMs:Long,val throughMs:Long) {
    companion object {
        fun plan(audit:PausedPrefixAudit,dao:JournalDao,onset:Long,base:ObservedPrefix.Proof?,
            stalledElapsedMs:Long?=null):PrefixMedia? {
            val clip=audit.clip ?: return null
            if(base?.result!=null || clip!=File(clip).name) return null
            fun offset(sequence:Long)=dao.frame(audit.run.id,sequence)?.takeIf { it.videoFile==clip }
                ?.videoOffsetMs?.takeIf { it>=0 }
            val end=offset(audit.end) ?: return null
            val usual=offset(base?.reply?.second ?: onset) ?: return null
            val center=if(stalledElapsedMs!=null && base==null && audit.issue.reason=="REVIEW_TAIL") {
                val first=dao.frame(audit.run.id,onset) ?: return null
                (usual+(stalledElapsedMs-first.elapsedMs)).coerceIn(usual,end)
            } else usual
            // Keep the full lead-in for geometry and working replay. Cutting
            // at a journal row also shifts the sampling grid on fast moves.
            val from=maxOf(0L,center-8000)
            val through=minOf(end,center+20000)
            if(through-center<1000 || through-from<1500) return null
            return PrefixMedia(audit.basis.id,clip,from,through)
        }
    }

    /** The overlap belongs to the previous window. Its frames remain on
     * the timeline and must not become extra temporal votes. */
    fun next(stallMs:Long,endMs:Long):PrefixMedia? {
        val from=maxOf(throughMs+1,stallMs-8000)
        val through=minOf(endMs,stallMs+20000)
        if(through-from<1000 || stallMs>endMs) return null
        return copy(fromMs=from,throughMs=through)
    }

    fun read(context:Context,cancelled:()->Boolean,timer:AnalysisTimer?=null,progress:(RecoveryFrame)->Unit={}):List<RecoveryFrame> {
        val file=File(context.filesDir,"recordings/$clip")
        require(file.isFile)
        val length=file.length()
        val modified=file.lastModified()
        val samples=mutableListOf<RecoveryFrame>()
        HistoricalLiteSource(context,LiteReviewEngine.postGameThreads,timer).read(gameId,clip,file,"prefix-$clip",
            cancelled,fromUs=fromMs*1000,throughUs=throughMs*1000,videoStepUs=500000,
            denseTerminal=false,allowOpeningReferenceScan=false,jpegSpacingMs=650) {
            samples+=it
            progress(it)
        }
        check(!cancelled() && file.length()==length && file.lastModified()==modified)
        return samples
    }
}

/** One proof and one revision across all probes. A failed later probe
 * preserves the previous result. Cancellation invalidates the whole job. */
internal fun PrefixMedia.recheck(anchor:String,base:ObservedPrefix.Proof?,journal:List<RecoveryFrame>,
    onset:Long,cancelled:()->Boolean,read:(PrefixMedia)->List<RecoveryFrame>,
    onPass:(PrefixMedia,Int,Int)->Unit={_,_,_->},
    onError:(Exception)->Unit={},onExpand:(PrefixMedia)->Unit={}):ObservedPrefix.Proof? {
    var best=base
    val all=mutableListOf<RecoveryFrame>()
    val ranges=mutableListOf<LongRange>()
    var plan=this
    var expanded=false
    while((best?.moves?.size ?: 0)<256 && best?.result==null) {
        check(!cancelled())
        val before=best?.moves.orEmpty()
        val fresh=try { read(plan) } catch(e:Exception) {
            if(cancelled()) throw e
            onError(e)
            break
        }
        check(!cancelled())
        if(fresh.isEmpty() || fresh.withIndex().any { (i,f) ->
                f.sequence!=i+1L || f.runId!="prefix-$clip" || f.elapsedMs !in plan.fromMs..plan.throughMs
            } || fresh.zipWithNext().any { (a,b) -> a.elapsedMs>=b.elapsedMs }) break
        ranges+=plan.fromMs..plan.throughMs
        for(frame in fresh) all+=frame.copy(sequence=all.size+1L)
        var stall:Long?=null
        var needsReply=false
        val proof=ObservedPrefix.extend(anchor,base,all,journal,onset,plan.throughMs,ranges,
            onMissingReply={ needsReply=true },onStall={ stall=it })
        check(!cancelled())
        val line=proof?.moves.orEmpty()
        val compatible=line.size>=before.size && before.indices.all { before[it].san==line[it].san } &&
            (best?.reply==null || best.reply.san==(line.getOrNull(before.size) ?: proof?.reply)?.san)
        val progress=compatible && line.size>before.size
        if(progress) best=proof
        val end=journal.last().elapsedMs
        // Complete the same probe once, without duplicating any PTS or
        // accepting its provisional step. Re-run from the original anchor.
        val extra=if(needsReply && compatible && !expanded) plan.next(plan.throughMs,end) else null
        if(extra!=null) {
            if(progress) onPass(plan,before.size,line.size)
            onExpand(extra)
            expanded=true
            plan=extra
            continue
        }
        onPass(plan,before.size,best?.moves?.size ?: 0)
        if(!progress) break
        expanded=false
        plan=plan.next(stall ?: break,end) ?: break
    }
    return best
}
