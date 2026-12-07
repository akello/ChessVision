package dev.chessvision.app.data

import dev.chessvision.app.journal.*
import dev.chessvision.app.session.SavedGame

fun ProtocolIssueRow.toDomain() = ProtocolIssue(id, startedAtMs, endedAtMs, reason, anchorMoves, anchorFen, state, startSequence)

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
        db.runInTransaction {
            val previous=dao.runs(game.id).lastOrNull()
            if (previous?.endedWallMs!=null && previous.endReason!="PROCESS_INTERRUPTED") {
                val snapshot=game.snapshot()
                val last=dao.lastFrame(previous.id)
                dao.issues(listOf(ProtocolIssueRow("${previous.id}:pause",game.id,previous.id,
                    previous.endedWallMs,wallMs,"CAPTURE_PAUSED",snapshot.moves,snapshot.fen,"UNRESOLVED",last?.sequence)))
            }
            dao.start(JournalRunRow(id, game.id, wallMs, elapsedMs, null, null, game.startFen,
                game.snapshot().moves, "nano-v6-int8:e6633a41;geometry-v2:a878e9c6;ADR016;codec1", revisionAtStart=dao.revisionCount(game.id)))
        }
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
                issues += reducer.observe(frame).map { it.row(run,rows) }
                val size = payload?.size?.toLong() ?: 0
                gameBytes += size; totalBytes += size; addedBytes += size; gameFrames++
            }
            dao.frames(rows)
            dao.issues(issues)
            dao.update(run.copy(byteCount = run.byteCount + addedBytes, frameCount = run.frameCount + rows.size, limited = limited))
            reconcileInitialStart(db,run.gameId)
        }
        reducers[id] = reducer
    }
    private fun limitIssue(run: JournalRunRow, frame: FrameEvidence) = ProtocolIssueRow(
        "${run.id}:limit", run.gameId, run.id, frame.wallMs, null, "EVIDENCE_LIMIT", frame.before.moves, frame.before.fen, "UNRESOLVED")
    private fun ProtocolIssue.row(run: JournalRunRow, pending: List<JournalFrameRow> = emptyList()): ProtocolIssueRow {
        val base = ProtocolIssueRow(id, run.gameId, run.id,
            startedAtMs, endedAtMs, reason, anchorMoves, anchorFen, state, startSequence)
        val elapsed = chainContextElapsedMs ?: return base
        val sources = pending.filter { it.elapsedMs == elapsed } + dao.contextFrames(run.id,elapsed)
        val source = sources.singleOrNull() ?: return base.copy(reason="CHAIN_CONTEXT_MISSING")
        val prefix = dev.chessvision.app.session.GameHistory.sans(anchorMoves)
        fun compatible(text: String) = dev.chessvision.app.session.GameHistory.sans(text).let { it == prefix.take(it.size) }
        if(source.runId!=run.id || source.sequence>requireNotNull(startSequence) || source.evidence==null ||
            source.kind!="CONSISTENT" || source.selectedInput<0 || source.imageTimestampNs<=0 ||
            !compatible(source.anchorMoves) || source.afterMoves?.let { !compatible(it) } == true)
            return base.copy(reason="CHAIN_CONTEXT_MISSING")
        // Only widen the read boundary. No SAN candidate or old tensor enters live state.
        return base.copy(startSequence=source.sequence)
    }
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
                    anchor, dev.chessvision.app.session.GameHistory.replay(run.startFen, anchor).fen, "UNRESOLVED",last?.sequence)))
                dao.update(run.copy(endedWallMs = wallMs, endReason = "PROCESS_INTERRUPTED"))
            }
        }
        reducers.clear()
    }
    fun resetAfterRecovery(runId: String) { reducers[runId] = DisputeTracker(runId) }
    internal fun canRetainReview(gameId: String, bytes: Long) = dao.bytes(gameId)+bytes<=gameByteLimit &&
        dao.totalBytes()+bytes<=globalByteLimit && spaceAvailable()
    fun summary(gameId: String) = JournalSummary(dao.count(gameId), dao.bytes(gameId), dao.revisionCount(gameId),
        dao.limited(gameId), dao.issues(gameId).map { it.toDomain() })
}

/** Validate the exact saved basis again inside the same transaction as revision + resolution. */
fun RoomGameRepository.applyRecovery(db: GameDatabase, expected: dev.chessvision.app.session.HistoryBasis,
    expectedRevisions: Long, issue: ProtocolIssueRow, result: dev.chessvision.app.recovery.RecoveryResult,
    nowMs: Long, activeRunId: String = issue.runId, nowElapsedMs: Long = result.lastElapsedMs): Boolean =
    applyRecoveryChecked(db,expected,expectedRevisions,issue,result,nowMs,activeRunId,nowElapsedMs,null)

