package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.move.Move
import com.github.bhlangonijr.chesslib.move.MoveList
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Single-history kernel port of ChessCamRecorder v0.4.2 src/vision/bayesianTracker.ts.
 * MIT, Copyright (c) 2026 ChessCam. Chesslib generates legal moves and SAN.
 * A move remains provisional until a legal reply confirms it, as in upstream.
 * BeamMoveTracker keeps alternative kernels to revisit confirmed moves.
 */
class BayesianMoveTracker(startFen: String = START_FEN, private val requireOccupancyEvidence: Boolean = false) {
    data class Snapshot(val fen: String, val moves: String, val provisionalSan: String?)
    data class Observation(val confirmedSan: String?)
    private data class First(val move: Move, val san: String, val uci: String, val group: Int)
    private data class Hypothesis(val first: Int, val parent: Int, val second: Move?, val labels: IntArray)

    companion object {
        const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        private const val REFERENCE_INTERVAL = 250.0
        private const val MAX_INTERVAL = 1000.0
        // Wall-clock support continuity, separate from the upstream probability time-step cap.
        private const val MAX_OBSERVATION_INTERVAL_MS = ObservationTiming.MAX_FRAME_INTERVAL_MS
        private const val MOVE_CHANCE = 0.01
        private const val TEMPERATURE = 3.0
        private const val FLOOR = 0.05
        private const val EVIDENCE_WEIGHT = 2.5
        private const val THRESHOLD = 0.95
        private const val FLIP_CHANCE = 0.05
        private const val CLASSES = ".PNBRQKpnbrqk"

        private fun labels(fen: String): IntArray {
            val result = IntArray(64)
            var index = 0
            for (symbol in fen.substringBefore(' ')) {
                when {
                    symbol == '/' -> Unit
                    symbol in '1'..'8' -> repeat(symbol.digitToInt()) { result[index++] = 0 }
                    else -> result[index++] = CLASSES.indexOf(symbol).also { require(it >= 0) }
                }
            }
            require(index == 64)
            return result
        }

        private fun logSumExp(a: Double, b: Double): Double {
            val top = max(a, b)
            return if (top == Double.NEGATIVE_INFINITY) top else top + ln(exp(a - top) + exp(b - top))
        }
    }

    private val initialFen = startFen
    private val board = Board().apply { loadFromFen(startFen) }
    private val committed = mutableListOf<Move>()
    private var provisional: String? = null
    private var firsts = emptyList<First>()
    private var hypotheses = emptyList<Hypothesis>()
    private var root = IntArray(64)
    private var replyCounts = IntArray(0)
    private var groupCount = 0
    private var belief = DoubleArray(0)
    private var next = DoubleArray(0)
    private var none = 1.0
    private var lastTime: Long? = null
    private var supportedSince = LongArray(0)
    private var supportedFrames = IntArray(0)
    private val legalObservations = LegalObservationMatcher()
    var frameLogLikelihood: Double = 0.0
        private set

    init { rebuild() }

    /** Independent posterior for one alternative game history. */
    fun fork(): BayesianMoveTracker = BayesianMoveTracker(initialFen, requireOccupancyEvidence).also { copy ->
        copy.board.loadFromFen(board.fen)
        copy.committed.addAll(committed)
        copy.provisional = provisional
        copy.firsts = firsts
        copy.hypotheses = hypotheses
        copy.root = root
        copy.replyCounts = replyCounts
        copy.groupCount = groupCount
        copy.belief = belief.copyOf()
        copy.next = DoubleArray(next.size)
        copy.none = none
        copy.lastTime = lastTime
        copy.supportedSince = supportedSince.copyOf()
        copy.supportedFrames = supportedFrames.copyOf()
        copy.frameLogLikelihood = frameLogLikelihood
    }

    /** Drop all hypotheses through a played SAN and renormalize the rest. */
    fun exclude(san: String): Double {
        var dropped = 0.0
        for (i in hypotheses.indices) if (firsts[hypotheses[i].first].san == san) {
            dropped += belief[i]
            belief[i] = 0.0
        }
        val kept = 1 - dropped
        if (kept > 0) {
            none /= kept
            for (i in belief.indices) belief[i] /= kept
        }
        provisional = null
        return dropped
    }

    fun playConfirmed(san: String) {
        val index = firsts.indexOfFirst { it.san == san }
        require(index >= 0) { "Illegal tracked move: $san" }
        commit(index)
    }

