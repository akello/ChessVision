package dev.chessvision.app.video

import android.content.Context
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import dev.chessvision.app.storage.PreservedWorking
import java.io.File

/** Only for reading raw Lite inputs into a new working replay. Never resume
 * an old pass or import any proposed moves, scores, proofs or decisions. */
internal fun compatibleMeasurements(old:VideoAnalysisRow,pass:VideoAnalysisRow,last:HistoryRevisionRow?):Boolean {
    if(old.id==pass.id || old.gameId!=pass.gameId || old.sha256!=pass.sha256 ||
        old.fileName!=pass.fileName || old.fileSize!=pass.fileSize || old.startFen!=pass.startFen ||
        old.journalBoundary!=pass.journalBoundary) return false
    if(old.revisions==pass.revisions) return old.basisMoves==pass.basisMoves &&
        old.basisResult==pass.basisResult && old.basisCandidate==pass.basisCandidate &&
        old.basisFinished==pass.basisFinished
    // One automatic append invalidates the old proof but not the pixels.
    // A score entered without changing moves cannot affect these measurements.
    return old.revisions+1==pass.revisions && last!=null && last.gameId==pass.gameId &&
        (last.origin.startsWith("RECOVERY_OBSERVED_V3 ") || last.origin.startsWith("RECOVERY_OBSERVED_V4 ")) && last.runId!=null &&
        !pass.basisFinished && !old.basisFinished && pass.basisResult=="*" && last.result=="*" &&
        old.basisCandidate==null && pass.basisCandidate==null &&
        last.beforeCandidate==null && last.afterCandidate==null &&
        last.beforeMoves==old.basisMoves && last.afterMoves==pass.basisMoves &&
        last.afterMoves.isNotBlank() && (last.beforeMoves.isEmpty() ||
            last.afterMoves.startsWith(last.beforeMoves+" "))
}

