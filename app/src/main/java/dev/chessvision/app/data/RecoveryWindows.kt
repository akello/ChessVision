package dev.chessvision.app.data

/** Order comes from durable insertion order, never wall clocks from different boots. */
class RecoveryWindows(private val db: GameDatabase) {
    private val dao get()=db.journal()
    fun eligible(issue: ProtocolIssueRow, activeRunId: String): List<JournalRunRow>? {
        if (!supported(issue)) return null
        if (dao.pendingIssues(issue.gameId).firstOrNull()?.id != issue.id) return null
        val runs=dao.runs(issue.gameId)
        val first=runs.indexOfFirst { it.id==issue.runId }
        val last=runs.indexOfFirst { it.id==activeRunId }
        if (first<0 || last<first || last-first>=4 || last!=runs.lastIndex) return null
        val window=runs.subList(first,last+1)
        if (window.last().endedWallMs!=null || window.dropLast(1).any { it.endedWallMs==null }) return null
        val revisions=dao.revisions(issue.gameId)
        val boundary=window.first().revisionAtStart
        if (boundary>revisions.size) return null
        // Schema-2 runs have no boundary: conservatively examine every manual decision.
        if (revisions.drop(boundary.coerceAtLeast(0).toInt()).any {
                it.origin in setOf("MANUAL_REPLACE","MANUAL_EDIT","FINISH") }) return null
        return window
    }
    fun supported(issue: ProtocolIssueRow) = issue.reason in setOf("NO_GEOMETRY","NO_OBSERVATION","CONFLICT","UNALIGNED","FRAME_GAP","PROCESS_INTERRUPTED","CAPTURE_PAUSED")
    fun startSequence(issue: ProtocolIssueRow): Long = issue.startSequence ?: when {
        issue.reason in setOf("PROCESS_INTERRUPTED","CAPTURE_PAUSED") -> dao.lastFrame(issue.runId)?.sequence ?: 1
        else -> issue.id.substringAfterLast(':').toLongOrNull()?.let { if(issue.reason=="FRAME_GAP") (it-1).coerceAtLeast(1) else it } ?: 1
    }
    /** Read on the recovery worker, with fixed endpoints and bounded pages, never a tail sample. */
    fun load(issue: ProtocolIssueRow, activeRunId: String): Sequence<JournalFrameRow>? {
        val runs=eligible(issue,activeRunId) ?: return null
        val endpoints=runs.map { dao.lastFrame(it.id)?.sequence }
        if (endpoints.last()==null) return null
        val start=startSequence(issue)
        return sequence {
            for ((index,run) in runs.withIndex()) {
                val through=endpoints[index] ?: continue
                var since=if(index==0) start else 1L
                while (since<=through) {
                    val page=dao.recoveryPage(run.id,since,through)
                    if (page.isEmpty()) break
                    yieldAll(page)
                    if (page.last().sequence==through) break
                    since=page.last().sequence+1
                }
            }
        }
    }
}
