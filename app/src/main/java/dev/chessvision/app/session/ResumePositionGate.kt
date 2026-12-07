package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.game.LegalObservationMatcher
import dev.chessvision.app.game.ObservationTiming

/** Three fresh full-board observations before any tracker update after resume.
 * The saved candidate may explain the physical board, but is never injected into history.
 */
class ResumePositionGate(private val saved: BayesianMoveTracker.Snapshot, private val allowLegalContinuation: Boolean = false) {
    companion object {
        /** An active game can advance while the proof is written. Still requires
         * three NEW matching full-board frames; this never commits a continuation. */
        fun afterRecovery(saved: BayesianMoveTracker.Snapshot) = ResumePositionGate(saved,allowLegalContinuation=true)
    }
    private val matcher = LegalObservationMatcher()
    private val permitted = buildSet {
        add(labels(saved.fen))
        saved.provisionalSan?.let { add(labels(GameHistory.replay(saved.fen, it).fen)) }
    }
    private var since = 0L
    private var last: Long? = null
    private var count = 0
    private var target: String? = null
    @Volatile var matched = false
        private set
    fun observe(probabilities: FloatArray?, nowMs: Long): Boolean {
        if (matched) return true
        val value = probabilities?.let { matcher.uniquePlacement(saved.fen,it) }?.takeIf { allowLegalContinuation || it in permitted }
        if (value == null) { count=0; target=null; last=null; return false }
        if (value != target || last == null || nowMs < last!! || nowMs-last!! > ObservationTiming.MAX_FRAME_INTERVAL_MS) {
            count=0; since=nowMs; target=value
        }
        if (last != nowMs) count++
        last=nowMs
        matched=count>=3 && nowMs-since>=500
        return matched
    }
    fun accepts(p: FloatArray) = matcher.uniquePlacement(saved.fen,p)?.let { allowLegalContinuation || it in permitted } == true
    private fun labels(fen: String) = buildString {
        for(c in fen.substringBefore(' ')) when { c=='/' -> Unit; c.isDigit() -> repeat(c.digitToInt()){append('.')}; else -> append(c) }
    }
}
