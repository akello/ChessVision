package dev.chessvision.app.session

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.video.ArchiveReviewSession
import dev.chessvision.app.video.WorkingArchiveLite
import dev.chessvision.app.storage.PreservedWorking
import dev.chessvision.app.video.AnalysisProgress
import dev.chessvision.app.video.AnalysisTimer
import dev.chessvision.app.video.ReplayOutcome
import dev.chessvision.app.video.OriginalVideoAudit
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One process-owned writer serializes game commands and bounded evidence batches. */
data class RecoveryHandoff(val token: String, val epoch: Long, val moves: String, val historical: Boolean = false)
data class SessionState(val loaded: Boolean = false, val games: List<SavedGame> = emptyList(),
    val current: SavedGame? = null, val runToken: String? = null, val error: String? = null,
    val journal: JournalSummary = JournalSummary(), val journalWarning: String? = null,
    val recovery: RecoveryHandoff? = null, val reviewMoments: List<ReviewMoment> = emptyList(),
    val postGameAnalysis: String? = null,
    val workingTranscript: String? = null, val workingAlternatives: Int = 0,
    val inferredFromPly:Int? = null, val analysisProgress:AnalysisProgress? = null,
    val analysisEvents:List<AnalysisEvent> = emptyList(),val workingConflict:Boolean=false,val setupWarning:String?=null,val liveLite:WorkingPgnCandidate?=null)
