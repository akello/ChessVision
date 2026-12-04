package dev.chessvision.app.data

import dev.chessvision.app.session.*

fun reviewMoments(db: GameDatabase, game: SavedGame): List<ReviewMoment> = db.journal().pendingIssues(game.id).map { issue ->
    val sequence=RecoveryWindows(db).startSequence(issue)
    val frame=db.journal().nearestVideo(issue.runId,sequence)
    val video=frame?.videoFile?.takeIf { name -> game.videos.any { it.fileName==name && it.status!=VideoStatus.FAILED } }
    ReviewMoment(issue.toDomain(),video,if(video!=null) frame?.videoOffsetMs else null)
}

/** A human decision is audited distinctly from a model proof, even when SAN is unchanged. */
fun RoomGameRepository.applyManualReview(db: GameDatabase, review: ManualReview, now: Long): Boolean {
    if(!review.acknowledged) return false
    var applied=false
    db.runInTransaction {
        val game=get(review.basis.id) ?: return@runInTransaction
        if(game.status==SessionStatus.ACTIVE || HistoryBasis.of(game)!=review.basis ||
            db.journal().revisionCount(game.id)!=review.revisions) return@runInTransaction
        val issue=db.journal().pendingIssues(game.id).firstOrNull() ?: return@runInTransaction
        if(issue.toDomain()!=review.issue) return@runInTransaction
        val observation=GameHistory.replay(game.startFen,review.moves)
        saveHistory(GameHistory.withObservation(game,observation,now).copy(status=SessionStatus.PAUSED,result="*"),
            "MANUAL_REVIEW_V1 issue=${issue.id}")
        db.journal().issues(listOf(issue.copy(state="RESOLVED_MANUAL",endedAtMs=issue.endedAtMs ?: now)))
        applied=true
    }
    return applied
}
