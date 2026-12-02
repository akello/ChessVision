package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board

/** Checks full-board observations against Chesslib's zero/one/two-ply reachable positions.
 * This selects a fresh camera observation only; it never creates probabilities or plays moves.
 * Like BayesianMoveTracker, the horizon is a move and its legal reply.
 */
class LegalObservationMatcher {
    private var cachedFen: String? = null
    private var singlePlyPlacements = emptySet<String>()
    private var groupedPlacements = emptyMap<String, Set<String>>()

    fun matches(fen: String, probabilities: FloatArray): Boolean = uniquePlacement(fen, probabilities) != null

    /** Non-null only for an observation requiring a previously unseen move AND reply.
     * The camera policy requires two independently inferred inputs of the same fresh frame.
     */
    fun recoveryKey(fen: String, probabilities: FloatArray): String? =
        uniquePlacement(fen, probabilities)?.takeUnless { it in singlePlyPlacements }

    fun uniquePlacement(fen: String, probabilities: FloatArray): String? {
        if (probabilities.size != 832 || probabilities.any { !it.isFinite() || it < 0 }) return null
        val symbols = ".PNBRQKpnbrqk"
        val observedGroups = CharArray(64)
        val totals = DoubleArray(64)
        for (square in 0 until 64) {
            val offset = square * 13
            val total = (0 until 13).sumOf { probabilities[offset + it].toDouble() }
            if (total <= 0) return null
            totals[square] = total
            val groups = doubleArrayOf(probabilities[offset].toDouble(),
                (1..6).sumOf { probabilities[offset+it].toDouble() },
                (7..12).sumOf { probabilities[offset+it].toDouble() })
            val group = groups.indices.maxBy { groups[it] }
            if (groups[group] / total <= 0.5) return null
            observedGroups[square] = ".Wb"[group]
        }
        if (cachedFen != fen) {
            val board = Board().apply { loadFromFen(fen) }
            val singles = mutableSetOf(labels(board.fen))
            val reachable = singles.toMutableSet()
            for (move in board.legalMoves()) {
                val first = board.clone().apply { check(doMove(move)) }
                singles += labels(first.fen)
                reachable += labels(first.fen)
                for (reply in first.legalMoves()) {
                    val second = first.clone().apply { check(doMove(reply)) }
                    reachable += labels(second.fen)
                }
            }
            singlePlyPlacements = singles
            groupedPlacements = reachable.groupBy(::groups).mapValues { it.value.toSet() }
            cachedFen = fen
        }
        val grouped = String(observedGroups)
        // Pair the legal placement with its orientation in the measured tensor.
        val candidates = groupedPlacements[grouped].orEmpty().map { it to it } +
            groupedPlacements[grouped.reversed()].orEmpty().map { it to it.reversed() }
        val possible = candidates.map { it.first }.toSet()
        if (possible.size <= 1) return possible.singleOrNull()
        // Only types distinguishing these legal color-equivalent positions are relevant.
        // A misclassified stationary knight must not erase evidence distinguishing queen
        // capture on g7 from queen capture on f2. Promotion types remain distinguishing.
        return candidates.filter { (_, oriented) ->
            oriented.indices.all { square ->
                candidates.all { it.second[square] == oriented[square] } ||
                    probabilities[square * 13 + symbols.indexOf(oriented[square])] / totals[square] > 0.5
            }
        }.map { it.first }.toSet().singleOrNull()
    }

    private fun groups(placement: String) = placement.map {
        when { it == '.' -> '.'; it.isUpperCase() -> 'W'; else -> 'b' }
    }.joinToString("")

    private fun labels(fen: String): String = buildString {
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { append('.') }
            else -> append(c)
        }
    }
}
