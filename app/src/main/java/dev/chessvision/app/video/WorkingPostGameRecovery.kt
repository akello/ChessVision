package dev.chessvision.app.video

import android.content.Context
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import dev.chessvision.app.storage.PreservedWorking
import java.io.File

/** Historical working repair, separate from the proof-based PGN reducer. */
class WorkingPostGameRecovery(private val context:Context,private val db:GameDatabase,
    private val timer:AnalysisTimer?=null,private val hint:WorkingHint?=null) {
    data class Metrics(val totalMs:Long,val initialReplayMs:Long,val measurementMs:Long,val finalReplayMs:Long,
        val cachedFrames:Int,val jpegFrames:Int,val videoFrames:Int,val repairFromMs:Long?,val initialFit:Double,
        val ranges:List<HistoricalMediaPlan.Range>)
    data class Result(val sans:List<String>,val rollbacks:Int,val measured:Int,val saved:Boolean,val metrics:Metrics,
        val outcome:ReplayOutcome)
    fun analyze(game:SavedGame,cancelled:()->Boolean,measureMissing:Boolean=true,
        progress:(Long,Int)->Unit={_,_->}):Result {
        val started=System.nanoTime()
        fun elapsed(since:Long)=(System.nanoTime()-since)/1_000_000
        require(game.status!=SessionStatus.ACTIVE)
        val clip=game.videos.single();require(clip.status==VideoStatus.READY && clip.fileName==File(clip.fileName).name)
        val file=File(context.filesDir,"recordings/${clip.fileName}")
        val store=VideoAnalysisStore(db)
        val pass=store.start(game,file)
        val confirmed=game.moves.map { it.san }
        val previous=GameHistory.sans(db.working().summary(game.id)?.bestSans.orEmpty())
        fun checkActive() { check(!cancelled()) { "WORKING_REPLAY_CANCELLED" } }
        try {
            hint?.validate(game,pass.revisions)
            val originals=mutableListOf<WorkingHistoryReplay.Frame>()
            val runs=db.journal().runs(game.id)
            for(run in runs) {
                val end=db.journal().lastFrame(run.id)?.sequence ?: continue
                var since=1L
                while(since<=end) {
                    checkActive()
                    val page=db.journal().recoveryPage(run.id,since,end)
                    check(page.isNotEmpty()) { "WORKING_JOURNAL_GAP" }
                    for(row in page) {
                        check(row.sequence==since++) { "WORKING_JOURNAL_GAP" }
                        if(row.videoFile!=clip.fileName || row.videoOffsetMs==null || row.videoOffsetMs<0) continue
                        val prefix=GameHistory.sans(row.anchorMoves)
                        check(prefix==confirmed.take(prefix.size)) { "WORKING_CHANGED_PREFIX" }
                        val inputs=if(row.kind!="STALE_HISTORY") row.evidence?.let(EvidenceCodec::decode) ?: emptyList() else emptyList()
                        originals+=WorkingHistoryReplay.Frame(row.videoOffsetMs,inputs,row.selectedInput,prefix)
                    }
                }
            }
            check(originals.isNotEmpty()) { "NO_WORKING_VIDEO_OBSERVATIONS" }
            val cached=mutableListOf<WorkingHistoryReplay.Frame>()
            for(old in db.videoAnalysis().allForGame(game.id)) {
                if(old.id==pass.id || old.sha256!=pass.sha256 || old.fileName!=pass.fileName ||
                    old.startFen!=pass.startFen || old.basisMoves!=pass.basisMoves ||
                    old.revisions!=pass.revisions || old.journalBoundary!=pass.journalBoundary ||
                    old.basisResult!=pass.basisResult || old.basisCandidate!=pass.basisCandidate ||
                    old.basisFinished!=pass.basisFinished) continue
                var since=1L
                while(since<=old.frameCount) {
                    checkActive()
                    val page=db.videoAnalysis().frames(old.id,since)
                    check(page.isNotEmpty()) { "WORKING_VIDEO_CACHE_GAP" }
                    for(row in page) {
                        check(row.sequence==since++) { "WORKING_VIDEO_CACHE_GAP" }
                        val inputs=EvidenceCodec.decode(VideoAnalysisStore.unpack(row.evidence))
                        if(inputs.isNotEmpty() && inputs.all { it.source in setOf("video-lite","archive-lite") } &&
                            inputs.any(WorkingHistoryReplay::valid))
                            cached+=WorkingHistoryReplay.Frame(row.ptsUs/1000,inputs)
                    }
                }
            }
            val ordered=WorkingHistoryReplay.ordered(originals+cached.distinctBy { it.elapsedMs })
            val hintMs=hint?.locate(ordered,::checkActive)
            fun suffix(frames:List<WorkingHistoryReplay.Frame>)=if(hintMs==null) frames else
                frames.filter { it.elapsedMs>=hintMs }.map { it.copy(confirmed=requireNotNull(hint).line) }
            val base=suffix(ordered)
            fun replay():WorkingHistoryReplay = WorkingHistoryReplay(game.startFen).also { reducer ->
                timer?.begin(AnalysisProgress.Stage.JOURNAL,base.size.toLong())
                base.forEachIndexed { index,frame ->
                    checkActive();reducer.accept(frame)
                    timer?.advance(frame.elapsedMs,reducer.lastUsableMs==frame.elapsedMs,reducer.needsAdditionalEvidence,reducer::best)
                    if(index%64==63) progress(frame.elapsedMs,reducer.best().size)
                }
            }
            val replayStarted=System.nanoTime()
            var reducer=replay()
            val initialReplayMs=elapsed(replayStarted)
            val initialFit=reducer.lastFit
            var measured=0;var jpegFrames=0;var videoFrames=0
            var measurementMs=0L;var finalReplayMs=0L
            val ranges=mutableListOf<HistoricalMediaPlan.Range>()
            val from=reducer.additionalEvidenceFromMs?.coerceAtLeast(hintMs ?: 0L)
            var lastTime=base.last().elapsedMs
            if(measureMissing && from!=null) {
                // Reuse all saved measurements and seek only the suspect suffix.
                // The second chronological search uses tensors only, never a
                // second decoder/model pass. This also keeps source preference
                // identical for cached and newly measured intervals.
                val fresh=mutableListOf<WorkingHistoryReplay.Frame>()
                var sequence=0L
                val measurementStarted=System.nanoTime()
                HistoricalLiteSource(context,dev.chessvision.app.vision.LiteReviewEngine.postGameThreads,timer)
                    .read(game.id,clip.fileName,file,pass.id,cancelled,
                    fromUs=from*1000,measuredTimes=cached.map { it.elapsedMs }.distinct().sorted(),
                    videoStepUs=3_000_000,denseTerminal=false,allowOpeningReferenceScan=false,
                    onRange={ ranges+=it }) { frame ->
                    checkActive()
                    store.append(pass.id,frame.copy(sequence=++sequence))
                    fresh+=WorkingHistoryReplay.Frame(frame.elapsedMs,frame.inputs)
                    lastTime=maxOf(lastTime,frame.elapsedMs)
                    measured++
                    when(ranges.last().source) {
                        HistoricalMediaPlan.Source.JPEG -> jpegFrames++
                        HistoricalMediaPlan.Source.VIDEO -> videoFrames++
                        HistoricalMediaPlan.Source.CACHE -> error("Cached frame was remeasured")
                    }
                    progress(frame.elapsedMs,reducer.best().size)
                }
                measurementMs=elapsed(measurementStarted)
                val finalReplayStarted=System.nanoTime()
                reducer=WorkingHistoryReplay(game.startFen)
                val combined=suffix(WorkingHistoryReplay.ordered(originals+cached+fresh))
                timer?.begin(AnalysisProgress.Stage.FINAL,combined.size.toLong())
                combined.forEach { frame ->
                    checkActive();reducer.accept(frame)
                    timer?.advance(frame.elapsedMs,reducer.lastUsableMs==frame.elapsedMs,reducer.needsAdditionalEvidence,reducer::best)
                }
                finalReplayMs=elapsed(finalReplayStarted)
            }
            checkActive()
            timer?.saving()
            val sans=reducer.best()
            val outcome=ReplayOutcome.assess(previous,sans,confirmed.size,reducer.lastUsableMs,
                lastTime,reducer.needsAdditionalEvidence)
            check(sans.take(confirmed.size)==confirmed)
            if(hint!=null) {
                check(sans.take(hint.line.size)==hint.line)
                require(sans.size>hint.line.size || previous.size<=hint.line.size) {
                    "Продолжение после подсказки не найдено. Прежний вариант сохранён."
                }
            }
            GameHistory.replay(game.startFen,sans.joinToString(" "))
            val sourceUnchanged=VideoAnalysisStore.sha256(file)==pass.sha256
            var saved=false
            db.runInTransaction {
                val current=RoomGameRepository(db).get(game.id) ?: return@runInTransaction
                if(!sourceUnchanged || cancelled() || HistoryBasis.of(current)!=HistoryBasis.of(game) ||
                    db.journal().revisionCount(game.id)!=pass.revisions || store.boundary(game.id)!=pass.journalBoundary ||
                    !file.isFile || file.length()!=pass.fileSize || file.lastModified()!=pass.modifiedMs) return@runInTransaction
                val run=runs.lastOrNull() ?: return@runInTransaction
                val sequence=db.journal().lastFrame(run.id)?.sequence ?: return@runInTransaction
                if(hint!=null && previous!=sans && previous.size>confirmed.size &&
                    previous.take(confirmed.size)==confirmed) {
                    val previousLine=WorkingPgnCandidate(previous,"before-hint",0,0,0)
                    val variants=(PreservedWorking.read(db,current)+previousLine).distinctBy { it.sans }
                    db.storage().variants(SavedWorkingVariantsRow(game.id,game.startFen,
                        confirmed.joinToString(" "),pass.revisions,PreservedWorking.encode(variants)))
                }
                db.working().save(WorkingTranscriptRow(game.id,run.id,sequence,reducer.anchorFen,
                    reducer.anchorMoves.joinToString(" "),pass.revisions,System.currentTimeMillis(),
                    sans.joinToString(" "),reducer.alternatives(),reducer.frontier()))
                val row=requireNotNull(db.videoAnalysis().get(pass.id))
                db.videoAnalysis().update(row.copy(state=outcome.state+(hint?.let { ":HINT-${it.line.size}" } ?: ""),proposedMoves=sans.joinToString(" "),complete=false))
                saved=true
            }
            if(!saved) store.finish(pass.id,"WORKING_REPLAY_CHANGED",false)
            return Result(sans,reducer.rollbacks,measured,saved,Metrics(elapsed(started),initialReplayMs,
                measurementMs,finalReplayMs,cached.map { it.elapsedMs }.distinct().size,jpegFrames,videoFrames,
                from,initialFit,ranges.toList()),outcome)
        } catch(error:Exception) {
            store.finish(pass.id,if(cancelled()) "WORKING_REPLAY_CANCELLED" else "WORKING_REPLAY_ERROR",false,error.message)
            throw error
        }
    }
}
