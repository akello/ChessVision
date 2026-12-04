package dev.chessvision.app.session

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One process-owned writer serializes game commands and bounded evidence batches. */
data class RecoveryHandoff(val token: String, val epoch: Long, val moves: String, val historical: Boolean = false)
data class SessionState(val loaded: Boolean = false, val games: List<SavedGame> = emptyList(),
    val current: SavedGame? = null, val runToken: String? = null, val error: String? = null,
    val journal: JournalSummary = JournalSummary(), val journalWarning: String? = null,
    val recovery: RecoveryHandoff? = null, val reviewMoments: List<ReviewMoment> = emptyList(),
    val postGameAnalysis: String? = null)
class SessionController(application: Application) {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val database by lazy { GameDatabase.open(application) }
    private val repository by lazy { RoomGameRepository(database) }
    private val service by lazy { SessionService(repository) }
    private val journal by lazy { RoomEvidenceJournal(database, spaceAvailable = { application.filesDir.usableSpace > 64L * 1024 * 1024 }) }
    private val inbox = EvidenceInbox()
    private val recoveryWorker = Executors.newSingleThreadExecutor()
    private val recoveryInputCache = HistoryRecovery.InputCache() // Accessed only on recoveryWorker.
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
    private var postGameAnalysis: String? = null
    private var analysisGameId: String? = null
    init {
        submit { journal.recoverInterrupted(System.currentTimeMillis()); load() }
        worker.scheduleWithFixedDelay({
            try { if (flushFrames()) publish(); maybeRecover(); maybeReviewPaused() }
            catch (error: Exception) { fail(error) }
        }, 1, 1, TimeUnit.SECONDS)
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
    }

    private fun maybeReviewPaused() {
        if(recoveryBusy || service.runToken!=null) return
        val game=service.current?.takeIf { it.status==SessionStatus.PAUSED } ?: return
        val issue=database.journal().pendingIssues(game.id).firstOrNull() ?: return
        val run=database.journal().runs(game.id).lastOrNull() ?: return
        val end=run.endedWallMs ?: return
        val last=database.journal().lastFrame(run.id) ?: return
        val attempt=PausedAttempt(HistoryBasis.of(game),database.journal().revisionCount(game.id),issue,
            PausedRecoveryBoundary(run.id,last.sequence,end))
        if(pausedAttempt==attempt) return
        pausedAttempt=attempt; analysisGameId=game.id; postGameAnalysis="RUNNING"; recoveryBusy=true
        publish()
        recoveryWorker.execute {
            val result=runCatching {
                val frames=RecoveryWindows(database,paused=true).evidence(issue,run.id)
                if(frames==null) RecoveryResult("WINDOW_LIMIT") else HistoryRecovery(inputCache=recoveryInputCache).recover(issue.anchorFen,frames)
            }
            worker.execute pausedResult@{
                recoveryBusy=false
                if(service.runToken!=null || service.current?.id!=game.id) return@pausedResult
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
                publish()
            }
        }
    }

    private fun append(token: String, frames: List<FrameEvidence>) {
        if (frames.isEmpty()) return
        try {
            val batch = listOfNotNull(lost) + frames
            journal.append(token, batch)
            lost = null; journalWarning = null
        } catch (error: Exception) {
            // Continue the camera. The next successful batch records the loss explicitly.
            val last = frames.last()
            lost = last.copy(before = lost?.before ?: frames.first().before, wallMs = lost?.wallMs ?: frames.first().wallMs, kind = "JOURNAL_WRITE_FAILED", inputs = emptyList(), selectedInput = -1,
                after = null, droppedCount = (lost?.droppedCount ?: 0) + frames.size)
            journalWarning = "Журнал временно недоступен: ${error.message}"
        }
    }
    private fun flushFrames(): Boolean {
        val frames = inbox.drain().map { if (it.historyEpoch == historyEpoch) it else it.copy(kind="STALE_HISTORY",after=null) }
        if (frames.isEmpty()) return false
        val token = service.runToken ?: return false
        // Store observations first. A later history-write failure leaves evidence available.
        append(token, frames)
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
        if (next != null) {
            journal.start(next, requireNotNull(service.current), SystemClock.elapsedRealtime(), System.currentTimeMillis())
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
                lastRecoveryAttempt=0
                maybeRecover()
            }
        }
    }
    private fun maybeRecover() {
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
                            historyEpoch++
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
    private fun submit(action: SessionService.() -> Unit) {
        worker.execute {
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
        val next = SessionState(true, service.games(), current, service.runToken, error, summary, journalWarning, handoff,
            moments,postGameAnalysis.takeIf { analysisGameId==current?.id && service.runToken==null })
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
}
class ChessVisionApplication : Application() {
    val sessions by lazy { SessionController(this) }
}