    fun snapshot(): Snapshot {
        val moves = if (committed.isEmpty()) "" else MoveList(initialFen).apply { addAll(committed) }
            .toSanWithMoveNumbers()
        return Snapshot(board.fen, moves, provisional)
    }

    /** User edits become authoritative. Parse and validate before replacing any current state. */
    fun replaceMoves(sanText: String): Snapshot {
        val parsed = if (sanText.isBlank()) emptyList() else MoveList(initialFen).apply {
            loadFromSan(sanText.trim())
            val entered = sanText.replace(Regex("\\d+\\.(\\.\\.)?"), " ").trim()
                .split(Regex("\\s+")).filter { it.isNotEmpty() }
            require(toSanArray().toList() == entered) { "Check the SAN move list" }
        }.toList()
        val checked = Board().apply { loadFromFen(initialFen) }
        for (move in parsed) require(checked.doMove(move)) { "Illegal move: $move" }
        board.loadFromFen(initialFen)
        committed.clear()
        for (move in parsed) {
            check(board.doMove(move))
            committed += move
        }
        provisional = null
        lastTime = null
        rebuild()
        return snapshot()
    }

    fun update(classes: FloatArray, nowMs: Long): Snapshot {
        observe(classes, nowMs).confirmedSan?.let(::playConfirmed)
        return snapshot()
    }