class SessionController(private val application: Application,
    private val databaseFactory: () -> GameDatabase = { GameDatabase.open(application) }) : AutoCloseable {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val database by lazy { databaseFactory() }
    @Volatile private var closed = false
    private val repository by lazy { RoomGameRepository(database) }
    private val service by lazy { SessionService(repository) }
    private val journal by lazy { RoomEvidenceJournal(database, spaceAvailable = { application.filesDir.usableSpace > 64L * 1024 * 1024 }) }
    private val analysisControl by lazy { application.getSharedPreferences("postgame-analysis-control",0) }
    private fun analysisPaused(gameId:String)=analysisControl.getBoolean(gameId,false)
    private val inbox = EvidenceInbox()
    private val recoveryWorker = Executors.newSingleThreadExecutor()
    private val archiveWorker = Executors.newSingleThreadExecutor()
    private var archiveSession: ArchiveReviewSession? = null // archiveWorker only
    private var archiveBusy = false // session worker only
    private var lastArchiveAttempt = 0L
    private val recoveryInputCache = HistoryRecovery.InputCache() // Accessed only on recoveryWorker.
    private var storageBusy = false
    private var recoveryBusy = false
    private var lastRecoveryAttempt = 0L
    private val recoverySources = LiveRecoverySources()
    private val endpointHint = RecoveryEndpointHint()
    private var rawEndpointReady = false
    private var lastRawStatus: String? = null
    private var lastRawAttempt = 0L
    private val flushQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var historyEpoch = 0L
    private var handoff: RecoveryHandoff? = null
    private var journalWarning: String? = null
    private var lost: FrameEvidence? = null
    private val listeners = mutableSetOf<(SessionState) -> Unit>() // Main thread only.
    private var state = SessionState()
    private data class PausedAttempt(val basis: HistoryBasis, val revisions: Long, val issue: ProtocolIssueRow,
        val boundary: PausedRecoveryBoundary)
    private var pausedAttempt: PausedAttempt? = null
    private var prefixAttempt: PausedPrefixAudit? = null
    private data class PrefixBatch(val basis:HistoryBasis,val revision:Long,val generation:Long,
        val frames:List<RecoveryFrame>)
    private var prefixBatch:PrefixBatch?=null
    private var postGameAnalysis: String? = null
    private var analysisProgress: AnalysisProgress? = null
    private val analysisLog by lazy { AnalysisLog(application.filesDir) }
    private var analysisGameId: String? = null
    private val videoGeneration=java.util.concurrent.atomic.AtomicLong()
    private var videoAttempt:String?=null
    private var workingBeam: SpeculativeMoveBeam? = null // session worker only
    private var transcriptCheck=TranscriptCheck()
    private val delayedWorker=Executors.newSingleThreadExecutor()
    private var delayedReview=DelayedWorkingReview()
    private var sampling=LiteSampling()
    private var jpegReader:WorkingArchiveLite?=null // archiveWorker only
    private var jpegBusy=false
    private var jpegScheduledThrough=-1L
    private var liveLite:WorkingPgnCandidate?=null
    private var latestVideoMs=-1L
    private val workingGate = WorkingObservationGate()
    private var workingAnchorFen: String? = null
    private var workingAnchorMoves: String = ""
    private var inferredCacheKey:Pair<String,Long>?=null
    private var inferredCacheValue:Int?=null
    init {
        submit { journal.recoverInterrupted(System.currentTimeMillis()); database.videoAnalysis().interrupted(); load()
            dev.chessvision.app.storage.StoragePolicy.cleanTemporary(application)
            if(database.storage().pending().isNotEmpty()) {
                dev.chessvision.app.storage.GameStorage(application,database).finishPendingDeletes()
                reloadAfterRecovery()
            } }
        worker.scheduleWithFixedDelay({
            try { if (flushFrames()) publish(); maybeRecover(); maybeReviewPaused(); maybeReviewArchive(); maybeSampleLite() }
            catch (error: Exception) { fail(error) }
        }, 1, 1, TimeUnit.SECONDS)
    }
    fun storageSnapshot(callback:(Result<dev.chessvision.app.storage.StorageSnapshot>)->Unit) {
        worker.execute {
            val result=runCatching { dev.chessvision.app.storage.GameStorage(application,database).snapshot() }
            main.post { callback(result) }
        }
    }
    fun storageLimits(limits:dev.chessvision.app.storage.StoragePolicy.Limits,
        callback:(Result<Unit>)->Unit) {
        worker.execute {
            val result=runCatching { dev.chessvision.app.storage.StoragePolicy.save(application,limits) }
            main.post { callback(result) }
        }
    }
    fun deleteStoredGame(id:String,mode:dev.chessvision.app.storage.DeleteMode,callback:(Result<Unit>)->Unit) {
        worker.execute begin@{
            if(storageBusy || service.runToken!=null) {
                main.post { callback(Result.failure(IllegalStateException("Сначала остановите запись"))) };return@begin
            }
            storageBusy=true
            videoGeneration.incrementAndGet()
            if(!analysisControl.edit().putBoolean(id,true).commit()) {
                storageBusy=false;main.post { callback(Result.failure(IllegalStateException("Не удалось остановить анализ"))) };return@begin
            }
            // FIFO barriers wait for cancelled readers and their queued results.
            // No deletion can race video decoding, archival replay or a late commit.
            recoveryWorker.execute {
                archiveWorker.execute {
                    archiveSession?.close();archiveSession=null
                    worker.execute {
                        val result=runCatching {
                            check(service.runToken==null)
                            dev.chessvision.app.storage.GameStorage(application,database).delete(id,mode)
                            service.reloadAfterRecovery()
                            workingBeam=null;workingGate.reset();workingAnchorFen=null
                            postGameAnalysis=null;videoAttempt=null;pausedAttempt=null
                        }
                        storageBusy=false;publish()
                        main.post { callback(result) }
                    }
                }
            }
        }
    }
    fun subscribe(listener: (SessionState) -> Unit): () -> Unit {
        check(Looper.myLooper() == Looper.getMainLooper())
        listeners += listener; listener(state)
        return { listeners -= listener }
    }
    fun create() = submit { create() }
    fun open(id: String) = submit { open(id) }
    fun resume() = submit { resume() }
    fun pause(token: String? = null) = submit { pause(token) }
    fun correct(san: String) = submit { correct(san) }
    fun applyEdit(edit: HistoryEdit, discardTail: Boolean) = submit { applyEdit(edit, discardTail) }
    fun finish(result: String, decision: CandidateDecision?, basis: HistoryBasis) = submit { finish(result, decision, basis) }
    fun stopPostGameAnalysis() {
        // The recovery worker reads this generation without waiting for the
        // session writer, so a long model pass is cancelled promptly.
        videoGeneration.incrementAndGet()
        worker.execute {
            val game=service.current?.takeIf { service.runToken==null } ?: return@execute
            // Also cancel a pass that a queued writer task may have started
            // after the caller signalled cancellation.
            videoGeneration.incrementAndGet()
            if(!analysisControl.edit().putBoolean(game.id,true).commit()) {
                fail(IllegalStateException("Не удалось сохранить остановку анализа"));return@execute
            }
            analysisGameId=game.id;postGameAnalysis="STOPPED_BY_USER"
            analysisLog.add(game.id,"Анализ остановлен пользователем. Сохранённые измерения останутся доступны.")
            publish()
        }
    }
    fun resumePostGameAnalysis() {
        worker.execute {
            if(storageBusy) return@execute
            val game=service.current?.takeIf { service.runToken==null } ?: return@execute
            if(!analysisControl.edit().remove(game.id).commit()) {
                fail(IllegalStateException("Не удалось возобновить анализ"));return@execute
            }
            videoAttempt=null;pausedAttempt=null;postGameAnalysis=null
            publish();maybeReviewPaused()
        }
    }
    fun video(id: String, clip: SavedVideo) = submit { video(id, clip) }
    fun importDebug(san: String) = submit { create(san) }
    fun evidence(token: String, frame: FrameEvidence) {
        inbox.offer(token, frame)
        // Coalesce writer work, but do not spend up to another second of the 3s
        // freshness budget waiting for the periodic flush after expensive inference.
        if(flushQueued.compareAndSet(false,true)) worker.execute {
            try { if(flushFrames()) publish() } catch(error:Exception) { fail(error) }
            finally { flushQueued.set(false) }
        }
    }
    fun resolveReview(review: ManualReview) = submit {
        check(runToken==null && repository.applyManualReview(database,review,System.currentTimeMillis())) {
            "История изменилась. Откройте спорный участок заново."
        }
        reloadAfterRecovery()
        analysisControl.edit().putBoolean(review.basis.id,true).apply()
        analysisLog.add(review.basis.id,"Протокол сохранён вручную. Автоматический разбор приостановлен.")
    }

    private fun maybeAuditPrefix():Boolean {
        val game=service.current ?: return false
        val audit=PausedPrefixAudit.capture(database,game) ?: return false
        if(audit==prefixAttempt) return false
        prefixAttempt=audit
        recoveryBusy=true
        val generation=videoGeneration.get()
        analysisGameId=game.id
        val timer=analysisTimer(game.id,generation)
        postGameAnalysis="VIDEO_RUNNING"
        analysisLog.add(game.id,"Сверяем ходы по порядку на последовательных кадрах.")
        publish()
        recoveryWorker.execute {
            val measured=mutableListOf<RecoveryFrame>()
            val result=runCatching { audit.examine(database,application,{ ms,index ->
                worker.execute {
                    if(!closed && videoGeneration.get()==generation && service.current?.id==game.id) {
                        analysisLog.add(game.id,"Проверка Lite по JPEG из архива, кадр $index из 3.",ms)
                        publish()
                    }
                }
            },onMedia={ _,frames -> measured.addAll(frames) },timer=timer,onExpand={ extra ->
                worker.execute {
                    if(!closed && videoGeneration.get()==generation && service.current?.id==game.id) {
                        analysisLog.add(game.id,"Ход виден у границы участка. Ищем ответ соперника на следующих кадрах.",extra.fromMs)
                        publish()
                    }
                }
            },onPass={ window,was,now ->
                worker.execute {
                    if(!closed && videoGeneration.get()==generation && service.current?.id==game.id) {
                        val message=if(now>was) "Lite проверила участок. До сохранения в PGN проверено полуходов — $now."
                            else "Следующий ход пока не подтверждён. Проверку начала партии завершаем."
                        analysisLog.add(game.id,message,window.fromMs)
                        publish()
                    }
                }
            }) { closed || videoGeneration.get()!=generation } }
            worker.execute apply@{
                recoveryBusy=false
                if(closed || service.runToken!=null || service.current?.id!=game.id ||
                    videoGeneration.get()!=generation || analysisPaused(game.id)) {
                    prefixAttempt=null
                    return@apply
                }
                postGameAnalysis=null
                runCatching {
                    val proof=result.getOrThrow()
                    if(proof!=null) {
                        if(!audit.apply(database,proof,System.currentTimeMillis())) return@runCatching
                        service.reloadAfterRecovery()
                    } else if(PausedPrefixAudit.capture(database,requireNotNull(service.current))!=audit) return@runCatching
                    if(measured.isNotEmpty()) {
                        val jpeg=measured.count { f -> f.inputs.any { it.source=="archive-lite" } }
                        val video=measured.count { f -> f.inputs.any { it.source=="video-lite" } }
                        analysisLog.add(game.id,"Проверка участка завершена. Кадров с доской из JPEG — $jpeg, из MP4 — $video.")
                        prefixBatch=PrefixBatch(HistoryBasis.of(requireNotNull(service.current)),
                            database.journal().revisionCount(game.id),generation,measured)
                    }
                    if(proof==null) {
                        analysisLog.add(game.id,"Подтвердить продолжение пока не удалось. Спор остаётся в журнале.")
                        return@runCatching
                    }
                    val count=GameExport.verifiedPrefixCount(requireNotNull(service.current))
                    val pending=proof.reply?.takeIf {
                        count==GameHistory.sans(audit.issue.anchorMoves).size+proof.moves.size
                    }?.let {
                        " На кадрах виден ход ${HistoryEditing.label(game.startFen,count)} ${it.san}. " +
                            "Для включения в PGN не хватило подтверждённого ответа."
                    }.orEmpty()
                    analysisLog.add(game.id,if(proof.result==null)
                        "По кадрам подтверждено полуходов: $count.$pending"
                        else "Мат подтверждён по кадрам. Спор закрыт. Результат ${proof.result}.")
                }.onFailure { android.util.Log.w("ChessVision","PREFIX_AUDIT_FAILED",it) }
                publish()
            }
        }
        return true
    }

    private fun maybeReviewPaused() {
        if(storageBusy) return
        if (closed) return
        if(recoveryBusy || service.runToken!=null) return
        if(service.current?.let { analysisPaused(it.id) }==true) return
        if(maybeAuditPrefix() || maybeReviewVideo()) return
        val game=service.current?.takeIf { it.status==SessionStatus.PAUSED } ?: return
        val issue=database.journal().pendingIssues(game.id).firstOrNull() ?: return
        val run=database.journal().runs(game.id).lastOrNull() ?: return
        val end=run.endedWallMs ?: return
        val last=database.journal().lastFrame(run.id) ?: return
        val attempt=PausedAttempt(HistoryBasis.of(game),database.journal().revisionCount(game.id),issue,
            PausedRecoveryBoundary(run.id,last.sequence,end))
        if(pausedAttempt==attempt) return
        pausedAttempt=attempt; analysisGameId=game.id; postGameAnalysis="RUNNING"; recoveryBusy=true
        analysisLog.add(game.id,"Проверяем первый спор по журналу камеры. Причина — "+issueReason(issue.reason)+".")
        publish()
        recoveryWorker.execute {
            val result=runCatching {
                val frames=RecoveryWindows(database,paused=true).evidence(issue,run.id)
                if(frames==null) RecoveryResult("WINDOW_LIMIT") else HistoryRecovery(inputCache=recoveryInputCache).recover(issue.anchorFen,frames)
            }
            worker.execute pausedResult@{
                recoveryBusy=false
                if(service.runToken!=null || service.current?.id!=game.id || analysisPaused(game.id)) return@pausedResult
                postGameAnalysis=result.getOrNull()?.status ?: "ERROR"
                runCatching { result.onSuccess { proof ->
                    if(proof.status=="UNIQUE") {
                        if(repository.applyPausedRecovery(database,attempt.basis,attempt.revisions,issue,proof,
                                System.currentTimeMillis(),attempt.boundary)) {
                            service.reloadAfterRecovery()
                            android.util.Log.i("ChessVision","POSTGAME_RECOVERY_APPLIED nodes=${proof.nodes}")
                        } else postGameAnalysis="CHANGED"
                    }
                } }.onFailure { postGameAnalysis="ERROR";journalWarning="Не удалось сохранить разбор: ${it.message}" }
                analysisLog.add(game.id,when(postGameAnalysis) {
                    "UNIQUE" -> "Нашли и сохранили однозначное продолжение."
                    "CHANGED" -> "Данные партии изменились. Продолжение не применено."
                    "ERROR" -> "Ошибка проверки журнала камеры."
                    "WINDOW_LIMIT" -> "Для проверки не хватает непрерывной последовательности кадров."
                    else -> "По журналу камеры не удалось подтвердить единственный вариант."
                })
                publish()
            }
        }
    }

    private fun analysisTimer(id:String,generation:Long):AnalysisTimer {
        analysisProgress=null
        analysisLog.start(id,GameHistory.sans(database.working().summary(id)?.bestSans.orEmpty()).size)
        return AnalysisTimer(SystemClock::elapsedRealtime) { update ->
            worker.execute {
                if(!closed && videoGeneration.get()==generation && service.current?.id==id &&
                    service.runToken==null && !analysisPaused(id)) {
                    analysisProgress=update
                    analysisLog.update(id,update)
                    publish()
                }
            }
        }
    }

    fun reviewFromVideo() {
        worker.execute {
            try {
                check(service.runToken==null && !storageBusy && !recoveryBusy) { "Дождитесь остановки анализа." }
                check(maybeReviewVideo(deep=true)) { "Нужна одна сохранённая видеозапись." }
            } catch(error:Exception) { publish(error.message ?: "Не удалось начать разбор.") }
        }
    }

    fun recalculate(hint:WorkingHint) {
        worker.execute {
            try {
                val game=requireNotNull(service.current)
                check(service.runToken==null && !storageBusy && !recoveryBusy) { "Дождитесь остановки текущего анализа." }
                hint.validate(game,database.journal().revisionCount(game.id))
                check(maybeReviewVideo(hint,deep=hint.reviewFen!=null)) { "Для пересчёта нужны одна видеозапись и журнал этой партии." }
            } catch(error:Exception) { publish(error.message ?: "Не удалось запустить пересчёт.") }
        }
    }

    private fun maybeReviewVideo(hint:WorkingHint?=null,deep:Boolean=false):Boolean {
        if(storageBusy) return true
        val game=service.current?.takeIf { it.status!=SessionStatus.ACTIVE } ?: return false
        if(!deep && hint==null && analysisPaused(game.id)) return false
        val clip=game.videos.singleOrNull()?.takeIf { it.status==VideoStatus.READY } ?: return false
        if(!deep && hint==null && game.moves.isNotEmpty() && game.provisionalSan==null &&
            database.journal().pendingIssues(game.id).isEmpty()) {
            if(game.result!="*" && game.moves.last().san.endsWith("#")) return false
            val working=database.working().summary(game.id) ?: return false
            if(GameHistory.sans(working.bestSans)==game.moves.map { it.san } ||
                database.journal().revisions(game.id).any { it.origin.startsWith("MANUAL_") }) return false
        }
        if(clip.fileName!=java.io.File(clip.fileName).name) return false
        val file=java.io.File(application.filesDir,"recordings/${clip.fileName}")
        if(!file.isFile) return false
        val store=VideoAnalysisStore(database)
        val basis=HistoryBasis.of(game);val revisions=database.journal().revisionCount(game.id);val boundary=store.boundary(game.id)
        val key="$basis|$revisions|$boundary|${clip.fileName}|${file.length()}|${file.lastModified()}"
        val prior=database.videoAnalysis().latest(game.id)
        val samePrior=prior!=null && prior.fileName==clip.fileName &&
            prior.fileSize==file.length() && prior.modifiedMs==file.lastModified() && prior.revisions==revisions && prior.journalBoundary==boundary &&
            prior.basisMoves==game.moves.joinToString(" "){it.san} && prior.basisCandidate==game.provisionalSan && prior.basisResult==game.result &&
            prior.basisFinished==(game.status==SessionStatus.FINISHED)
        // Older APKs left a complete video proof unapplied solely because a
        // correlated original crop disagreed. Reuse that proof without decoding
        // the same video again; apply() still checks hash, basis and every proof.
        if(!deep && hint==null && samePrior && prior.complete && prior.state in setOf("ORIGINAL_CONFLICT","LITE_ORIGINAL_CONFLICT")) {
            if(videoAttempt!="$key|storedApply") {
                videoAttempt="$key|storedApply";analysisGameId=game.id
                val applied=runCatching { store.apply(prior.id,file) }.getOrDefault(false)
                if(applied) service.reloadAfterRecovery()
                postGameAnalysis=if(applied) "VIDEO_APPLIED_INFERRED" else "VIDEO_CHANGED"
                analysisLog.add(game.id,if(applied) "Применили сохранённый результат проверки видео."
                    else "Применить сохранённый результат проверки видео не удалось.")
                publish()
            }
            return true
        }
        val extra=prefixBatch?.takeIf { !deep && hint==null && it.basis==basis &&
            it.revision==revisions && it.generation==videoGeneration.get() }?.frames.orEmpty()
        if(deep || (extra.isNotEmpty() || database.working().get(game.id)!=null) && database.journal().count(game.id)>0) {
            if(extra.isEmpty() && !deep && hint==null && samePrior && ReplayOutcome.completed(prior.state)) {
                val status="${prior.state}:${GameHistory.sans(prior.proposedMoves).size}"
                if(postGameAnalysis!=status || analysisGameId!=game.id) {
                    analysisGameId=game.id
                    postGameAnalysis=status
                    publish()
                }
                return true
            }
            val attempt="$key|working-replay-v1"
            if(extra.isEmpty() && !deep && hint==null && videoAttempt==attempt) return true
            prefixBatch=null
            if(deep || hint!=null) check(analysisControl.edit().remove(game.id).commit()) { "Не удалось запустить пересчёт." }
            videoAttempt=attempt;analysisGameId=game.id;postGameAnalysis="VIDEO_RUNNING";recoveryBusy=true
            val generation=videoGeneration.get()
            val timer=analysisTimer(game.id,generation)
            if(deep) analysisLog.add(game.id,"Пересчитываем с начала видео. Основная запись останется без изменений.")
            if(hint!=null) analysisLog.add(game.id,"Подсказка — ${HistoryEditing.label(game.startFen,hint.prefix.size)} ${hint.entered.joinToString(" ")}. Ищем позицию в записи и пересчитываем продолжение.")
            publish()
            recoveryWorker.execute {
                val result=runCatching {
                    dev.chessvision.app.video.WorkingPostGameRecovery(application,database,timer,hint,deep) { message,ms ->
                        worker.execute {
                            if(!closed && videoGeneration.get()==generation && service.current?.id==game.id) {
                                analysisLog.add(game.id,message,ms)
                                publish()
                            }
                        }
                    }.analyze(game,
                        {closed || videoGeneration.get()!=generation},prefixFrames=extra)
                }
                worker.execute {
                    recoveryBusy=false
                    if(!closed && videoGeneration.get()==generation && service.runToken==null &&
                        service.current?.id==game.id && !analysisPaused(game.id)) {
                        postGameAnalysis=result.fold({ if(it.saved) "${it.outcome.state}${if(it.independent) ":DEEP" else ""}:${it.sans.size}" else "VIDEO_CHANGED" },{"VIDEO_ERROR"})
                        result.getOrNull()?.conflictMs?.let { ms ->
                            analysisLog.add(game.id,"Устойчивое расхождение с рабочей линией. Проверьте видео перед этим моментом.",ms)
                        }
                        analysisLog.add(game.id,result.fold({ r ->
                            if(!r.saved) "Данные изменились. Пересчёт не применён."
                            else "Кадров из кэша — ${r.metrics.cachedFrames}, из снимков — ${r.metrics.jpegFrames}, из видео — ${r.metrics.videoFrames}. Пересмотров истории — ${r.rollbacks}. "+replayLabel(postGameAnalysis!!)
                        },{ error -> if(hint!=null) "Пересчёт не применён. ${error.message}" else "Ошибка разбора. Новый протокол не сохранён."}))
                        result.exceptionOrNull()?.let { journalWarning="Не удалось пересчитать рабочий протокол: ${it.message}" }
                        publish()
                    }
                }
            }
            return true
        }
        if(hint!=null) return false
        val model=dev.chessvision.app.video.VideoRecovery.nextModel(if(samePrior) prior.state else null)
            ?: return false
        if(videoAttempt=="$key|$model") return true
        videoAttempt="$key|$model";analysisGameId=game.id;postGameAnalysis="VIDEO_RUNNING";recoveryBusy=true
        val generation=videoGeneration.get()
        val timer=analysisTimer(game.id,generation)
        publish()
        recoveryWorker.execute {
            val result=runCatching {
                dev.chessvision.app.video.VideoRecovery(application,database,timer).analyze(game,
                    {closed || videoGeneration.get()!=generation},model)
            }
            worker.execute {
                recoveryBusy=false
                if(!closed && videoGeneration.get()==generation && service.runToken==null && service.current?.id==game.id && !analysisPaused(game.id)) {
                    postGameAnalysis=result.fold({ proof ->
                        if(proof.state=="READY" && runCatching { store.apply(proof.passId,file) }.getOrDefault(false)) {
                            service.reloadAfterRecovery();"VIDEO_APPLIED"
                        } else if(proof.state=="READY") "VIDEO_CHANGED" else proof.state
                    },{ "VIDEO_ERROR" })
                    analysisLog.add(game.id,when(postGameAnalysis) {
                        "VIDEO_APPLIED" -> "История восстановлена по видео."
                        "VIDEO_ERROR" -> "Ошибка анализа видео."
                        else -> "Однозначно подтвердить историю по видео не удалось."
                    })
                    publish()
                }
            }
        }
        return true
    }

    private fun append(token: String, frames: List<FrameEvidence>): Boolean {
        if (frames.isEmpty()) return true
        try {
            val batch = listOfNotNull(lost) + frames
            journal.append(token, batch)
            lost = null; journalWarning = null
            return true
        } catch (error: Exception) {
            // Continue the camera. The next successful batch records the loss explicitly.
            val last = frames.last()
            lost = last.copy(before = lost?.before ?: frames.first().before, wallMs = lost?.wallMs ?: frames.first().wallMs, kind = "JOURNAL_WRITE_FAILED", inputs = emptyList(), selectedInput = -1,
                after = null, droppedCount = (lost?.droppedCount ?: 0) + frames.size)
            journalWarning = "Журнал временно недоступен: ${error.message}"
            return false
        }
    }
    private fun updateWorking(token: String, frames: List<FrameEvidence>) {
        val beam = workingBeam ?: return
        val game = service.current ?: return
        val anchor = workingAnchorFen ?: return
        // Automatic strict updates must not prune a live working branch.
        // Keep its own starting position until the recording ends. A manual
        // revision still invalidates the checkpoint on the next transition.
        for (frame in frames) {
            // A bounded journal may accept a batch but omit its tail. Never
            // advance a revisable hypothesis from a frame we cannot replay.
            if(!database.journal().retained(token,frame.sequence)) continue
            val inputs=if(frame.historyEpoch==historyEpoch && frame.kind!="STALE_HISTORY") {
                // The strict tracker may reject one crop. Retain every fresh,
                // geometrically valid interpretation of this same frame as
                // alternatives for the revisable working history.
                val valid=frame.inputs.filter(::validWorkingInput)
                val selected=frame.inputs.getOrNull(frame.selectedInput)?.takeIf(::validWorkingInput)
                (listOfNotNull(selected)+valid.filterNot { it===selected }).take(4)
            } else emptyList()
            val reads=inputs.mapNotNull { it.probabilities }
            beam.retainObservation(reads,frame.elapsedMs)
            val settled=workingGate.offerAlternatives(reads,frame.elapsedMs)
            val step=settled?.let { beam.observeAlternatives(it) }
                ?: if(reads.isNotEmpty()) beam.repairSkipped() else null
            delayedReview.record(frame.sequence,frame.elapsedMs,frame.imageTimestampNs,beam,
                settled?.takeIf { step?.status==SpeculativeMoveBeam.Status.UPDATED })
            transcriptCheck.observe(frame.elapsedMs,if(reads.isEmpty()) null else WorkingPathRepair.cost(beam.bestFen(),reads)<=1.25)
            frame.videoOffsetMs?.let { ms ->
                latestVideoMs=ms
                sampling.observe(ms,reads.firstOrNull(),transcriptCheck.divergenceMs!=null,frame.elapsedMs)
            }
            if(step==null) continue
            if (step.status != SpeculativeMoveBeam.Status.UPDATED) continue
            val all = GameHistory.sans(workingAnchorMoves) + step.provisionalSans
            frame.videoFile?.let { clip ->
                val position=HistoricalMoveGraph.colors(beam.bestFen())
                if(reads.any { WorkingObservationGate.colors(it)==position && WorkingPathRepair.cost(beam.bestFen(),listOf(it))<=1.25 })
                    FrameArchive.preferMove(game.id,clip,all.size,frame.imageTimestampNs)
            }
            val row = WorkingTranscriptRow(game.id,token,frame.sequence,anchor,workingAnchorMoves,
                database.journal().revisionCount(game.id),frame.wallMs,all.joinToString(" "),
                step.alternatives,beam.checkpoint())
            database.working().save(row)
        }
    }
    private fun validWorkingInput(input: MeasuredInput): Boolean {
        val g=input.geometry
        if(input.probabilities==null || g.size!=12 || g.any { !it.isFinite() }) return false
        return BoardGeometry.inFrame(BoardFit((0..3).map { Point(g[4+2*it],g[5+2*it]) },
            input.inliers,input.sigma),input.width,input.height)
    }
    private fun flushFrames(): Boolean {
        val frames = inbox.drain().map { if (it.historyEpoch == historyEpoch) it else it.copy(kind="STALE_HISTORY",after=null) }
        if (frames.isEmpty()) return false
        val token = service.runToken ?: return false
        // Store observations first. A later history-write failure leaves evidence available.
        val stored=append(token, frames)
        if(stored) runCatching { updateWorking(token,frames) }.onFailure {
            journalWarning="Рабочий протокол временно не обновлён: ${it.message}"
        }
        frames.forEach { frame ->
            rawEndpointReady=endpointHint.observe(historyEpoch,RecoveryFrame(frame.sequence,frame.elapsedMs,
                frame.imageTimestampNs,if(frame.historyEpoch==historyEpoch) frame.inputs else emptyList(),token))
        }
        for (frame in frames) frame.after?.let { service.observe(token, it) }
        maybeRecover()
        return true
    }
    private fun transition(previous: String?) {
        val next = service.runToken
        if (previous == next) return
        val remaining = inbox.switchTo(next).map { if (it.historyEpoch == historyEpoch) it else it.copy(kind="STALE_HISTORY",after=null) }
        if (previous != null) {
            append(previous, remaining)
            runCatching { journal.end(previous, if (lost == null) "PAUSED_OR_REVIEWED" else "JOURNAL_WRITE_FAILED", System.currentTimeMillis(), lost) }
                .onFailure { journalWarning = "Не удалось закрыть журнал: ${it.message}" }
        }
        lost = null
        historyEpoch = 0; handoff = null
        rawEndpointReady=false;lastRawStatus=null;lastRawAttempt=0
        workingBeam=null;workingAnchorFen=null;workingAnchorMoves="";workingGate.reset();transcriptCheck=TranscriptCheck()
        delayedReview=DelayedWorkingReview()
        sampling=LiteSampling()
        liveLite=null
        latestVideoMs=-1
        jpegScheduledThrough=-1
        if(previous!=null) archiveWorker.execute { jpegReader?.close();jpegReader=null }
        if (next != null) {
            journal.start(next, requireNotNull(service.current), SystemClock.elapsedRealtime(), System.currentTimeMillis())
            val game=requireNotNull(service.current)
            val prior=database.working().get(game.id)
            val revised=prior?.let { row ->
                val revisions=database.journal().revisions(game.id)
                revisions.drop(row.revisionAtStart.coerceIn(0,revisions.size.toLong()).toInt()).any { revision ->
                    revision.origin.startsWith("MANUAL_")
                }
            } ?: false
            val restored=prior?.takeUnless { revised }?.let { row ->
                runCatching { SpeculativeMoveBeam.restore(row.anchorFen,row.frontier) }.getOrNull()
            }
            if(restored!=null) {
                workingBeam=restored;workingAnchorFen=prior.anchorFen;workingAnchorMoves=prior.anchorMoves
            } else {
                if(prior!=null) database.working().delete(game.id)
                val snapshot=game.snapshot()
                workingAnchorFen=snapshot.fen;workingAnchorMoves=snapshot.moves
                workingBeam=SpeculativeMoveBeam(snapshot.fen)
            }
        }
    }
    fun review(token: String, batch: ReviewedBatch) {
        worker.execute {
            if(service.runToken!=token || batch.historyEpoch!=historyEpoch || lost!=null) return@execute
            flushFrames()
            if(service.runToken!=token || batch.historyEpoch!=historyEpoch || lost!=null) return@execute
            if(runCatching { journal.storeReview(database,token,batch) }.onFailure {
                journalWarning="Не удалось сохранить фоновую проверку: ${it.message}"
                publish()
            }.getOrDefault(false)) {
                android.util.Log.i("ChessVision","LITE_REVIEW_SAVED batch=${batch.id}")
                sampling.review(batch)
                scheduleWorkingReview(token,batch)
                lastRecoveryAttempt=0
                maybeRecover()
            }
        }
    }
    private fun scheduleWorkingReview(token:String,batch:ReviewedBatch,retry:Boolean=true) {
        val review=delayedReview
        val plan=review.plan(batch) ?: return
        val game=service.current ?: return
        val beam=workingBeam ?: return
        val anchor=workingAnchorFen ?: return
        val revision=database.journal().revisionCount(game.id)
        delayedWorker.execute {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val paths=runCatching { plan.solve { closed } }.onFailure {
                android.util.Log.w("ChessVision","WORKING_LITE_SEARCH_FAILED",it)
            }.getOrNull() ?: return@execute
            worker.execute apply@{
                if(closed || service.runToken!=token || service.current?.id!=game.id ||
                    historyEpoch!=batch.historyEpoch || delayedReview!==review || workingBeam!==beam ||
                    lost!=null || database.journal().revisionCount(game.id)!=revision) return@apply
                if(review.needsCatchUp(plan)) {
                    if(retry) scheduleWorkingReview(token,batch,false)
                    return@apply
                }
                runCatching {
                    val next=review.merge(plan,beam,paths) ?: return@apply
                    val last=database.journal().lastFrame(token) ?: return@apply
                    if(last.sequence<plan.end) return@apply
                    val prefix=GameHistory.sans(workingAnchorMoves)
                    val line=prefix+next.best()
                    val old=prefix+beam.best()
                    check(GameHistory.replay(game.startFen,line.joinToString(" ")).fen==next.bestFen())
                    database.working().save(WorkingTranscriptRow(game.id,token,last.sequence,anchor,workingAnchorMoves,
                        revision,last.wallMs,line.joinToString(" "),next.alternativeCount(),next.checkpoint()))
                    workingBeam=next
                    val changed=old.zip(line).takeWhile { it.first==it.second }.size
                    val source=database.journal().frame(token,batch.frames.first().sequence)
                    analysisLog.add(game.id,"Lite пересмотрела рабочую линию с полухода ${changed+1}. "+
                        "Было: ${old.drop(changed).take(4).joinToString(" ")}. Стало: ${line.drop(changed).take(4).joinToString(" ")}.",
                        source?.videoOffsetMs)
                    publish()
                }.onFailure { android.util.Log.w("ChessVision","WORKING_LITE_APPLY_FAILED",it) }
            }
        }
    }

    private fun maybeRecover() {
        if(storageBusy) return
        if (closed) return
        val token = service.runToken ?: return
        val game = service.current ?: return
        val now = SystemClock.elapsedRealtime()
        val regularDue=now-lastRecoveryAttempt>=5000
        val retryRaw=!regularDue && rawEndpointReady && lastRawStatus in setOf("WAITING_FOR_EVIDENCE","STALE") && now-lastRawAttempt>=1000
        if (recoveryBusy || lost != null || (!retryRaw && !regularDue)) return
        val pending = database.journal().pendingIssues(game.id)
        // An earlier unresolved interval may invalidate this anchor. Never jump over it.
        val issue = pending.firstOrNull() ?: return
        // Urgent raw attempts do not postpone the ordinary Nano/Lite schedule.
        if(regularDue) lastRecoveryAttempt = now
        val basis = HistoryBasis.of(game)
        val revisions = database.journal().revisionCount(game.id)
        val availableReview=database.journal().lastReview(token)?.takeIf { it.historyEpoch==historyEpoch && now-it.completedElapsedMs in 0..30000 }?.sequence
        val reviewEnd=if(retryRaw) null else recoverySources.next(token,issue.id,historyEpoch,availableReview)
        val source=if(reviewEnd==null) "NANO" else "LITE"
        val attemptEpoch=historyEpoch
        if(reviewEnd==null) { lastRawAttempt=now;lastRawStatus=null }
        recoveryBusy = true
        recoveryWorker.execute {
            val began=SystemClock.elapsedRealtime()
            val result = runCatching {
                val frames = RecoveryWindows(database).evidence(issue,token,reviewEnd)
                if (frames == null) RecoveryResult("WINDOW_LIMIT") else HistoryRecovery(inputCache=recoveryInputCache).recover(issue.anchorFen,frames)
            }
            worker.execute {
                recoveryBusy = false
                result.onSuccess { proof ->
                    if(reviewEnd==null && service.runToken==token && historyEpoch==attemptEpoch) {
                        lastRawStatus=if(proof.status=="UNIQUE" && SystemClock.elapsedRealtime()-proof.lastElapsedMs>3000) "STALE" else proof.status
                    }
                    android.util.Log.i("ChessVision", "RECOVERY source=$source endpoint=${proof.references.lastOrNull()?.sequence ?: reviewEnd} status=${proof.status} nodes=${proof.nodes} paths=${proof.paths} ms=${SystemClock.elapsedRealtime()-began}")
                    if (proof.status != "UNIQUE" || proof.lastRunId != token || service.runToken != token ||
                        SystemClock.elapsedRealtime()-proof.lastElapsedMs !in 0..(if(proof.historical) 30000 else 3000)) return@onSuccess
                    try {
                        // Flush any history changes made while search ran, then recheck the basis.
                        recoveryBusy = true
                        flushFrames()
                        if (service.runToken == token && repository.applyRecovery(database,basis,revisions,issue,proof,System.currentTimeMillis(),token,SystemClock.elapsedRealtime())) {
                            service.reloadAfterRecovery()
                            journal.resetAfterRecovery(token)
                            historyEpoch++;delayedReview=DelayedWorkingReview()
                            rawEndpointReady=false
                            handoff = RecoveryHandoff(token,historyEpoch,requireNotNull(service.current).snapshot().moves,proof.historical)
                            android.util.Log.i("ChessVision", "RECOVERY_APPLIED epoch=$historyEpoch moves=${handoff!!.moves}")
                            publish()
                        }
                    } catch (error: Exception) { journalWarning = "Не удалось сохранить восстановление: ${error.message}" }
                    finally { recoveryBusy = false }
                }
            }
        }
    }

    /** Read the archive serially with the existing historical worker, never on
     * the camera thread. Keep the separate FEN even for a nonstandard setup. */
    private fun maybeSampleLite() {
        if(closed || jpegBusy || storageBusy || !sampling.requested || lost!=null) return
        val token=service.runToken ?: return
        val game=service.current ?: return
        val clip=game.videos.singleOrNull()?.takeIf { it.status==VideoStatus.RECORDING } ?: return
        if(workingAnchorMoves.isNotBlank() || workingAnchorFen!=game.startFen) return
        val revision=database.journal().revisionCount(game.id)
        val generation=videoGeneration.get()
        val source=sampling
        val window=source.window()
        if(window.through<1000 || window.through<=jpegScheduledThrough) return
        jpegBusy=true
        jpegScheduledThrough=window.through
        archiveWorker.execute {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val result=runCatching {
                val rows=FrameArchive.scan(application,game.id,clip.fileName).rows
                val reader=jpegReader ?: WorkingArchiveLite(application,game.startFen).also { jpegReader=it }
                val anchor=FrameArchive.anchor(application,game.id,clip.fileName)
                val line=reader.advance(rows,anchor,window=window,
                    cancelled={closed || videoGeneration.get()!=generation}) ?: return@runCatching null
                if(line.sans.isEmpty()) return@runCatching null
                WorkingPgnCandidate(line.sans,"live-lite",0,0,reader.measuredThrough,line.fen)
            }
            worker.execute apply@{
                jpegBusy=false
                val candidate=result.onFailure { android.util.Log.w("ChessVision","JPEG_LITE_FAILED",it) }
                    .getOrNull() ?: return@apply
                if(closed || service.runToken!=token || sampling!==source || videoGeneration.get()!=generation ||
                    service.current?.id!=game.id || lost!=null || latestVideoMs-candidate.analyzedThroughMs !in 0..30000 ||
                    database.journal().revisionCount(game.id)!=revision) return@apply
                runCatching {
                    val current=requireNotNull(service.current)
                    PreservedWorking.saveLiveLite(database,current,revision,candidate)
                    if(liveLite?.sans!=candidate.sans) analysisLog.add(game.id,
                        "Lite по снимкам · ${candidate.sans.size} полуходов. ${candidate.sans.takeLast(4).joinToString(" ")}",
                        candidate.analyzedThroughMs)
                    liveLite=candidate
                    publish()
                }.onFailure { android.util.Log.w("ChessVision","JPEG_LITE_SAVE_FAILED",it) }
            }
        }
    }

    /** The separate strict search may only revise confirmed history on complete proof. */
    private fun maybeReviewArchive() {
        if(storageBusy) return
        if(closed || archiveBusy) return
        val token=service.runToken ?: return
        val game=service.current ?: return
        val issue=database.journal().pendingIssues(game.id).firstOrNull() ?: return
        if(issue.runId!=token || !RecoveryWindows(database).supported(issue)) return
        val clip=game.videos.lastOrNull { it.status==VideoStatus.RECORDING } ?: return
        val now=SystemClock.elapsedRealtime()
        if(now-lastArchiveAttempt<1000) return
        val onset=database.journal().frame(token,RecoveryWindows(database).onsetSequence(issue)) ?: return
        val archived=FrameArchive.scan(application,game.id,clip.fileName)
        if(archived.malformedRows>0 || archived.evictedFrames>0) return
        val firstIndex=archived.rows.indexOfFirst { it.timestampNs>=onset.imageTimestampNs }
        if(firstIndex<0) return
        val anchorSans=GameHistory.sans(issue.anchorMoves)
        if(game.moves.map { it.san }.take(anchorSans.size)!=anchorSans) return
        lastArchiveAttempt=now;archiveBusy=true
        val basis=HistoryBasis.of(game)
        val revisions=database.journal().revisionCount(game.id)
        val generation=videoGeneration.get()
        val attemptEpoch=historyEpoch
        archiveWorker.execute {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val result=runCatching {
                val session=archiveSession?.takeIf { it.gameId==game.id && it.clipName==clip.fileName &&
                    it.issueId==issue.id && it.firstIndex==firstIndex }
                    ?: ArchiveReviewSession(application,game.id,clip.fileName,issue.anchorFen,
                        anchorSans,firstIndex,issue.id).also {
                        archiveSession?.close();archiveSession=it
                    }
                val progress=session.advance { closed || videoGeneration.get()!=generation }
                val proof=progress.proof
                val endpoint=progress.endpoint
                if(proof==null || endpoint==null || progress.sans.size<=game.moves.size ||
                    endpoint.captureElapsedMs?.let { SystemClock.elapsedRealtime()-it in 0..30_000 }!=true) null
                else {
                    val boundary=database.journal().lastFrame(token)
                    if(boundary==null || boundary.imageTimestampNs<endpoint.timestampNs) null
                    else {
                        val audit=OriginalVideoAudit.audit(game.startFen,progress.sans,
                            VideoAnalysisStore(database).originalThrough(game.id,token,endpoint.timestampNs))
                        if(!audit.accepted) null else ArchiveRecoveryClaim(clip.fileName,
                            proof.lastRunId,progress.sans,proof,progress.processed,firstIndex,
                            endpoint,boundary.sequence,audit)
                    }
                }
            }
            worker.execute archiveResult@{
                archiveBusy=false
                result.onFailure { android.util.Log.w("ChessVision","ARCHIVE_REVIEW_FAILED",it) }
                val claim=result.getOrNull() ?: return@archiveResult
                if(closed || videoGeneration.get()!=generation || service.runToken!=token || historyEpoch!=attemptEpoch) return@archiveResult
                val applied=runCatching { repository.applyArchiveRecovery(database,application,basis,revisions,issue,token,claim,
                        SystemClock.elapsedRealtime(),System.currentTimeMillis()) }
                    .onFailure { android.util.Log.w("ChessVision","ARCHIVE_APPLY_FAILED",it) }.getOrDefault(false)
                if(applied) {
                    service.reloadAfterRecovery()
                    journal.resetAfterRecovery(token)
                    historyEpoch++;delayedReview=DelayedWorkingReview()
                    rawEndpointReady=false
                    handoff=RecoveryHandoff(token,historyEpoch,requireNotNull(service.current).snapshot().moves,true)
                    android.util.Log.i("ChessVision","ARCHIVE_RECOVERY_APPLIED epoch=$historyEpoch moves=${handoff!!.moves}")
                    publish()
                }
            }
        }
    }
    private fun submit(action: SessionService.() -> Unit) {
        worker.execute {
            if(storageBusy) return@execute
            videoGeneration.incrementAndGet()
            val previous = service.runToken
            try {
                flushFrames()
                service.action()
                service.current?.let { if(journal.reconcileInitialStart(database,it.id)) service.reloadAfterRecovery() }
                transition(previous)
                publish()
                maybeReviewPaused()
            } catch (error: Exception) { fail(error, previous) }
        }
    }
    private fun publish(error: String? = null) {
        val summary = service.current?.let { journal.summary(it.id) } ?: JournalSummary()
        val current = service.current?.copy(uncertainties = summary.issues.filter { dev.chessvision.app.journal.blocksProtocol(it.state) })
        val moments=if(current!=null && service.runToken==null) reviewMoments(database,current) else emptyList()
        val working=current?.let { database.working().summary(it.id) }
        val inferred=current?.let { game ->
            val key=game.id to summary.revisions
            if(inferredCacheKey!=key) {
                inferredCacheKey=key
                inferredCacheValue=GameExport.inferredFromPly(game,database.journal().revisions(game.id))
            }
            inferredCacheValue
        }
        val analysis=if(current!=null && service.runToken==null && analysisPaused(current.id)) "STOPPED_BY_USER"
            else postGameAnalysis.takeIf { analysisGameId==current?.id && service.runToken==null }
        val next = SessionState(true, service.games(), current, service.runToken, error, summary, journalWarning, handoff,
            moments,analysis,
            working?.bestSans,working?.alternatives ?: 0,inferred,analysisProgress.takeIf { analysis=="VIDEO_RUNNING" },
            if(current!=null && service.runToken==null) analysisLog.read(current.id) else emptyList(),
            service.runToken!=null && transcriptCheck.divergenceMs!=null,
            if(current!=null && service.runToken==null) VideoLineSearch.setupWarning(current.startFen,
                dev.chessvision.app.storage.PreservedWorking.latestStart(database,current,summary.revisions)) else null,
            liveLite?.takeIf { latestVideoMs-it.analyzedThroughMs in 0..30000 })
        main.post { state = next; listeners.toList().forEach { it(next) } }
    }
    private fun fail(error: Exception, previous: String? = service.runToken) {
        runCatching { service.pause() }
        runCatching { transition(previous) }
        runCatching { publish("Не удалось сохранить/открыть партию: ${error.message}") }.onFailure {
            val next = SessionState(true, current = service.current, error = "Хранилище недоступно: ${error.message}")
            main.post { state = next; listeners.toList().forEach { it(next) } }
        }
    }
    /** Stop producers and pause first. Allows an isolated replay to drain the real workers. */
    override fun close() {
        check(Looper.myLooper() != Looper.getMainLooper())
        closed = true
        delayedWorker.shutdown()
        check(delayedWorker.awaitTermination(10, TimeUnit.SECONDS))
        recoveryWorker.shutdown()
        check(recoveryWorker.awaitTermination(10, TimeUnit.SECONDS))
        archiveWorker.execute { archiveSession?.close();archiveSession=null;jpegReader?.close();jpegReader=null }
        archiveWorker.shutdown()
        check(archiveWorker.awaitTermination(30, TimeUnit.SECONDS))
        worker.shutdown()
        check(worker.awaitTermination(10, TimeUnit.SECONDS))
        database.close()
    }
}
class ChessVisionApplication : Application() {
    val sessions by lazy { SessionController(this) }
}
