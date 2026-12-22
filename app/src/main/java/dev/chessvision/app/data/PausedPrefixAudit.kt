package dev.chessvision.app.data

import android.content.Context
import dev.chessvision.app.recovery.ObservedPrefix
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.session.*
import dev.chessvision.app.video.AnalysisTimer
import dev.chessvision.app.storage.PreservedWorking

/** Only for a closed, intact run with compatible camera conflicts. Capture all
 * preconditions before leaving the serial writer and check them at commit. */
internal data class PausedPrefixAudit(
    val basis:HistoryBasis,val revision:Long,val issue:ProtocolIssueRow,
    val run:JournalRunRow,val end:Long,val clip:String?,
    val pending:List<ProtocolIssueRow> = listOf(issue)
) {
    companion object {
        fun capture(db:GameDatabase,game:SavedGame):PausedPrefixAudit? {
            if(game.status!=SessionStatus.PAUSED || game.result!="*" || game.provisionalSan!=null) return null
            val dao=db.journal()
            val pending=dao.pendingIssues(game.id)
            val issue=pending.firstOrNull() ?: return null
            if(issue.state!="UNRESOLVED") return null
            if(issue.reason!="CONFLICT" && issue.reason!="FRAME_GAP") {
                // Allow the unfinished tail left by the journal-only version.
                if(issue.reason!="REVIEW_TAIL") return null
                val old=dao.revisions(game.id).lastOrNull() ?: return null
                if(old.runId!=issue.runId || listOf("RECOVERY_OBSERVED_V1 ","RECOVERY_OBSERVED_V2 ","RECOVERY_OBSERVED_V3 ").none { old.origin.startsWith(it) }) return null
            }
            val run=RecoveryWindows(db,true).eligible(issue,issue.runId)?.singleOrNull() ?: return null
            if(run.limited || run.endReason!="PAUSED_OR_REVIEWED") return null
            val end=dao.lastFrame(run.id)?.sequence ?: return null
            if(end!=run.frameCount || issue.startSequence==null) return null
            val basis=HistoryBasis.of(game)
            val anchor=GameHistory.sans(issue.anchorMoves)
            if(basis.sans.take(anchor.size)!=anchor ||
                GameHistory.replay(game.startFen,issue.anchorMoves).fen!=issue.anchorFen) return null
            val windows=RecoveryWindows(db,true)
            for(other in pending.drop(1)) {
                if(other.state!="UNRESOLVED" || other.runId!=run.id ||
                    other.reason !in setOf("CONFLICT","FRAME_GAP") ||
                    other.startSequence==null || other.startSequence<issue.startSequence ||
                    windows.onsetSequence(other) !in other.startSequence..end) return null
                val prefix=GameHistory.sans(other.anchorMoves)
                if(prefix.size<anchor.size || basis.sans.take(prefix.size)!=prefix ||
                    GameHistory.replay(game.startFen,other.anchorMoves).fen!=other.anchorFen) return null
            }
            val clip=dao.nearestVideo(run.id,issue.startSequence)?.videoFile?.takeIf { name ->
                game.videos.any { it.fileName==name && it.status==VideoStatus.READY }
            }
            return PausedPrefixAudit(basis,dao.revisionCount(game.id),issue,run,end,clip,pending)
        }
    }

    fun examine(db:GameDatabase,context:Context?=null,onReview:(Long,Int)->Unit={_,_->},
        onMedia:(PrefixMedia,List<RecoveryFrame>)->Unit={_,_->},
        measure:((PrefixMedia)->List<RecoveryFrame>)?=null,timer:AnalysisTimer?=null,
        onPass:(PrefixMedia,Int,Int)->Unit={_,_,_->},onExpand:(PrefixMedia)->Unit={},
        cancelled:()->Boolean={false}):ObservedPrefix.Proof? {
        val dao=db.journal()
        val onset=RecoveryWindows(db,true).onsetSequence(issue)
        var start=requireNotNull(issue.startSequence)
        // The candidate on the last good frame may have first appeared
        // before the issue. Use only the contiguous identical anchor.
        val initial=dao.frame(run.id,start) ?: return null
        while(start>1) {
            val prior=dao.frame(run.id,start-1) ?: return null
            if(prior.anchorFen!=issue.anchorFen || prior.anchorMoves!=issue.anchorMoves ||
                initial.elapsedMs-prior.elapsedMs>6000) break
            start--
        }
        val frames=sequence {
            var next=start
            while(next<=end) {
                check(!cancelled())
                val page=dao.recoveryPage(run.id,next,end)
                check(page.isNotEmpty())
                for(row in page) {
                    check(row.sequence==next++ && row.droppedCount==0 && row.kind!="STALE_HISTORY")
                    yield(RecoveryFrame(row.sequence,row.elapsedMs,row.imageTimestampNs,emptyList(),run.id,
                        encodedInputs=row.evidence))
                }
            }
        }
        var stalled:Long?=null
        val base=ObservedPrefix.checkWindow(issue.anchorFen,frames,onset,onStall={ stalled=it })
        val paired=if(clip==null || context==null || base?.result!=null) base else {
            val review=PrefixArchiveReview(context,dao,run,clip,onReview,cancelled)
            val extended=ObservedPrefix.checkWindow(issue.anchorFen,frames,onset,review,
                reviewAfter=base?.moves?.lastOrNull()?.second ?: 0)
            if(base==null || extended!=null && extended.moves.size>base.moves.size &&
                extended.moves.take(base.moves.size)==base.moves) extended else base
        }
        // A previously verified tail may sit still for minutes. With only
        // one observed move, there is no proof yet, but we do know where
        // the journal stopped. The timestamp selects photos only.
        val target=if(issue.reason=="REVIEW_TAIL" && paired==null) stalled else null
        val plan=if(context!=null) PrefixMedia.plan(this,dao,onset,paired,target) else null
        val proof=if(plan==null || context==null) paired else try {
            // A complete initial scan has already checked the closed journal.
            // Read context before a delayed commit only for the media audit.
            val first=requireNotNull(dao.frame(run.id,onset))
            var since=onset
            while(since>1) {
                val prior=dao.frame(run.id,since-1) ?: break
                if(prior.videoFile!=clip || prior.videoOffsetMs==null) break
                since--
                if(prior.videoOffsetMs<=plan.fromMs) break
            }
            val journal=mutableListOf<RecoveryFrame>()
            val origin=first.elapsedMs-requireNotNull(first.videoOffsetMs)
            while(since<=end) {
                check(!cancelled())
                val page=dao.recoveryPage(run.id,since,end)
                check(page.isNotEmpty())
                for(row in page) {
                    val ms=requireNotNull(row.videoOffsetMs)
                    check(row.videoFile==clip && row.sequence==since++ && row.droppedCount==0 &&
                        row.kind!="STALE_HISTORY" && kotlin.math.abs((row.elapsedMs-ms)-origin)<=100)
                    journal+=RecoveryFrame(row.sequence,ms,row.imageTimestampNs,emptyList(),run.id,encodedInputs=row.evidence)
                }
            }
            val anchorSize=GameHistory.sans(issue.anchorMoves).size
            val file=java.io.File(context.filesDir,"recordings/${plan.clip}")
            val size=file.length()
            val stamp=file.lastModified()
            val measurements=mutableListOf<Pair<PrefixMedia,List<RecoveryFrame>>>()
            val result=plan.recheck(issue.anchorFen,paired,journal,onset,cancelled,read={ window ->
                val samples=measure?.invoke(window) ?: window.read(context,cancelled,timer)
                check(!cancelled())
                measurements+=window to samples
                samples
            },onPass={ window,was,now -> onPass(window,anchorSize+was,anchorSize+now) },
                onError={ android.util.Log.w("ChessVision","PREFIX_WINDOW_UNAVAILABLE",it) },onExpand=onExpand)
            check(!cancelled() && file.isFile && file.length()==size && file.lastModified()==stamp)
            for((window,samples) in measurements) onMedia(window,samples)
            result
        } catch(e:Exception) {
            if(cancelled()) throw e
            android.util.Log.w("ChessVision","PREFIX_WINDOW_UNAVAILABLE",e)
            paired
        }
        if(proof==null) return null
        val line=GameHistory.sans(issue.anchorMoves)+proof.moves.map { it.san }
        val endpoint=proof.reply ?: proof.moves.last()
        if(endpoint.second<onset || !compatible(line,proof)) return null
        return proof
    }

    // Several issues can leave the export behind already stored moves.
    // Advance only its verified boundary if the proof stops inside them.
    private fun compatible(line:List<String>,proof:ObservedPrefix.Proof):Boolean {
        if(line.size>basis.sans.size) return line.take(basis.sans.size)==basis.sans
        if(line!=basis.sans.take(line.size)) return false
        if(proof.result!=null) return line.size==basis.sans.size
        if(pending.size<2 || line.size<=GameHistory.sans(issue.anchorMoves).size) return false
        val reply=proof.reply ?: return false
        return line.size==basis.sans.size || reply.san==basis.sans[line.size]
    }

    fun apply(db:GameDatabase,proof:ObservedPrefix.Proof,now:Long):Boolean {
        var saved=false
        db.runInTransaction {
            val repository=RoomGameRepository(db)
            val game=repository.get(basis.id) ?: return@runInTransaction
            if(capture(db,game)!=this) return@runInTransaction
            val line=GameHistory.sans(issue.anchorMoves)+proof.moves.map { it.san }
            if(!compatible(line,proof)) return@runInTransaction
            val observation=GameHistory.replay(game.startFen,line.joinToString(" "))
            val last=proof.moves.last().second
            val checked=GameHistory.withObservation(game,observation,now)
            val anchorSize=line.size-proof.moves.size
            val timed=checked.moves.mapIndexed { index,move ->
                if(index<game.moves.size) move else {
                    val step=proof.moves[index-anchorSize]
                    val source=requireNotNull(db.journal().frame(run.id,step.second))
                    val delta=step.mediaUs?.let { it.second/1000-requireNotNull(source.videoOffsetMs) } ?: 0L
                    move.copy(observedAtMs=source.wallMs+delta)
                }
            }
            val update=if(line.size<game.moves.size) game.copy(updatedAtMs=now)
                else checked.copy(moves=timed,result=proof.result ?: game.result)
            // A new revision must not hide an earlier independent board edit.
            // Read it only after the decision, never as recognition evidence.
            val variants=PreservedWorking.read(db,game).filter { it.reviewFen!=null }
            val audit=proof.moves.joinToString(",") { "${it.first}-${it.second}" }
            val reply=proof.reply?.let { " reply=${it.san}@${it.first}-${it.second}" }.orEmpty()
            val sources=(proof.moves+listOfNotNull(proof.reply)).filter { it.jpeg.isNotEmpty() }
            val archive=if(sources.isEmpty()) "" else " clip=$clip jpeg="+sources.joinToString(",") {
                "${it.first}-${it.second}="+it.jpeg.joinToString("+")
            }
            val media=(proof.moves+listOfNotNull(proof.reply)).mapNotNull { it.mediaUs }
            val times=if(media.isEmpty()) "" else " media=$clip ptsUs="+media.joinToString(",") { "${it.first}-${it.second}" }
            // Only close events reached by the actual evidence. A later
            // onset may share an earlier startSequence for context.
            val windows=RecoveryWindows(db,true)
            val endpoint=proof.reply?.second ?: last
            val covered=pending.filter { windows.onsetSequence(it)<=endpoint &&
                maxOf(windows.startSequence(it),1L)<=endpoint &&
                GameHistory.sans(it.anchorMoves).let { a -> line.take(a.size)==a } }
            if(issue !in covered || endpoint>end || proof.result!=null && covered.size!=pending.size) return@runInTransaction
            val resolved=covered.joinToString(",") { it.id }
            val forks=proof.moves.mapNotNull { step -> step.deferredAtMs?.let { "$it-${step.san}" } }
            val deferred=if(forks.isEmpty()) "" else " deferredMs="+forks.joinToString(",")
            val gaps=proof.moves.mapIndexedNotNull { i,step ->
                if(step.shortGap) "${anchorSize+i+1}@${step.mediaUs?.first}" else null
            }
            val bridges=if(gaps.isEmpty()) "" else " shortGapPlyUs="+gaps.joinToString(",")
            val anchors=(proof.moves+listOfNotNull(proof.reply)).mapIndexedNotNull { i,step ->
                step.checkpoint?.let { "${anchorSize+i+1}@$it" }
            }
            val checkpoints=if(anchors.isEmpty()) "" else " checkpointPlySeq="+anchors.joinToString(",")
            repository.saveHistory(update,"RECOVERY_OBSERVED_V4 issue=${issue.id} resolved=$resolved end=$end pairs=$audit$reply$archive$times$deferred$bridges$checkpoints",run.id)
            if(variants.isNotEmpty()) db.storage().variants(SavedWorkingVariantsRow(game.id,game.startFen,
                update.moves.joinToString(" ") { it.san },db.journal().revisionCount(game.id),PreservedWorking.encode(variants)))
            val closed=covered.map { it.copy(state="RESOLVED") }
            if(proof.result!=null) {
                db.journal().issues(closed)
            } else {
                val tail=requireNotNull(db.journal().frame(run.id,last+1))
                db.journal().issues(closed.map { it.copy(endedAtMs=maxOf(it.startedAtMs,tail.wallMs)) } +
                    ProtocolIssueRow("${run.id}:review-tail:$last",game.id,run.id,tail.wallMs,run.endedWallMs,
                        "REVIEW_TAIL",observation.moves,observation.fen,"UNRESOLVED",tail.sequence))
            }
            saved=true
        }
        return saved
    }
}