    /** Update the posterior without changing the board; caller may split on a confirmed move. */
    fun observe(classes: FloatArray, nowMs: Long): Observation {
        require(classes.size == 64 * 13)
        if (classes.any { !it.isFinite() }) {
            frameLogLikelihood = 0.0
            return Observation(null)
        }
        val previousTime = lastTime
        val interval = previousTime?.let { min(max((nowMs - it).toDouble(), 0.0), MAX_INTERVAL) } ?: REFERENCE_INTERVAL
        lastTime = nowMs
        val steps = interval / REFERENCE_INTERVAL
        val moveChance = if (steps == 1.0) MOVE_CHANCE else 1 - (1 - MOVE_CHANCE).pow(steps)
        val evidenceWeight = EVIDENCE_WEIGHT * steps
        val oldNone = none
        // A capture followed by recapture has no visible intermediate occupancy. Without a
        // direct two-ply entry its parent can be gated out forever. Reopen only the uniquely
        // observed whole-board placement with an unambiguous first move, using existing hypotheses.
        val observedPlacement = if (requireOccupancyEvidence) legalObservations.uniqueColorPlacement(board.fen,classes) else null
        val observedLabels = observedPlacement?.let(::labels)
        val matchingReplies = if (observedLabels == null) emptyList() else hypotheses.indices.filter {
            hypotheses[it].parent >= 0 && hypotheses[it].labels.contentEquals(observedLabels)
        }
        val replyEntries = if (matchingReplies.map { hypotheses[it].first }.distinct().size == 1)
            matchingReplies.toSet() else emptySet()
        val replyEntryChance = if (replyEntries.isEmpty()) 0.0 else moveChance * moveChance
        for (i in hypotheses.indices) {
            val h = hypotheses[i]
            next[i] = if (h.parent < 0) {
                val onward = if (replyCounts[i] > 0) moveChance else 0.0
                belief[i] * (1 - onward) + oldNone * moveChance / firsts.size
            } else {
                belief[i] + belief[h.parent] * moveChance / replyCounts[h.parent]
            }
        }
        var newNone = oldNone * (1 - moveChance)
        if (replyEntryChance > 0) {
            // Reserve a small prior for recovery even when the old 'none' posterior underflowed
            // to zero. This is a normalized mixture, not a forced decision or synthetic image.
            newNone *= 1 - replyEntryChance
            for (i in next.indices) next[i] = next[i] * (1 - replyEntryChance) +
                if (i in replyEntries) replyEntryChance / replyEntries.size else 0.0
        }

        val logs = DoubleArray(64 * 13)
        for (square in 0 until 64) {
            if (requireOccupancyEvidence) {
                // Known-history Android tracking marginalizes type: compare measured empty/
                // white/black likelihoods. Piece identities still come from legal moves.
                val offset = square * 13
                val groups = doubleArrayOf(max(0.0, classes[offset].toDouble()),
                    (1..6).sumOf { max(0.0, classes[offset + it].toDouble()) },
                    (7..12).sumOf { max(0.0, classes[offset + it].toDouble()) })
                val softened = groups.map { max(it, 1e-30).pow(1 / TEMPERATURE) }
                val total = softened.sum()
                for (label in 0 until 13) {
                    val group = when (label) { 0 -> 0; in 1..6 -> 1; else -> 2 }
                    logs[offset + label] = ln((1 - FLOOR) * softened[group] / total + FLOOR / 3)
                }
                continue
            }
            var total = 0.0
            for (label in 0 until 13) {
                val value = max(classes[square * 13 + label].toDouble(), 1e-30).pow(1 / TEMPERATURE)
                logs[square * 13 + label] = value
                total += value
            }
            for (label in 0 until 13) {
                logs[square * 13 + label] = ln(
                    (1 - FLOOR) * logs[square * 13 + label] / total + FLOOR / 13
                )
            }
        }
        var upright = 0.0
        var turned = 0.0
        for (square in 0 until 64) {
            upright += logs[square * 13 + root[square]]
            turned += logs[(63 - square) * 13 + root[square]]
        }
        val uprightPrior = ln(1 - FLIP_CHANCE)
        val turnedPrior = ln(FLIP_CHANCE)
        val unchanged = logSumExp(uprightPrior + upright, turnedPrior + turned)
        frameLogLikelihood = evidenceWeight * unchanged
        if (hypotheses.isEmpty()) return Observation(null)
        val evidence = DoubleArray(hypotheses.size)
        // Optional Android gate: a strong reply must not justify an unobserved first move.
        // Check the final placement of each legal one/two-ply hypothesis, including captures
        // on a square changed by the first move. Require the observed color for occupied
        // destinations too. Raw upstream replay keeps this disabled.
        val turnedInput = turned > upright
        val observedGroups = Array(64) { square ->
            val offset = (if (turnedInput) 63 - square else square) * 13
            val total = (0 until 13).sumOf { max(0.0, classes[offset + it].toDouble()) }
            doubleArrayOf(
                classes[offset].toDouble(),
                (1..6).sumOf { max(0.0, classes[offset + it].toDouble()) },
                (7..12).sumOf { max(0.0, classes[offset + it].toDouble()) }
            ).map { if (total > 0) it / total else Double.NaN }.toDoubleArray()
        }
        var top = 0.0
        for (i in hypotheses.indices) {
            val h = hypotheses[i]
            if (requireOccupancyEvidence) {
                val supported = promotionSupported(firsts[h.first].move,h.labels,classes,turnedInput) &&
                    (h.second?.let { promotionSupported(it,h.labels,classes,turnedInput) } != false) && root.indices.all { square ->
                    if (h.labels[square] == root[square]) true
                    // Occupancy alone cannot justify a black move onto an observed white piece.
                    // Sum types within the expected color; never rewrite the model labels.
                    else observedGroups[square][when (h.labels[square]) {
                        0 -> 0
                        in 1..6 -> 1
                        else -> 2
                    }] > 0.5
                }
                if (!supported) {
                    next[i] = 0.0
                    supportedFrames[i] = 0
                    continue
                }
                if (supportedFrames[i] == 0 || previousTime == null || nowMs < previousTime || nowMs - previousTime > MAX_OBSERVATION_INTERVAL_MS) {
                    supportedSince[i] = nowMs
                    supportedFrames[i] = 0
                }
                if (previousTime == null || nowMs != previousTime) supportedFrames[i]++
            }
            var sum = 0.0
            var turnedSum = 0.0
            for (square in 0 until 64) {
                val label = h.labels[square]
                if (label == root[square]) continue
                sum += logs[square * 13 + label] - logs[square * 13 + root[square]]
                turnedSum += logs[(63 - square) * 13 + label] - logs[(63 - square) * 13 + root[square]]
            }
            val adjusted = logSumExp(uprightPrior + upright + sum, turnedPrior + turned + turnedSum) - unchanged
            evidence[i] = evidenceWeight * adjusted
            if (evidence[i] > top) top = evidence[i]
        }
        var normalizer = newNone * exp(-top)
        for (i in hypotheses.indices) {
            next[i] *= exp(evidence[i] - top)
            normalizer += next[i]
        }
        if (!normalizer.isFinite() || normalizer == 0.0) {
            if (requireOccupancyEvidence) {
                provisional = null
                rebuild()
                frameLogLikelihood = 0.0
            }
            return Observation(null)
        }
        frameLogLikelihood += top + ln(normalizer)
        newNone = newNone * exp(-top) / normalizer
        for (i in next.indices) next[i] /= normalizer
        none = newNone
        val previous = belief
        belief = next
        next = previous

        val shares = DoubleArray(firsts.size)
        val groupShares = DoubleArray(groupCount)
        val replied = DoubleArray(groupCount)
        for (i in hypotheses.indices) {
            val first = hypotheses[i].first
            val group = firsts[first].group
            shares[first] += belief[i]
            groupShares[group] += belief[i]
            if (hypotheses[i].parent >= 0 && (!requireOccupancyEvidence ||
                    (supportedFrames[i] >= 3 && nowMs - supportedSince[i] >= 500))) replied[group] += belief[i]
        }
        val bestReplyGroup = replied.indices.maxByOrNull { replied[it] } ?: return Observation(null)
        if (replied[bestReplyGroup] > THRESHOLD) {
            val chosen = firsts.indices.filter { firsts[it].group == bestReplyGroup }.maxBy { shares[it] }
            provisional = null
            return Observation(firsts[chosen].san)
        }
        val bestGroup = groupShares.indices.maxByOrNull { groupShares[it] } ?: return Observation(null)
        if (groupShares[bestGroup] > THRESHOLD) {
            val chosen = firsts.indices.filter { firsts[it].group == bestGroup }.maxBy { shares[it] }
            val single = singleIndex(chosen)
            if (replyCounts[single] == 0 && (!requireOccupancyEvidence ||
                    (supportedFrames[single] >= 3 && nowMs - supportedSince[single] >= 500))) return Observation(firsts[chosen].san)
            provisional = firsts[chosen].san
        } else provisional = null
        return Observation(null)
    }

