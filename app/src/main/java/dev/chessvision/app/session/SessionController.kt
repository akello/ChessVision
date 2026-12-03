package dev.chessvision.app.session

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One process-owned writer serializes game commands and bounded evidence batches. */
data class SessionState(val loaded: Boolean = false, val games: List<SavedGame> = emptyList(),
    val current: SavedGame? = null, val runToken: String? = null, val error: String? = null,
    val journal: JournalSummary = JournalSummary(), val journalWarning: String? = null)
class SessionController(application: Application) {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val database by lazy { GameDatabase.open(application) }
    private val repository by lazy { RoomGameRepository(database) }
    private val service by lazy { SessionService(repository) }
    private val journal by lazy { RoomEvidenceJournal(database, spaceAvailable = { application.filesDir.usableSpace > 64L * 1024 * 1024 }) }
    private val inbox = EvidenceInbox()
    private var journalWarning: String? = null
    private var lost: FrameEvidence? = null
    private val listeners = mutableSetOf<(SessionState) -> Unit>() // Main thread only.
    private var state = SessionState()
    init {
        submit { journal.recoverInterrupted(System.currentTimeMillis()); load() }
        worker.scheduleWithFixedDelay({
            try { if (flushFrames()) publish() }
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
    fun evidence(token: String, frame: FrameEvidence) { inbox.offer(token, frame) }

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
        val frames = inbox.drain()
        if (frames.isEmpty()) return false
        val token = service.runToken ?: return false
        // Store observations first. A later history-write failure leaves evidence available.
        append(token, frames)
        for (frame in frames) frame.after?.let { service.observe(token, it) }
        return true
    }
    private fun transition(previous: String?) {
        val next = service.runToken
        if (previous == next) return
        val remaining = inbox.switchTo(next)
        if (previous != null) {
            append(previous, remaining)
            runCatching { journal.end(previous, if (lost == null) "PAUSED_OR_REVIEWED" else "JOURNAL_WRITE_FAILED", System.currentTimeMillis(), lost) }
                .onFailure { journalWarning = "Не удалось закрыть журнал: ${it.message}" }
        }
        lost = null
        if (next != null) {
            journal.start(next, requireNotNull(service.current), SystemClock.elapsedRealtime(), System.currentTimeMillis())
        }
    }
    private fun submit(action: SessionService.() -> Unit) {
        worker.execute {
            val previous = service.runToken
            try {
                flushFrames()
                service.action()
                transition(previous)
                publish()
            } catch (error: Exception) { fail(error, previous) }
        }
    }
    private fun publish(error: String? = null) {
        val summary = service.current?.let { journal.summary(it.id) } ?: JournalSummary()
        val current = service.current?.copy(uncertainties = summary.issues)
        val next = SessionState(true, service.games(), current, service.runToken, error, summary, journalWarning)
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
