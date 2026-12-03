package dev.chessvision.app.data

import dev.chessvision.app.journal.*
import dev.chessvision.app.session.SavedGame

fun ProtocolIssueRow.toDomain() = ProtocolIssue(id, startedAtMs, endedAtMs, reason, anchorMoves, anchorFen, state)

/** Shares the serial session worker. A failed batch never advances the in-memory reducer. */
class RoomEvidenceJournal(private val db: GameDatabase,
    private val gameByteLimit: Long = 64L * 1024 * 1024,
    private val globalByteLimit: Long = 256L * 1024 * 1024,
    private val gameFrameLimit: Long = 100_000,
    private val spaceAvailable: () -> Boolean = { true }) {
    private val dao get() = db.journal()
    private val reducers = mutableMapOf<String, DisputeTracker>()
    fun start(id: String, game: SavedGame, elapsedMs: Long, wallMs: Long) {
        if (dao.run(id) != null) return
        dao.start(JournalRunRow(id, game.id, wallMs, elapsedMs, null, null, game.startFen,
            game.snapshot().moves, "nano-v6-int8:e6633a41;geometry-v2:a878e9c6;ADR016;codec1"))
        reducers[id] = DisputeTracker(id)
    }
    fun append(id: String, batch: List<FrameEvidence>) {
        if (batch.isEmpty()) return
        val run = requireNotNull(dao.run(id))
        check(run.endedWallMs == null) { "Journal run already closed" }
        val reducer = (reducers[id] ?: DisputeTracker(id)).fork()
        db.runInTransaction {
            var gameBytes = dao.bytes(run.gameId)
            var totalBytes = dao.totalBytes()
            var gameFrames = dao.count(run.gameId)
            var addedBytes = 0L
            var limited = run.limited
            val rows = mutableListOf<JournalFrameRow>()
            val issues = mutableListOf<ProtocolIssueRow>()
            var lastSequence = dao.lastFrame(id)?.sequence ?: -1
            for (frame in batch) {
                require(frame.sequence > lastSequence)
                lastSequence = frame.sequence
                if (gameFrames >= gameFrameLimit) {
                    if (!limited) issues += limitIssue(run, frame)
                    limited = true
                    break
                }
                val encoded = EvidenceCodec.encode(frame.inputs)
                val retain = gameBytes + encoded.size <= gameByteLimit && totalBytes + encoded.size <= globalByteLimit && spaceAvailable()
                if (!retain && !limited) issues += limitIssue(run, frame)
                limited = limited || !retain
                val payload = encoded.takeIf { retain }
                rows += JournalFrameRow(id, frame.sequence, frame.elapsedMs, frame.wallMs, frame.imageTimestampNs,
                    frame.kind, frame.before.fen, frame.before.moves, frame.after?.moves, frame.after?.provisionalSan,
                    if (retain) frame.selectedInput else -1, payload, frame.videoFile, frame.videoOffsetMs, frame.droppedCount)
                issues += reducer.observe(frame).map { it.row(run) }
                val size = payload?.size?.toLong() ?: 0
                gameBytes += size; totalBytes += size; addedBytes += size; gameFrames++
            }
            dao.frames(rows)
            dao.issues(issues)
            dao.update(run.copy(byteCount = run.byteCount + addedBytes, frameCount = run.frameCount + rows.size, limited = limited))
        }
        reducers[id] = reducer
    }
    private fun limitIssue(run: JournalRunRow, frame: FrameEvidence) = ProtocolIssueRow(
        "${run.id}:limit", run.gameId, run.id, frame.wallMs, null, "EVIDENCE_LIMIT", frame.before.moves, frame.before.fen, "UNRESOLVED")
    private fun ProtocolIssue.row(run: JournalRunRow) = ProtocolIssueRow(id, run.gameId, run.id,
        startedAtMs, endedAtMs, reason, anchorMoves, anchorFen, state)
    fun end(id: String, reason: String, wallMs: Long, loss: FrameEvidence? = null) {
        val run = dao.run(id) ?: return
        if (run.endedWallMs != null) return
        val reducer = reducers[id]?.fork()
        db.runInTransaction {
            dao.issues(reducer?.end(wallMs)?.map { it.row(run) } ?: emptyList())
            loss?.let { dao.issues(listOf(ProtocolIssueRow("$id:write-loss", run.gameId, id, it.wallMs,
                wallMs, "JOURNAL_WRITE_FAILED", it.before.moves, it.before.fen, "UNRESOLVED"))) }
            dao.update(run.copy(endedWallMs = wallMs, endReason = reason))
        }
        reducers.remove(id)
    }
    fun recoverInterrupted(wallMs: Long) {
        db.runInTransaction {
            for (run in dao.unfinished()) {
                val last = dao.lastFrame(run.id)
                dao.issues(dao.openIssues(run.id).map { it.copy(endedAtMs = wallMs, state = "UNRESOLVED") })
                val anchor = last?.afterMoves ?: last?.anchorMoves ?: run.startMoves
                dao.issues(listOf(ProtocolIssueRow("${run.id}:interrupted", run.gameId, run.id,
                    last?.wallMs ?: run.startedWallMs, wallMs, "PROCESS_INTERRUPTED",
                    anchor, dev.chessvision.app.session.GameHistory.replay(run.startFen, anchor).fen, "UNRESOLVED")))
                dao.update(run.copy(endedWallMs = wallMs, endReason = "PROCESS_INTERRUPTED"))
            }
        }
        reducers.clear()
    }
    fun resetAfterRecovery(runId: String) { reducers[runId] = DisputeTracker(runId) }
    fun summary(gameId: String) = JournalSummary(dao.count(gameId), dao.bytes(gameId), dao.revisionCount(gameId),
        dao.limited(gameId), dao.issues(gameId).map { it.toDomain() })
}

/** Validate the exact saved basis again inside the same transaction as revision + resolution. */
fun RoomGameRepository.applyRecovery(db: GameDatabase, expected: dev.chessvision.app.session.HistoryBasis,
    expectedRevisions: Long, issue: ProtocolIssueRow, result: dev.chessvision.app.recovery.RecoveryResult,
    nowMs: Long): Boolean {
    var applied = false
    db.runInTransaction {
        val game = get(expected.id) ?: return@runInTransaction
        if (dev.chessvision.app.session.HistoryBasis.of(game) != expected ||
            db.journal().revisionCount(game.id) != expectedRevisions ||
            db.journal().issues(game.id).find { it.id == issue.id } != issue || result.status != "UNIQUE") return@runInTransaction
        val run = db.journal().run(issue.runId) ?: return@runInTransaction
        if (game.status != dev.chessvision.app.session.SessionStatus.ACTIVE ||
            run.gameId != game.id || run.endedWallMs != null ||
            dev.chessvision.app.session.GameHistory.replay(game.startFen,issue.anchorMoves).fen != issue.anchorFen) return@runInTransaction
        val prefix = dev.chessvision.app.session.GameHistory.sans(issue.anchorMoves)
        if (game.moves.take(prefix.size).map { it.san } != prefix || game.moves.size > prefix.size + 4) return@runInTransaction
        val observation = dev.chessvision.app.session.GameHistory.replay(game.startFen,(prefix + result.sans).joinToString(" "))
        saveHistory(dev.chessvision.app.session.GameHistory.withObservation(game,observation,nowMs),
            "RECOVERY_V1 horizon=4 nodes=${result.nodes} frames=${result.frames.joinToString(",")}",issue.runId)
        db.journal().issues(listOf(issue.copy(state="RESOLVED",endedAtMs=nowMs)))
        applied = true
    }
    return applied
}
