package dev.chessvision.app.data

import android.content.Context
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryResult
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.session.HistoryBasis
import dev.chessvision.app.session.SessionStatus
import dev.chessvision.app.session.VideoStatus
import dev.chessvision.app.video.OriginalVideoAudit

/** A claim produced only from fresh archive files on a background worker.
 * The final transaction rechecks the exact game and source boundary. */
data class ArchiveRecoveryClaim(val clipName:String,val archiveRunId:String,
    val sans:List<String>,val proof:RecoveryResult,val processed:Int,val firstIndex:Int,
    val endpoint:FrameArchive.Row,val auditedThroughSequence:Long,
    val audit:OriginalVideoAudit.Audit)

fun RoomGameRepository.applyArchiveRecovery(db:GameDatabase, context:Context,
    expected:HistoryBasis, expectedRevisions:Long, issue:ProtocolIssueRow,
    activeRunId:String, claim:ArchiveRecoveryClaim, nowElapsedMs:Long, nowWallMs:Long):Boolean {
    val proof=claim.proof
    if(!claim.audit.accepted || claim.firstIndex<0 ||
        claim.archiveRunId!="archive:${expected.id}:${claim.clipName}:${claim.firstIndex}" ||
        proof.status!="UNIQUE" || proof.horizon!=6 ||
        proof.lastRunId!=claim.archiveRunId || proof.references.lastOrNull()?.sequence!=claim.processed.toLong() ||
        proof.references.any { it.runId!=claim.archiveRunId || it.sequence !in 1..claim.processed.toLong() } ||
        proof.lastElapsedMs!=claim.endpoint.elapsedMs ||
        claim.sans.takeLast(proof.sans.size)!=proof.sans ||
        claim.endpoint.captureElapsedMs?.let { nowElapsedMs-it in 0..30_000 }!=true) return false
    // Independently re-open the durable index and reject thinning for strict proofs;
    // verify that the exact source image used as the proof endpoint still exists.
    val scan=FrameArchive.scan(context,expected.id,claim.clipName)
    if(scan.malformedRows>0 || scan.evictedFrames>0 || claim.processed<=0 || scan.rows.size<claim.firstIndex+claim.processed ||
        scan.rows[claim.firstIndex+claim.processed-1]!=claim.endpoint) return false
    var applied=false
    db.runInTransaction {
        val game=get(expected.id) ?: return@runInTransaction
        val dao=db.journal()
        val run=dao.run(activeRunId) ?: return@runInTransaction
        if(HistoryBasis.of(game)!=expected || dao.revisionCount(game.id)!=expectedRevisions ||
            game.status!=SessionStatus.ACTIVE || run.gameId!=game.id || run.endedWallMs!=null || run.limited ||
            game.videos.none { it.fileName==claim.clipName && it.status==VideoStatus.RECORDING } ||
            dao.pendingIssues(game.id).firstOrNull()!=issue || issue.runId!=activeRunId ||
            !RecoveryWindows(db).supported(issue)) return@runInTransaction
        val auditBoundary=dao.frame(activeRunId,claim.auditedThroughSequence)
            ?: return@runInTransaction
        if(auditBoundary.imageTimestampNs<claim.endpoint.timestampNs) return@runInTransaction
        val onset=RecoveryWindows(db).onsetSequence(issue)
        val onsetFrame=dao.frame(activeRunId,onset) ?: return@runInTransaction
        if(onsetFrame.imageTimestampNs<=0 || onsetFrame.imageTimestampNs>claim.endpoint.timestampNs) return@runInTransaction
        // The claim must begin at the first captured image at/after the issue.
        // A convenient later tail could conceal a contradictory transition.
        if(scan.rows.indexOfFirst { it.timestampNs>=onsetFrame.imageTimestampNs }!=claim.firstIndex)
            return@runInTransaction
        val confirmed=game.moves.map { it.san }
        if(claim.sans.size<=confirmed.size || claim.sans.take(confirmed.size)!=confirmed) return@runInTransaction
        val observation=GameHistory.replay(game.startFen,claim.sans.joinToString(" "))
        val covered=dao.pendingIssues(game.id).filter { other ->
            if(other.runId!=activeRunId || !RecoveryWindows(db).supported(other)) return@filter false
            val source=dao.frame(activeRunId,RecoveryWindows(db).onsetSequence(other)) ?: return@filter false
            val anchor=GameHistory.sans(other.anchorMoves)
            source.imageTimestampNs in 1..claim.endpoint.timestampNs &&
                anchor==claim.sans.take(anchor.size) &&
                runCatching { GameHistory.replay(game.startFen,other.anchorMoves).fen }.getOrNull()==other.anchorFen
        }
        if(covered.none { it.id==issue.id }) return@runInTransaction
        val tail=dao.firstAfterTimestamp(activeRunId,claim.endpoint.timestampNs)
            ?: dao.lastFrame(activeRunId)?.sequence?.plus(1) ?: return@runInTransaction
        saveHistory(GameHistory.withObservation(game,observation,nowWallMs),
            "RECOVERY_V7_ARCHIVE clip=${claim.clipName} capture=${claim.endpoint.sequence} " +
                "proof=${claim.archiveRunId}:${claim.processed} resolved=${covered.joinToString(",") { it.id }} " +
                "horizon=${proof.horizon} nodes=${proof.nodes}",activeRunId)
        dao.issues(covered.map { it.copy(state="RESOLVED",endedAtMs=nowWallMs) })
        dao.issues(listOf(ProtocolIssueRow("$activeRunId:archive-tail:${claim.endpoint.sequence}",game.id,activeRunId,
            nowWallMs,null,"REVIEW_TAIL",observation.moves,observation.fen,"UNRESOLVED",tail)))
        applied=true
    }
    return applied
}