data class PausedRecoveryBoundary(val runId: String, val sequence: Long, val endedWallMs: Long)

/** Closed historical evidence, never a fresh camera observation or a live handoff. */
fun RoomGameRepository.applyPausedRecovery(db: GameDatabase, expected: dev.chessvision.app.session.HistoryBasis,
    expectedRevisions: Long, issue: ProtocolIssueRow, result: dev.chessvision.app.recovery.RecoveryResult,
    nowMs: Long, boundary: PausedRecoveryBoundary): Boolean =
    applyRecoveryChecked(db,expected,expectedRevisions,issue,result,nowMs,boundary.runId,0,boundary)

private fun RoomGameRepository.applyRecoveryChecked(db: GameDatabase, expected: dev.chessvision.app.session.HistoryBasis,
    expectedRevisions: Long, issue: ProtocolIssueRow, result: dev.chessvision.app.recovery.RecoveryResult,
    nowMs: Long, activeRunId: String, nowElapsedMs: Long, paused: PausedRecoveryBoundary?): Boolean {
    var applied = false
    db.runInTransaction {
        val game = get(expected.id) ?: return@runInTransaction
        if (dev.chessvision.app.session.HistoryBasis.of(game) != expected ||
            db.journal().revisionCount(game.id) != expectedRevisions ||
            db.journal().issues(game.id).find { it.id == issue.id } != issue || result.status != "UNIQUE") return@runInTransaction
        val window = RecoveryWindows(db,paused!=null).eligible(issue,activeRunId) ?: return@runInTransaction
        val run = window.last()
        if (result.lastRunId != activeRunId || result.references.isEmpty()) return@runInTransaction
        if (paused==null) {
            if(nowElapsedMs-result.lastElapsedMs !in 0..(if(result.historical) 30000 else 3000)) return@runInTransaction
        } else {
            // Only the exact frozen end of the latest closed run. No convenient older tail,
            // no delayed Lite overlays, and no endpoint clock pretending to be current.
            if(result.reviewedReferences.isNotEmpty() || result.rejectedReferences.isNotEmpty() ||
                run.endedWallMs!=paused.endedWallMs || db.journal().lastFrame(run.id)?.sequence!=paused.sequence ||
                result.references.last()!=dev.chessvision.app.recovery.EvidenceRef(run.id,paused.sequence)) return@runInTransaction
        }
        if (result.references.any { ref -> ref.runId !in window.map { it.id } || db.journal().frame(ref.runId,ref.sequence)?.evidence == null }) return@runInTransaction
        val endpoint=result.references.last()
        if (endpoint.runId != activeRunId || db.journal().frame(endpoint.runId,endpoint.sequence)?.elapsedMs != result.lastElapsedMs) return@runInTransaction
        if(issue.runId==activeRunId && RecoveryWindows(db,paused!=null).onsetSequence(issue)>endpoint.sequence) return@runInTransaction
        // Delayed evidence is valid only for its original capture, with a persisted two-frame batch.
        if (result.reviewedReferences.any { ref ->
                ref !in result.references || db.journal().review(ref.runId,ref.sequence)?.modelHash != ReviewedBatch.MODEL_HASH
            }) return@runInTransaction
        if (result.historical) {
            val endReview=db.journal().review(endpoint.runId,endpoint.sequence) ?: return@runInTransaction
            val pair=result.reviewedReferences.filter { ref ->
                ref.runId==activeRunId && db.journal().review(ref.runId,ref.sequence)?.batchId==endReview.batchId
            }
            if(pair.size!=2 || nowElapsedMs<endReview.completedElapsedMs) return@runInTransaction
        }
        if(result.rejectedReferences.isNotEmpty() && !result.historical) return@runInTransaction
        if(result.rejectedReferences.any { ref ->
                ref.runId !in window.map { it.id } || db.journal().frame(ref.runId,ref.sequence)?.evidence==null
            }) return@runInTransaction
        if (game.status != (if(paused==null) dev.chessvision.app.session.SessionStatus.ACTIVE else dev.chessvision.app.session.SessionStatus.PAUSED) ||
            run.gameId != game.id ||
            dev.chessvision.app.session.GameHistory.replay(game.startFen,issue.anchorMoves).fen != issue.anchorFen) return@runInTransaction
        val prefix = dev.chessvision.app.session.GameHistory.sans(issue.anchorMoves)
        if (game.moves.take(prefix.size).map { it.san } != prefix || game.moves.size > prefix.size + result.horizon ||
            result.horizon !in 1..6 || result.sans.size > result.horizon) return@runInTransaction
        val proved = prefix + result.sans
        val observation = dev.chessvision.app.session.GameHistory.replay(game.startFen,proved.joinToString(" "))
        val policy=RecoveryWindows(db,paused!=null)
        val covered=db.journal().pendingIssues(game.id).filter { other ->
            val index=window.indexOfFirst { it.id==other.runId }
            val otherPrefix=dev.chessvision.app.session.GameHistory.sans(other.anchorMoves)
            policy.supported(other) && index>=0 && otherPrefix.size>=prefix.size &&
                otherPrefix==proved.take(otherPrefix.size) &&
                runCatching { dev.chessvision.app.session.GameHistory.replay(game.startFen,other.anchorMoves).fen }.getOrNull()==other.anchorFen &&
                (index>0 || policy.startSequence(other)>=policy.startSequence(issue)) &&
                (other.runId!=activeRunId || maxOf(policy.startSequence(other),policy.onsetSequence(other))<=endpoint.sequence)
        }
        if(covered.none { it.id==issue.id }) return@runInTransaction
        saveHistory(dev.chessvision.app.session.GameHistory.withObservation(game,observation,nowMs),
            "${if(paused!=null) "RECOVERY_V5_POSTGAME" else if(result.historical) "RECOVERY_V4_REVIEW" else "RECOVERY_V3"} anchor=${issue.id} resolved=${covered.joinToString(",") { it.id }} horizon=${result.horizon} nodes=${result.nodes} frames=${result.references.joinToString(",") { "${it.runId}:${it.sequence}" }} reviewed=${result.reviewedReferences.joinToString(",") { "${it.runId}:${it.sequence}" }} rejected=${result.rejectedReferences.joinToString(",") { "${it.runId}:${it.sequence}" }}",activeRunId)
        db.journal().issues(covered.map { it.copy(state="RESOLVED",endedAtMs=nowMs) })
        if(result.historical) {
            // Everything after this capture still needs fresh evidence; never claim a current board.
            val source=requireNotNull(db.journal().frame(activeRunId,endpoint.sequence))
            db.journal().issues(listOf(ProtocolIssueRow("$activeRunId:review-tail:${endpoint.sequence}",game.id,activeRunId,
                source.wallMs,null,"REVIEW_TAIL",observation.moves,observation.fen,"UNRESOLVED",endpoint.sequence+1)))
        }
        applied = true
    }
    return applied
}