/** Historical working repair, separate from the proof-based PGN reducer. */
class WorkingPostGameRecovery(private val context:Context,private val db:GameDatabase,
    private val timer:AnalysisTimer?=null,private val hint:WorkingHint?=null,private val deep:Boolean=false,
    private val report:(String,Long?)->Unit={_,_->}) {
    data class Metrics(val totalMs:Long,val initialReplayMs:Long,val measurementMs:Long,val finalReplayMs:Long,
        val cachedFrames:Int,val jpegFrames:Int,val videoFrames:Int,val repairFromMs:Long?,val initialFit:Double,
        val ranges:List<HistoricalMediaPlan.Range>)
    data class Result(val sans:List<String>,val rollbacks:Int,val measured:Int,val saved:Boolean,val metrics:Metrics,
        val outcome:ReplayOutcome,val conflictMs:Long?=null,val independent:Boolean=false)
    fun analyze(game:SavedGame,cancelled:()->Boolean,measureMissing:Boolean=true,
        prefixFrames:List<RecoveryFrame> = emptyList(),progress:(Long,Int)->Unit={_,_->}):Result {
        val started=System.nanoTime()
        fun elapsed(since:Long)=(System.nanoTime()-since)/1_000_000
        require(game.status!=SessionStatus.ACTIVE)
        val clip=game.videos.single();require(clip.status==VideoStatus.READY && clip.fileName==File(clip.fileName).name)
        val file=File(context.filesDir,"recordings/${clip.fileName}")
        val store=VideoAnalysisStore(db)
        var pass=store.start(game,file)
        val confirmed=game.moves.map { it.san }
        val previous=GameHistory.sans(db.working().summary(game.id)?.bestSans.orEmpty())
        fun checkActive() { check(!cancelled()) { "WORKING_REPLAY_CANCELLED" } }
        try {
            hint?.validate(game,pass.revisions)
            val runs=db.journal().runs(game.id)
            val last=db.journal().revisions(game.id).lastOrNull()?.takeIf { hint==null && it.runId==runs.lastOrNull()?.id }
            val duration by lazy {
                android.media.MediaMetadataRetriever().use { reader ->
                    reader.setDataSource(file.absolutePath)
                    requireNotNull(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                }
            }
            val prior=db.videoAnalysis().allForGame(game.id)
            val modelHash by lazy {
                VideoAnalysisStore.sha256(context.assets.open(dev.chessvision.app.vision.LiteReviewEngine.ASSET))
            }
            val series by lazy {
                prior.filter { DeepMeasurements.eligible(it,pass,last) }.firstNotNullOfOrNull { old ->
                    checkActive()
                    timer?.begin(AnalysisProgress.Stage.CACHE,old.frameCount)
                    DeepMeasurements.read(old,duration,modelHash,{ next ->
                        checkActive()
                        db.videoAnalysis().frames(old.id,next)
                    }) { timer?.advance(it) }
                }?.also { report("Кадров Lite из кэша полного видео — ${it.size}. Заново ищем ходы.",null) }
            }
            fun rebuild()=independent(game,file,pass,store,previous,cancelled,started,progress,duration,series)
            if(deep) return rebuild()
            if(hint==null && measureMissing && previous.isNotEmpty() && previous.take(confirmed.size)!=confirmed) {
                report("Основная и рабочая записи расходятся. Сверяем видео независимо от обеих версий.",null)
                return rebuild()
            }
            val originals=mutableListOf<WorkingHistoryReplay.Frame>()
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
                        if(prefix!=confirmed.take(prefix.size) && measureMissing && hint==null)
                            return rebuild()
                        check(prefix==confirmed.take(prefix.size)) { "WORKING_CHANGED_PREFIX" }
                        val inputs=if(row.kind!="STALE_HISTORY") row.evidence?.let(EvidenceCodec::decode) ?: emptyList() else emptyList()
                        originals+=WorkingHistoryReplay.Frame(row.videoOffsetMs,inputs,row.selectedInput,prefix)
                    }
                }
            }
            check(originals.isNotEmpty()) { "NO_WORKING_VIDEO_OBSERVATIONS" }
            val cached=mutableListOf<WorkingHistoryReplay.Frame>()
            // One-shot handoff from the paused audit of this exact session.
            // Reuse only measurements, never its SAN hypothesis or live votes.
            for(frame in prefixFrames) {
                require(frame.runId=="prefix-${clip.fileName}" && frame.elapsedMs==frame.imageTimestampNs/1_000_000 &&
                    frame.inputs.all { it.source=="archive-lite" || it.source=="video-lite" })
                if(frame.inputs.any(WorkingHistoryReplay::valid))
                    cached+=WorkingHistoryReplay.Frame(frame.elapsedMs,frame.inputs)
            }
            for(old in prior) {
                if(old.state.endsWith(":DEEP") || !compatibleMeasurements(old,pass,last)) continue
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
            // Try the complete recording before seeking local JPEGs. A
            // mismatch must still get the normal journal and media fallback.
            val full=series
            var initial:VideoLineSearch.Choice?=null
            if(full!=null) {
                if(measureMissing && hint==null && prior.none { ":HINT-" in it.state } &&
                    PreservedWorking.read(db,game).none { it.source.startsWith("deep-correction-") }) {
                    timer?.begin(AnalysisProgress.Stage.FINAL,full.size.toLong()*VideoLineSearch.starts(game.startFen).size)
                    val choice=VideoLineSearch.solve(game.startFen,full,::checkActive) { timer?.advance(it) }
                    initial=choice
                    if(DeepMeasurements.matches(choice,game.startFen,confirmed,full,originals,cached,::checkActive)) {
                        return independent(game,file,pass,store,previous,cancelled,started,progress,duration,full,choice)
                    }
                    report("Линия по кэшу требует дополнительной проверки. Сверяем журнал и снимки.",null)
                }
                cached+=full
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
            val protected=hint?.line?.size ?: confirmed.size
            reducer.finish(base,protected)
            var conflictMs=TranscriptCheck.firstConflict(game.startFen,reducer.best(),base,::checkActive)
            // A dense video cache can hide a short move (even when its
            // endpoint is correct). Also check the live line against its
            // original journal before deciding that no new images are needed.
            val liveConflict=if(hint==null && previous.isNotEmpty())
                TranscriptCheck.firstConflict(game.startFen,previous,originals,::checkActive) else null
            val conflict=listOfNotNull(conflictMs,liveConflict).minOrNull()
            val tail=reducer.additionalEvidenceFromMs
            val from=(conflict?.minus(3000) ?: tail)?.coerceAtLeast(hintMs ?: 0L)
            // Resolve a local contradiction before deciding whether to
            // rebuild the entire recording independently.
            val until=if(conflict!=null && hint==null && conflict+90_000<base.last().elapsedMs)
                (conflict+90_000)*1000 else Long.MAX_VALUE
            var lastTime=base.last().elapsedMs
            if(measureMissing && from!=null) {
                // Reuse all saved measurements and seek only the suspect suffix.
                // The second chronological search uses tensors only, never a
                // second decoder/model pass. This also keeps source preference
                // identical for cached and newly measured intervals.
                val fresh=mutableListOf<WorkingHistoryReplay.Frame>()
                var sequence=0L
                val measurementStarted=System.nanoTime()
                if(conflict!=null) report("Проверяем спорный участок по снимкам. Сверяем оба входа Lite.",from)
                HistoricalLiteSource(context,dev.chessvision.app.vision.LiteReviewEngine.postGameThreads,timer)
                    .read(game.id,clip.fileName,file,pass.id,cancelled,
                    fromUs=from*1000,throughUs=until,measuredTimes=cached.map { it.elapsedMs }.distinct().sorted(),
                    videoStepUs=if(conflict!=null) 1_000_000 else 3_000_000,
                    jpegSpacingMs=if(conflict!=null) 1000 else null,
                    refineJpegTimes=if(conflict!=null) cached.filter { f ->
                        f.inputs.any { it.source=="archive-lite" }
                    }.map { it.elapsedMs } else null,
                    denseTerminal=false,allowOpeningReferenceScan=false,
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
                reducer.finish(combined,protected)
                conflictMs=TranscriptCheck.firstConflict(game.startFen,reducer.best(),combined,::checkActive)
                finalReplayMs=elapsed(finalReplayStarted)
            }
            checkActive()
            if(hint==null && measureMissing && (reducer.best().take(confirmed.size)!=confirmed ||
                conflictMs!=null && until!=Long.MAX_VALUE)) {
                // Deep frames restart at sequence 1 and PTS zero. They must
                // never be appended to a partially populated local pass.
                if(measured>0) {
                    store.finish(pass.id,"WORKING_REPLAY_LOCAL",false)
                    val local=pass
                    pass=store.start(game,file)
                    check(compatibleMeasurements(local,pass,null) &&
                        local.modifiedMs==pass.modifiedMs) { "WORKING_CHANGED_PREFIX" }
                }
                return independent(game,file,pass,store,previous,cancelled,started,progress,duration,full,initial)
            }
            timer?.saving()
            val sans=reducer.best()
            val outcome=ReplayOutcome.assess(previous,sans,confirmed.size,reducer.lastUsableMs,
                lastTime,reducer.needsAdditionalEvidence,conflictMs!=null)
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
                    val variants=(PreservedWorking.read(db,current)+previousLine).distinctBy { it.reviewFen to it.sans }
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
                from,initialFit,ranges.toList()),outcome,conflictMs)
        } catch(error:Exception) {
            store.finish(pass.id,if(cancelled()) "WORKING_REPLAY_CANCELLED" else "WORKING_REPLAY_ERROR",false,error.message)
            throw error
        }
    }

    // A bad manual prefix or even the wrong initial setup can make every
    // continuation impossible. Keep this pass entirely outside that history.
    private fun independent(game:SavedGame,file:File,pass:VideoAnalysisRow,store:VideoAnalysisStore,
        previous:List<String>,cancelled:()->Boolean,started:Long,progress:(Long,Int)->Unit,
        duration:Long,cache:List<WorkingHistoryReplay.Frame>?,initial:VideoLineSearch.Choice?=null):Result {
        fun checkActive() { check(!cancelled()) { "WORKING_REPLAY_CANCELLED" } }
        val frames=cache?.toMutableList() ?: mutableListOf()
        val measurement=System.nanoTime()
        var caching=true
        if(cache==null) {
            timer?.media(AnalysisProgress.Stage.VIDEO,1+duration/2000,0,0)
            val anchor=dev.chessvision.app.camera.FrameArchive.anchor(context,game.id,file.name)
            val end=VideoLiteObservations(context,dev.chessvision.app.vision.LiteReviewEngine.postGameThreads)
                .read(file,pass.id,cancelled,anchor=anchor,sampleStepUs=2_000_000,denseTerminal=false) { f ->
                    checkActive()
                    if(caching) try {
                        store.append(pass.id,f)
                    } catch(limit:IllegalStateException) {
                        if(limit.message!="VIDEO_EVIDENCE_LIMIT") throw limit
                        caching=false
                    }
                    frames+=WorkingHistoryReplay.Frame(f.elapsedMs,f.inputs)
                    timer?.advance(f.elapsedMs,f.inputs.any(WorkingHistoryReplay::valid))
                    progress(f.elapsedMs,0)
                }
            checkActive()
            check(end.complete)
        }
        val cached=if(cache==null) 0 else frames.size
        var decoded=frames.size-cached
        val search=System.nanoTime()
        val valid=frames.filter { it.inputs.any(WorkingHistoryReplay::valid) }
        val start=hint?.reviewFen ?: game.startFen
        val prefix=hint?.line.orEmpty()
        val since=hint?.locate(valid,::checkActive) ?: 0L
        fun solve(series:List<WorkingHistoryReplay.Frame>,width:Int=16):VideoLineSearch.Choice {
            val suffix=series.filter { it.elapsedMs>=since && it.inputs.any(WorkingHistoryReplay::valid) }
            timer?.begin(AnalysisProgress.Stage.FINAL,suffix.size.toLong()*VideoLineSearch.starts(start).size)
            return VideoLineSearch.solve(start,suffix,::checkActive,prefix,width,bridge=width>16) { timer?.advance(it) }
        }
        var choice=initial ?: solve(valid)
        var conflict=TranscriptCheck.firstConflict(choice.fen,choice.sans,frames,::checkActive)
        // A fast exchange can fit between samples. Seek locally once, with
        // context before the first contradiction. Both lines face the same audit.
        val first=conflict
        if(first!=null && first>=since) {
            report("Линия по видео расходится с доской. Проверяем участок через каждые полсекунды.",first)
            val from=maxOf(since,first-12000)
            val through=minOf(duration,first+8000)
            val extra=mutableListOf<WorkingHistoryReplay.Frame>()
            timer?.media(AnalysisProgress.Stage.VIDEO,1+(through-from)/500,0,from)
            VideoLiteObservations(context,dev.chessvision.app.vision.LiteReviewEngine.postGameThreads)
                .read(file,pass.id,cancelled,startUs=from*1000,endUs=through*1000,
                    anchor=dev.chessvision.app.camera.FrameArchive.anchor(context,game.id,file.name),
                    sampleStepUs=500_000,denseTerminal=false,allowOpeningReferenceScan=false) { f ->
                    checkActive()
                    decoded++
                    if(f.inputs.any(WorkingHistoryReplay::valid))
                        extra+=WorkingHistoryReplay.Frame(f.elapsedMs,f.inputs)
                    timer?.advance(f.elapsedMs,f.inputs.any(WorkingHistoryReplay::valid))
                }
            val merged=(extra+frames).distinctBy { it.elapsedMs }.sortedBy { it.elapsedMs }
            conflict=TranscriptCheck.firstConflict(choice.fen,choice.sans,merged,::checkActive)
            for(width in listOf(64,128)) {
                report("Проверяем до $width вариантов на расстановку и ищем пропущенные пары ходов.",first)
                val next=solve(merged,width)
                val after=TranscriptCheck.firstConflict(next.fen,next.sans,merged,::checkActive)
                if((after ?: Long.MAX_VALUE)>(conflict ?: Long.MAX_VALUE)) {
                    choice=next
                    conflict=after
                }
                if(conflict==null) break
            }
        }
        val sans=choice.sans
        require(sans.isNotEmpty()) { "Видео не дало рабочей линии" }
        val endFen=GameHistory.replay(choice.fen,sans.joinToString(" ")).fen
        val lastReads=valid.last().inputs.filter(WorkingHistoryReplay::valid).mapNotNull { it.probabilities }
        val outcome=ReplayOutcome.assess(previous,sans,0,valid.last().elapsedMs,duration,
            WorkingPathRepair.cost(endFen,lastReads)>1.25,conflict!=null)
        if(choice.fen!=game.startFen) report("Другая стартовая расстановка лучше объясняет ходы. Проверьте начало рабочего варианта.",0L)
        timer?.saving()
        val unchanged=VideoAnalysisStore.sha256(file)==pass.sha256
        var saved=false
        db.runInTransaction {
            val current=RoomGameRepository(db).get(game.id) ?: return@runInTransaction
            if(!unchanged || cancelled() || HistoryBasis.of(current)!=HistoryBasis.of(game) ||
                db.journal().revisionCount(game.id)!=pass.revisions || store.boundary(game.id)!=pass.journalBoundary ||
                !file.isFile || file.length()!=pass.fileSize || file.lastModified()!=pass.modifiedMs) return@runInTransaction
            val candidate=WorkingPgnCandidate(sans,if(hint==null) "deep-video" else "deep-correction-${hint.prefix.size+1}-${hint.line.size}",0,0,valid.last().elapsedMs,choice.fen)
            val variants=(listOf(candidate)+PreservedWorking.read(db,current)).distinctBy { it.reviewFen to it.sans }
            db.storage().variants(SavedWorkingVariantsRow(game.id,game.startFen,pass.basisMoves,
                pass.revisions,PreservedWorking.encode(variants)))
            val stored=requireNotNull(db.videoAnalysis().get(pass.id))
            db.videoAnalysis().update(stored.copy(state=outcome.state+":DEEP",proposedMoves=sans.joinToString(" "),
                complete=false,error=if(caching) null else "VIDEO_EVIDENCE_LIMIT"))
            saved=true
        }
        if(!saved) store.finish(pass.id,"WORKING_REPLAY_CHANGED",false)
        val now=System.nanoTime()
        return Result(sans,0,decoded,saved,Metrics((now-started)/1000000,(measurement-started)/1000000,(search-measurement)/1000000,
            (now-search)/1000000,cached,0,decoded,0L,Double.NaN,emptyList()),outcome,conflict,true)
    }
}
