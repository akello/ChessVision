package dev.chessvision.app.journal

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.session.ResumePositionGate
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point

/** Preparation ends at the FIRST accepted snapshot, never at a later return to the start board.
 * This identifies the beginning of a new protocol; it does not prove that no hidden moves occurred.
 * Callers must additionally verify first run, empty initial history and absence of manual revisions.
 */
object InitialRecordingBoundary {
    const val MAX_FRAMES = 128
    data class Sample(val sequence: Long, val elapsedMs: Long, val wallMs: Long, val imageTimestampNs: Long,
        val kind: String, val anchorFen: String, val anchorMoves: String, val afterMoves: String?,
        val provisional: String?, val selected: MeasuredInput?, val payloadPresent: Boolean, val dropped: Int)
    data class Boundary(val sequence: Long, val wallMs: Long, val witnesses: List<Long>)

    fun find(samples: List<Sample>): Boundary? {
        val start=BayesianMoveTracker.START_FEN
        val gate=ResumePositionGate(GameHistory.replay(start,""))
        var previous: Sample?=null
        val witnesses=mutableListOf<Long>()
        for ((index,s) in samples.withIndex()) {
            if(index>=MAX_FRAMES || s.sequence!=index+1L || s.elapsedMs<0 || s.imageTimestampNs<=0 ||
                s.dropped!=0 || !s.payloadPresent || s.anchorFen!=start || GameHistory.sans(s.anchorMoves).isNotEmpty() ||
                s.elapsedMs-samples.first().elapsedMs !in 0..60000) return null
            previous?.let { if(s.elapsedMs-it.elapsedMs !in 1..3000 || s.imageTimestampNs<=it.imageTimestampNs) return null }
            previous=s
            if(s.kind !in setOf("ALIGNING","NO_OBSERVATION","NO_GEOMETRY","CONSISTENT")) return null
            val p=if(s.kind in setOf("ALIGNING","CONSISTENT")) {
                val input=s.selected ?: return null
                val g=input.geometry
                if(g.size!=12 || g.any { !it.isFinite() } || !input.sigma.isFinite() ||
                    !BoardGeometry.goodFit(BoardFit((0..3).map { Point(g[4+it*2],g[5+it*2]) },input.inliers,input.sigma))) return null
                input.probabilities ?: return null
            } else null
            // The gate only permits the initial placement: there is no saved candidate.
            if(p!=null && !gate.accepts(p)) return null
            if(p==null) witnesses.clear() else witnesses+=s.sequence
            val matched=gate.observe(p,s.elapsedMs)
            if(s.afterMoves!=null) {
                return if(s.kind=="CONSISTENT" && matched && GameHistory.sans(s.afterMoves).isEmpty() && s.provisional==null)
                    Boundary(s.sequence,s.wallMs,witnesses.toList()) else null
            }
            // A missing first accepted snapshot must not shift the boundary forward.
            if(s.kind=="CONSISTENT" || matched || s.provisional!=null) return null
        }
        return null
    }
}

/** Unknown future states remain blocking by default. */
fun blocksProtocol(state: String) = state !in setOf("RESOLVED","RESOLVED_MANUAL","RESOLVED_VIDEO_INFERRED","PRE_START")
