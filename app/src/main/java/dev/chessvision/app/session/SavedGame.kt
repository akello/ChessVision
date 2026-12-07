package dev.chessvision.app.session

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.game.BayesianMoveTracker

/** Domain records contain no camera/runtime objects. Only confirmed SAN defines the position. */
enum class SessionStatus { PAUSED, ACTIVE, FINISHED }
enum class VideoStatus { DELETED, RECORDING, READY, INTERRUPTED, FAILED }
data class SavedMove(val san: String, val observedAtMs: Long)
data class SavedVideo(val fileName: String, val startedAtMs: Long, val status: VideoStatus, val error: String? = null)
data class SavedGame(
    val id: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val status: SessionStatus = SessionStatus.PAUSED,
    val startFen: String = BayesianMoveTracker.START_FEN,
    val moves: List<SavedMove> = emptyList(),
    val provisionalSan: String? = null,
    val provisionalAtMs: Long? = null,
    val result: String = "*",
    val videos: List<SavedVideo> = emptyList(),
    val uncertainties: List<dev.chessvision.app.journal.ProtocolIssue> = emptyList(),
) {
    fun snapshot(): BayesianMoveTracker.Snapshot = GameHistory.replay(startFen, moves.joinToString(" ") { it.san })
        .copy(provisionalSan = provisionalSan)
}

object GameHistory {
    fun replay(startFen: String, text: String): BayesianMoveTracker.Snapshot {
        val entered = text.replace(Regex("\\d+\\.(\\.\\.)?"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val list = MoveList(startFen)
        if (entered.isNotEmpty()) list.loadFromSan(entered.joinToString(" "))
        require(list.toSanArray().toList() == entered) { "Проверьте запись SAN и легальность ходов" }
        val board = Board().apply { loadFromFen(startFen) }
        // isMoveLegal alone is not a movement generator (e2-e5 may pass its checks).
        // Validate parsed SAN against Chesslib's generated legal moves, then apply it.
        for (move in list) require(move in board.legalMoves() && board.doMove(move)) { "Недопустимый ход" }
        return BayesianMoveTracker.Snapshot(board.fen, if (list.isEmpty()) "" else list.toSanWithMoveNumbers(), null)
    }

    fun sans(text: String): List<String> = text.replace(Regex("\\d+\\.(\\.\\.)?"), " ").trim()
        .split(Regex("\\s+")).filter { it.isNotEmpty() }

    fun withObservation(old: SavedGame, observation: BayesianMoveTracker.Snapshot, now: Long): SavedGame {
        val checked = replay(old.startFen, observation.moves)
        require(checked.fen == observation.fen) { "История не соответствует FEN" }
        observation.provisionalSan?.let { san -> replay(observation.fen, san) }
        val sans = sans(checked.moves)
        var prefix = 0
        while (prefix < minOf(sans.size, old.moves.size) && sans[prefix] == old.moves[prefix].san) prefix++
        val candidateTime = if (old.provisionalSan == observation.provisionalSan && old.moves.map { it.san } == sans)
            old.provisionalAtMs else observation.provisionalSan?.let { now }
        return old.copy(updatedAtMs = now, moves = sans.mapIndexed { index, san ->
            if (index < prefix) old.moves[index] else SavedMove(san, now)
        }, provisionalSan = observation.provisionalSan, provisionalAtMs = candidateTime)
    }
}

/** All methods are synchronous; callers must use a serial background worker. */
interface GameRepository {
    fun all(): List<SavedGame>
    fun get(id: String): SavedGame?
    fun save(game: SavedGame)
    fun saveHistory(game: SavedGame, origin: String, runId: String? = null) = save(game)
    fun selectedId(): String?
    fun select(id: String)
    /** Atomic cold-start repair; never promote a candidate or invent a completed video. */
    fun recoverInterrupted()
}