    private fun singleIndex(first: Int): Int = hypotheses.indexOfFirst { it.first == first && it.parent < 0 }

    private fun promotionSupported(move: Move, placement: IntArray, classes: FloatArray, turned: Boolean): Boolean {
        if (move.promotion == Piece.NONE) return true
        val square = (7 - move.to.ordinal / 8) * 8 + move.to.ordinal % 8
        val label = CLASSES.indexOf(move.promotion.fenSymbol.single())
        // Color cannot identify a promoted piece. If it was already captured, abstain too.
        if (placement[square] != label) return false
        val offset = (if (turned) 63-square else square) * 13
        val total = (0 until 13).sumOf { max(0.0,classes[offset+it].toDouble()) }
        return total > 0 && classes[offset+label] / total > 0.5
    }

    private fun commit(firstIndex: Int) {
        val played = firsts[firstIndex]
        val oldHypotheses = hypotheses
        val oldBelief = belief
        val oldFirsts = firsts
        check(board.doMove(played.move))
        committed += played.move
        provisional = null
        rebuild()
        val singles = firsts.indices.associate { firsts[it].uci to singleIndex(it) }
        var carriedNone = 0.0
        for (i in oldHypotheses.indices) {
            val h = oldHypotheses[i]
            if (oldFirsts[h.first].uci != played.uci) continue
            if (h.parent < 0) carriedNone += oldBelief[i]
            else singles[h.second.toString()]?.let { belief[it] += oldBelief[i] }
        }
        val total = carriedNone + belief.sum()
        if (total > 0) {
            none = carriedNone / total
            for (i in belief.indices) belief[i] /= total
        }
    }

    private fun rebuild() {
        root = labels(board.fen)
        val builtFirsts = mutableListOf<First>()
        val builtHypotheses = mutableListOf<Hypothesis>()
        val groups = mutableMapOf<String, Int>()
        for (move in board.legalMoves()) {
            val uci = move.toString()
            val group = groups.getOrPut(uci.take(4)) { groups.size }
            val san = MoveList(board.fen).apply { add(move) }.toSanArray().single()
            val afterFirst = board.clone().apply { check(doMove(move)) }
            val firstIndex = builtFirsts.size
            val parent = builtHypotheses.size
            builtFirsts += First(move, san, uci, group)
            builtHypotheses += Hypothesis(firstIndex, -1, null, labels(afterFirst.fen))
            for (reply in afterFirst.legalMoves()) {
                val afterReply = afterFirst.clone().apply { check(doMove(reply)) }
                builtHypotheses += Hypothesis(firstIndex, parent, reply, labels(afterReply.fen))
            }
        }
        firsts = builtFirsts
        hypotheses = builtHypotheses
        groupCount = groups.size
        replyCounts = IntArray(hypotheses.size)
        for (h in hypotheses) if (h.parent >= 0) replyCounts[h.parent]++
        belief = DoubleArray(hypotheses.size)
        next = DoubleArray(hypotheses.size)
        supportedSince = LongArray(hypotheses.size)
        supportedFrames = IntArray(hypotheses.size)
        none = 1.0
    }
}
