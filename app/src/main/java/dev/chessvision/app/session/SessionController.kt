package dev.chessvision.app.session

import android.app.Application
import android.os.Handler
import android.os.Looper
import dev.chessvision.app.data.GameDatabase
import dev.chessvision.app.data.RoomGameRepository
import dev.chessvision.app.game.BayesianMoveTracker
import java.util.concurrent.Executors

/** Process-owned writer survives Activity recreation. No disk access occurs on the main thread. */
data class SessionState(val loaded: Boolean = false, val games: List<SavedGame> = emptyList(),
    val current: SavedGame? = null, val runToken: String? = null, val error: String? = null)
class SessionController(application: Application) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val service by lazy { SessionService(RoomGameRepository(GameDatabase.open(application))) }
    private val listeners = mutableSetOf<(SessionState) -> Unit>() // Main thread only.
    private var state = SessionState()
    init { submit { load() } }
    fun subscribe(listener: (SessionState) -> Unit): () -> Unit {
        check(Looper.myLooper()==Looper.getMainLooper())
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
    fun observe(token: String, game: BayesianMoveTracker.Snapshot) = submit { observe(token, game) }
    fun video(id: String, clip: SavedVideo) = submit { video(id,clip) }
    // Debug bootstrap is explicit and creates an ordinary saved session; never auto-resumes it.
    fun importDebug(san: String) = submit { create(san) }
    private fun submit(action: SessionService.() -> Unit) {
        worker.execute {
            try {
                service.action()
                val next=SessionState(true,service.games(),service.current,service.runToken)
                main.post { state=next; listeners.toList().forEach { it(next) } }
            } catch(error: Exception) {
                // Stop accepting camera events if storage fails; never advertise an unsaved move.
                runCatching { service.pause() }
                val next=SessionState(true,runCatching { service.games() }.getOrDefault(emptyList()),service.current,null,
                    "Не удалось сохранить/открыть партию: ${error.message}")
                main.post { state=next; listeners.toList().forEach { it(next) } }
            }
        }
    }
}
class ChessVisionApplication : Application() {
    val sessions by lazy { SessionController(this) }
}
