package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import java.util.UUID

/** Serial domain commands. A run token rejects camera events queued before pause/open/correction. */
class SessionService(private val repository: GameRepository, private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() }) {
    var current: SavedGame? = null
        private set
    var runToken: String? = null
        private set

    fun load() {
        repository.recoverInterrupted()
        current = repository.selectedId()?.let(repository::get)
    }
    fun games(): List<SavedGame> = repository.all()
    fun create(initialMoves: String = "") {
        pause()
        val time = now()
        val game = SavedGame(newId(), time, time)
        val checked = GameHistory.replay(game.startFen, initialMoves)
        val saved = GameHistory.withObservation(game, checked, time)
        repository.save(saved)
        repository.select(saved.id)
        current = saved
    }
    fun open(id: String) {
        val target = requireNotNull(repository.get(id)) { "Партия не найдена" }
        target.snapshot() // Validate before changing the selected game.
        pause()
        repository.select(id)
        current = repository.get(id)
    }
    fun resume() {
        val game = requireNotNull(current)
        require(game.status != SessionStatus.FINISHED) { "Партия завершена" }
        if (runToken != null) return
        save(game.copy(status = SessionStatus.ACTIVE, updatedAtMs = now()))
        runToken = newId()
    }
    fun pause(token: String? = null) {
        if (token != null && token != runToken) return
        runToken = null
        current?.takeIf { it.status == SessionStatus.ACTIVE }?.let {
            save(it.copy(status = SessionStatus.PAUSED, updatedAtMs = now()))
        }
    }
    fun observe(token: String, observation: BayesianMoveTracker.Snapshot) {
        val game = current ?: return
        if (token != runToken || game.status != SessionStatus.ACTIVE || game.snapshot() == observation) return
        save(GameHistory.withObservation(game, observation, now()))
    }
    fun correct(san: String) {
        val game = requireNotNull(current)
        require(game.status != SessionStatus.FINISHED) { "Партия завершена" }
        val checked = GameHistory.replay(game.startFen, san) // Invalid edit leaves the original intact.
        val changed = GameHistory.withObservation(game, checked, now()).copy(status = SessionStatus.PAUSED)
        save(changed)
        runToken = null
    }
    /** Completion is explicit. A saved candidate stays unconfirmed and excluded from history. */
    fun finish(result: String) {
        require(result in setOf("*", "1-0", "0-1", "1/2-1/2"))
        val game = requireNotNull(current)
        save(game.copy(status = SessionStatus.FINISHED, result = result, updatedAtMs = now()))
        runToken = null
    }
    fun video(gameId: String, clip: SavedVideo) {
        val game = repository.get(gameId) ?: return
        val existing = game.videos.find { it.fileName == clip.fileName }
        // A delayed start callback cannot overwrite a completed recording.
        if (existing != null && existing.status != VideoStatus.RECORDING && clip.status == VideoStatus.RECORDING) return
        val updated = game.copy(updatedAtMs = now(), videos = game.videos.filterNot { it.fileName == clip.fileName } + clip)
        repository.save(updated)
        if (current?.id == gameId) current = updated
    }
    private fun save(game: SavedGame) { repository.save(game); current = game }
}
