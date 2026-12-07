package dev.chessvision.app.game

import kotlin.math.ln

/**
 * Port of ChessCamRecorder v0.4.2 src/vision/beamTracker.ts.
 * MIT, Copyright (c) 2026 ChessCam. Keeps alternative histories so a confirmed
 * camera move can be revised while evidence is still arriving.
 */
class BeamMoveTracker(
    private val width: Int = 4,
    private val margin: Double = 37.5,
    private val horizonMs: Long = 10_000,
    private val requireOccupancyEvidence: Boolean = false,
    private val startFen: String = BayesianMoveTracker.START_FEN,
) {
    private data class History(
        val tracker: BayesianMoveTracker,
        var score: Double,
        var sans: List<String>,
        var times: List<Long>,
    )

    private var histories = mutableListOf(History(BayesianMoveTracker(startFen, requireOccupancyEvidence = requireOccupancyEvidence), 0.0, emptyList(), emptyList()))
    private var lastShown = histories[0].tracker.snapshot()
    private val observedSequence = ObservedMoveSequence()

    fun acceptsObservedContinuation(p: FloatArray, now: Long): Boolean = requireOccupancyEvidence &&
        observedSequence.accepts(snapshot(), p, now)

    fun observedContinuationRecoveryKey(p: FloatArray, now: Long): String? =
        if (requireOccupancyEvidence) observedSequence.recoveryKey(snapshot(),p,now) else null

    fun sequenceConsistent(now: Long): Boolean = requireOccupancyEvidence && observedSequence.consistentAt == now

    fun observedContextStart(): Long? = if(requireOccupancyEvidence) observedSequence.contextStart(snapshot()) else null

    internal fun observeSequence(p: FloatArray?, now: Long, corroborated: Boolean,
        temporalCorroborated: Boolean = false) {
        if (!requireOccupancyEvidence) return
        val before = snapshot()
        val prefix = observedSequence.observe(before, p, now, corroborated, temporalCorroborated)
        if (prefix.isEmpty()) return
        val text = (dev.chessvision.app.session.GameHistory.sans(before.moves) + prefix).joinToString(" ")
        val after = replaceMovesInternal(text)
        observedSequence.committed(before, after, prefix.size)
    }

    fun snapshot(): BayesianMoveTracker.Snapshot = lastShown

    /** Explicit edits are final; the camera starts a new set of alternatives from them. */
    fun replaceMoves(sanText: String): BayesianMoveTracker.Snapshot {
        observedSequence.reset()
        return replaceMovesInternal(sanText)
    }

    private fun replaceMovesInternal(sanText: String): BayesianMoveTracker.Snapshot {
        val tracker = BayesianMoveTracker(startFen, requireOccupancyEvidence = requireOccupancyEvidence)
        val corrected = tracker.replaceMoves(sanText)
        histories = mutableListOf(History(tracker, 0.0, emptyList(), emptyList()))
        lastShown = corrected
        return corrected
    }

    fun update(classes: FloatArray, nowMs: Long): BayesianMoveTracker.Snapshot {
        val next = mutableListOf<History>()
        for (history in histories) {
            val decision = history.tracker.observe(classes, nowMs)
            history.score += history.tracker.frameLogLikelihood
            val san = decision.confirmedSan
            if (san == null) {
                next += history
                continue
            }
            val played = history.tracker.fork()
            val share = history.tracker.exclude(san)
            if (share > 0.0) {
                played.playConfirmed(san)
                next += History(played, history.score + ln(share), history.sans + san, history.times + nowMs)
            }
            if (share < 1.0) {
                history.score += ln(1.0 - share)
                next += history
            }
        }
        histories = prune(next, nowMs)
        lastShown = histories.first().tracker.snapshot()
        return lastShown
    }

    private fun prune(next: List<History>, nowMs: Long): MutableList<History> {
        val sorted = next.sortedByDescending { it.score }
        val best = sorted.first()
        val topScore = best.score
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<History>()
        for (history in sorted) {
            val fenKey = history.tracker.snapshot().fen.split(' ').take(4).joinToString(" ")
            if (fenKey in seen) continue
            if (history.score < topScore - margin * 2.5) continue
            if (parted(history, best) < nowMs - horizonMs) continue
            seen += fenKey
            kept += history
            if (kept.size == width) break
        }
        for (history in kept) history.score -= topScore
        var shared = 0
        while (kept.all { shared < it.sans.size && it.sans[shared] == kept[0].sans[shared] }) shared++
        if (shared > 0) for (history in kept) {
            history.sans = history.sans.drop(shared)
            history.times = history.times.drop(shared)
        }
        return kept
    }

    private fun parted(a: History, b: History): Long {
        var index = 0
        while (index < a.sans.size && index < b.sans.size && a.sans[index] == b.sans[index]) index++
        return minOf(a.times.getOrNull(index) ?: Long.MAX_VALUE, b.times.getOrNull(index) ?: Long.MAX_VALUE)
    }
}