/** Store a delayed interpretation alongside original samples, never as new camera frames. */
fun RoomEvidenceJournal.storeReview(db: GameDatabase, runId: String, batch: ReviewedBatch): Boolean {
    var saved=false
    db.runInTransaction {
        val dao=db.journal();val run=dao.run(runId) ?: return@runInTransaction
        if(run.endedWallMs!=null || run.limited || batch.frames.size!=2 || batch.id.isBlank() || batch.historyEpoch<0) return@runInTransaction
        val a=batch.frames.first();val b=batch.frames.last()
        if(b.sequence<=a.sequence || b.elapsedMs-a.elapsedMs !in 500..3000 || b.imageTimestampNs<=a.imageTimestampNs ||
            batch.completedElapsedMs-b.elapsedMs !in 0..30000 || batch.completedElapsedMs<batch.startedElapsedMs || batch.startedElapsedMs<b.elapsedMs) return@runInTransaction
        val sources=dao.recoveryPage(runId,a.sequence,b.sequence,32)
        if(sources.size.toLong()!=b.sequence-a.sequence+1 || sources.any { it.evidence==null || it.imageTimestampNs<=0 ||
            it.kind in setOf("NO_GEOMETRY","CAMERA_ERROR","ANALYSIS_ERROR","FRAME_GAP","QUEUE_OVERFLOW","STALE_HISTORY") }) return@runInTransaction
        for(f in batch.frames) {
            val source=sources.find { it.sequence==f.sequence } ?: return@runInTransaction
            if(source.elapsedMs!=f.elapsedMs || source.imageTimestampNs!=f.imageTimestampNs || dao.review(runId,f.sequence)!=null ||
                f.inputs.size!=2 || f.inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop")) return@runInTransaction
        }
        val rows=batch.frames.map { ReviewFrameRow(runId,it.sequence,batch.id,batch.historyEpoch,ReviewedBatch.MODEL_HASH,
            batch.startedElapsedMs,batch.completedElapsedMs,EvidenceCodec.encode(it.inputs)) }
        val bytes=rows.sumOf { it.evidence.size.toLong() }
        if(!canRetainReview(run.gameId,bytes)) return@runInTransaction
        dao.reviews(rows);dao.update(run.copy(byteCount=run.byteCount+bytes));saved=true
    }
    return saved
}
