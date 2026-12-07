package dev.chessvision.app.video

import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.GameHistory

/** Historical PTS clock only. A proof advances an overlapping window, never a live tracker.
 * The final three plies remain in the next proof, so the final candidate is not promoted
 * by stopping playback. Every dropped prefix has an exhaustive six-ply proof. */
class VideoHistory(private val startFen: String, private val maxPlies: Int = 6,
    private val maxNodes: Int = 300_000, private val maxMillis: Long = 1200,
    private val minStableMs:Long = 600,
    private val onProof: (List<String>,RecoveryResult)->Unit = { _,_ -> }) {
    companion object { const val POSTGAME_STABLE_MS=1500L }
    private val window=mutableListOf<RecoveryFrame>()
    private val cache=HistoryRecovery.InputCache()
    private var prefix=emptyList<String>()
    var sans=emptyList<String>(); private set
    var status="WAITING_FOR_EVIDENCE"; private set
    var provedThrough=-1L; private set
    var anchorFen=startFen; private set
    private var lastAttempt=-1000L
    private var lastKey: String?=null
    private var stopped=false
    /** Resume a historical window after an already stored proof. No old frame
     * is emitted to the live tracker and no proof is inferred from a checkpoint. */
    fun restore(prefixSans:List<String>,provedSans:List<String>,provedSequence:Long,frames:List<RecoveryFrame>) {
        require(window.isEmpty() && prefix.isEmpty() && sans.isEmpty())
        require(provedSans.take(prefixSans.size)==prefixSans && frames.isNotEmpty())
        require(frames.zipWithNext().all { (a,b)->a.runId==b.runId && b.sequence==a.sequence+1 &&
            b.imageTimestampNs>a.imageTimestampNs })
        require(provedSequence<=frames.last().sequence)
        prefix=prefixSans.toList();sans=provedSans.toList();provedThrough=provedSequence
        anchorFen=GameHistory.replay(startFen,prefix.joinToString(" ")).fen
        window.addAll(frames)
        status="RESTORED_CHECKPOINT"
    }
    fun accept(frame: RecoveryFrame) {
        require(window.lastOrNull()?.let { frame.runId==it.runId && frame.sequence==it.sequence+1 && frame.imageTimestampNs>it.imageTimestampNs } != false)
        window+=frame
        evaluate(frame,false)
    }
    fun finish() { window.lastOrNull()?.let { evaluate(it,true) } }
    private fun evaluate(frame: RecoveryFrame, force: Boolean) {
        if(stopped) return
        if(window.size>100_000) { stopped=true;status="WINDOW_LIMIT";return }
        val key=HistoryRecovery().endpointKey(frame) ?: return
        if(!force && frame.elapsedMs-lastAttempt<500) return
        if(!force && key==lastKey && status in setOf("BUDGET_EXHAUSTED","AMBIGUOUS","NO_PATH") && frame.elapsedMs-lastAttempt<5000) return
        // Do not spend a complete search proving zero moves while waiting for the game.
        val labels=HistoryRecovery.labels(startFen)
        val initial=labels.map { when { it=='.' -> '.';it.isUpperCase() -> 'W';else -> 'b' } }.joinToString("")
        if(sans.isEmpty() && key==minOf(initial,initial.reversed()) && lastKey==null) return
        lastKey=key;lastAttempt=frame.elapsedMs
        // Closed video and archived stills have dense samples. Require a longer
        // stable interval before promoting a color map to a historical checkpoint.
        // Keep every raw frame for later audit; the live tracker retains its policy.
        val proof=HistoryRecovery(maxPlies=maxPlies,maxNodes=maxNodes,maxMillis=maxMillis,
            inputCache=cache,minStableMs=minStableMs).recover(anchorFen,window)
        status=proof.status
        if(proof.status!="UNIQUE") return
        val proposed=prefix+proof.sans
        if(proposed.take(sans.size)!=sans) { stopped=true;status="PROOF_CONFLICT";return }
        sans=proposed;provedThrough=frame.sequence;onProof(sans,proof)
        val shift=proof.anchors.filter { it.depth in 1..(proof.sans.size-3) && it.first.runId==frame.runId }
            .maxByOrNull { it.depth } ?: return
        prefix=prefix+proof.sans.take(shift.depth)
        anchorFen=GameHistory.replay(startFen,prefix.joinToString(" ")).fen
        window.removeAll { it.sequence<shift.first.sequence }
    }
}
