package dev.chessvision.app.data

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.*
import dev.chessvision.app.session.GameHistory
import java.util.UUID

/** Classify only proven preparation intervals. No SAN, candidate, raw frame or video is edited. */
fun RoomEvidenceJournal.reconcileInitialStart(db: GameDatabase, gameId: String): Boolean {
    var changed=false
    db.runInTransaction {
        val dao=db.journal()
        val run=dao.runs(gameId).firstOrNull() ?: return@runInTransaction
        val game=db.games().get(gameId) ?: return@runInTransaction
        if(run.revisionAtStart!=0L || run.startFen!=BayesianMoveTracker.START_FEN ||
            game.game.startFen!=run.startFen || GameHistory.sans(run.startMoves).isNotEmpty() || run.limited) return@runInTransaction
        val revisions=dao.revisions(gameId)
        // Existing manual / historical corrections are never reinterpreted by this startup policy.
        if(revisions.any { it.origin!="TRACKER" }) return@runInTransaction
        val first=dao.firstAcceptedFrame(run.id) ?: return@runInTransaction
        if(first.sequence !in 1..InitialRecordingBoundary.MAX_FRAMES.toLong()) return@runInTransaction
        val pending=dao.pendingIssues(gameId)
        val candidates=pending.filter { it.runId==run.id && it.state=="UNRESOLVED" &&
            it.reason in setOf("NO_OBSERVATION","NO_GEOMETRY") && it.startSequence!=null &&
            it.startSequence<first.sequence && it.anchorFen==run.startFen && GameHistory.sans(it.anchorMoves).isEmpty() &&
            it.endedAtMs!=null && it.endedAtMs<=first.wallMs }
        if(candidates.isEmpty()) return@runInTransaction
        // Storage errors, missing frames and unsupported earlier issues must stay visible.
        if(pending.any { it.runId==run.id && (it.startSequence==null || it.startSequence<=first.sequence) && it !in candidates }) return@runInTransaction
        val rows=dao.recoveryPage(run.id,1,first.sequence,InitialRecordingBoundary.MAX_FRAMES)
        val samples=rows.map { r ->
            val inputs=r.evidence?.let { runCatching { EvidenceCodec.decode(it) }.getOrNull() }
            InitialRecordingBoundary.Sample(r.sequence,r.elapsedMs,r.wallMs,r.imageTimestampNs,r.kind,r.anchorFen,r.anchorMoves,
                r.afterMoves,r.provisional,inputs?.getOrNull(r.selectedInput),inputs!=null,r.droppedCount)
        }
        val boundary=InitialRecordingBoundary.find(samples) ?: return@runInTransaction
        if(boundary.sequence!=first.sequence) return@runInTransaction
        val moves=game.moves.sortedBy { it.ply }.joinToString(" ") { it.san }
        dao.issues(candidates.map { it.copy(state="PRE_START") })
        dao.revision(HistoryRevisionRow(UUID.randomUUID().toString(),gameId,run.id,System.currentTimeMillis(),
            "INITIAL_START_V1 boundary=${run.id}:${boundary.sequence} witnesses=${boundary.witnesses.joinToString(",")} preparation=${candidates.joinToString(",") { it.id }}",
            moves,moves,game.game.provisionalSan,game.game.provisionalSan,game.game.result))
        changed=true
    }
    return changed
}
