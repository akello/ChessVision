package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.session.GameHistory

/** Camera-only legal hypotheses, without stored tensors or guessed positions. */
internal class ObservedMoveSequence {
    // Only a two-ply endpoint corroborated by distinct inputs on distinct camera
    // images may survive a longer gap. No old image is treated as a fresh vote.
    private val extendedBranchGapMs = 10_000L
    private data class Step(val san: String, val fen: String, var replies: Int = 0, var since: Long = 0,
        var observedAt: Long = 0)
    private data class Branch(val steps: MutableList<Step>, var last: Long,
        var misses: Int = 0, val extended: Boolean = false)
    private val single = LegalObservationMatcher(maxPlies = 1)
    private val matcher = LegalObservationMatcher()
    private var basis = ""
    private var branches = mutableListOf<Branch>()
    private var lastFrame: Long? = null
    var consistentAt: Long? = null; private set

    /** Source time only, never a surviving live hypothesis or a vote. Read BEFORE observe(). */
    fun contextStart(state: BayesianMoveTracker.Snapshot): Long? =
        if (basis == state.moves) branches.flatMap { it.steps }.minOfOrNull { it.observedAt } else null

    fun reset() { basis = ""; branches.clear(); lastFrame = null; consistentAt = null }
    private fun sync(state: BayesianMoveTracker.Snapshot) {
        if (basis != state.moves) { reset(); basis = state.moves }
    }
    private fun fresh(branch: Branch, now: Long) = now - branch.last in
        0..(if (branch.extended) extendedBranchGapMs else ObservationTiming.MAX_FRAME_INTERVAL_MS)
    fun accepts(state: BayesianMoveTracker.Snapshot, p: FloatArray, now: Long): Boolean =
        basis == state.moves && branches.any { fresh(it,now) && matcher.matches(it.steps.lastOrNull()?.fen ?: state.fen,p) }

    fun recoveryKey(state: BayesianMoveTracker.Snapshot, p: FloatArray, now: Long): String? {
        if (basis != state.moves) return null
        // A single-step interpretation must not borrow a two-input vote from another path.
        val keys = branches.filter { fresh(it,now) }.mapNotNull {
            matcher.recoveryKey(it.steps.lastOrNull()?.fen ?: state.fen,p)
        }.distinct()
        return keys.singleOrNull()
    }

    private fun advance(branch: Branch, state: BayesianMoveTracker.Snapshot, p: FloatArray,
        corroborated: Boolean, temporalCorroborated: Boolean, now: Long): Branch? {
        val fen = branch.steps.lastOrNull()?.fen ?: state.fen
        val placement = (if (corroborated) matcher else single).uniquePlacement(fen,p) ?: return null
        val steps = branch.steps.map { it.copy() }.toMutableList()
        val board = Board().apply { loadFromFen(fen) }
        if (LegalObservationMatcher.labels(fen) != placement) {
            val paths = mutableListOf<List<com.github.bhlangonijr.chesslib.move.Move>>()
            for (move in board.legalMoves()) {
                val next = board.clone().apply { check(doMove(move)) }
                if (LegalObservationMatcher.labels(next.fen) == placement) paths += listOf(move)
                if (corroborated) for (reply in next.legalMoves()) {
                    val replied = next.clone().apply { check(doMove(reply)) }
                    if (LegalObservationMatcher.labels(replied.fen) == placement) paths += listOf(move,reply)
                }
            }
            if (paths.size != 1 || steps.size + paths.single().size > 6) return null
            for (move in paths.single()) {
                val san = MoveList(board.fen).apply { add(move) }.toSanArray().single()
                check(board.doMove(move)); steps += Step(san,board.fen,observedAt=now)
            }
        }
        // The latest direct observation of this endpoint suffices as its source.
        // Earlier distinct steps keep their own sources until actually committed.
        steps.lastOrNull()?.observedAt = now
        return Branch(steps,branch.last,extended=branch.extended || temporalCorroborated)
    }

    /** Returns only a repeatedly witnessed common prefix of all still-fresh histories. */
    fun observe(state: BayesianMoveTracker.Snapshot, p: FloatArray?, now: Long,
        corroborated: Boolean = false, temporalCorroborated: Boolean = false): List<String> {
        sync(state); consistentAt = null
        if (lastFrame?.let { now < it } == true) { reset(); basis = state.moves }
        branches.removeAll { !fresh(it,now) }
        if (lastFrame == now) return emptyList()
        lastFrame = now
        if (p == null) return emptyList()
        val candidates = mutableListOf<Branch>()
        val unmatched = mutableListOf<Branch>()
        for (branch in branches) {
            val advanced = advance(branch,state,p,corroborated,temporalCorroborated,now)
            if (advanced != null) {
                candidates += advanced
                // The first image of a new move may itself be wrong. Keep the actually
                // observed parent for its remaining freshness window so the next frame
                // can support another legal reply; never refresh that parent artificially.
                if (advanced.steps.size > branch.steps.size) unmatched += branch
            }
            else {
                // One contradictory model crop cannot erase a jointly witnessed
                // temporal branch. Two contradictions revoke its votes.
                branch.misses++
                if (!branch.extended || branch.misses >= 2) branch.steps.forEach { it.replies = 0 }
                unmatched += branch
            }
        }
        // Keep a new root-reachable alternative rather than erasing an observed continuation
        // because of one plausible-looking bad frame. Neither may win by beam ranking.
        advance(Branch(mutableListOf(),Long.MIN_VALUE),state,p,corroborated,temporalCorroborated,now)?.let(candidates::add)
        val matched = candidates.groupBy { it.steps.map(Step::san) }.values.map { same ->
            // Identical full histories share ONE vote per frame; no merging by final FEN.
            same.maxBy { it.last }.also { branch ->
                branch.last = now
                for (step in branch.steps.dropLast(1)) {
                    if (step.replies == 0) step.since = now
                    step.replies++
                }
            }
        }
        val matchedHistories = matched.map { it.steps.map(Step::san) }.toSet()
        branches = (matched + unmatched.filter { it.steps.map(Step::san) !in matchedHistories }
            .distinctBy { it.steps.map(Step::san) }).toMutableList()
        if (branches.size > 8) { reset(); basis = state.moves; return emptyList() }
        if (matched.isEmpty()) return emptyList()
        consistentAt = now
        val common = matched.maxBy { it.steps.size }.steps.takeWhileIndexed { index,step ->
            // An observed parent is an unfinished prefix, not evidence that no reply
            // happened. A competing ACTUAL step at this depth must agree, however.
            branches.all { index >= it.steps.size || it.steps[index].san == step.san }
        }
        val confirmed = common.takeWhileIndexed { index,_ ->
            matched.any { index < it.steps.lastIndex && it.steps[index].replies >= 3 && now - it.steps[index].since >= 500 }
        }
        return confirmed.map(Step::san)
    }

    fun committed(before: BayesianMoveTracker.Snapshot, after: BayesianMoveTracker.Snapshot, count: Int) {
        val prefix = GameHistory.sans(after.moves).drop(GameHistory.sans(before.moves).size)
        check(prefix.size == count && branches.all {
            it.steps.take(count).map(Step::san) == prefix.take(it.steps.size)
        })
        branches.removeAll { it.steps.size < count }
        branches.forEach { it.steps.subList(0,count).clear() }
        basis = after.moves
    }
    private inline fun <T> List<T>.takeWhileIndexed(predicate: (Int,T)->Boolean): List<T> =
        take(indices.firstOrNull { !predicate(it,this[it]) } ?: size)
}
