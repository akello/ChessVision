package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board

/** Checks full-board observations against Chesslib's zero/one/two-ply reachable positions.
 * This selects a fresh camera observation only; it never creates probabilities or plays moves.
 * Like BayesianMoveTracker, the horizon is a move and its legal reply.
 */
class LegalObservationMatcher {
    private var cachedFen: String? = null
    private var placements = emptySet<String>()
    private var groupedPlacements = emptyMap<String, Set<String>>()

    /** Used only to reopen a two-ply path after its intermediate position is no longer visible. */
    fun uniquePlacement(fen: String, probabilities: FloatArray): String? {
        if (!matches(fen, probabilities)) return null
        // Color alone can alias two capture/recapture sequences (e.g. Rxg7/Qxg7
        // and Rxf2/Qxf2). Preserve confident full-board type evidence when it
        // uniquely distinguishes them; never choose arbitrarily from grouped matches.
        val exact = String(CharArray(64) { square ->
            val offset = square * 13
            val best = (0 until 13).maxBy { probabilities[offset + it] }
            val total = (0 until 13).sumOf { probabilities[offset + it].toDouble() }
            if (probabilities[offset + best] / total <= 0.5) return@CharArray '?'
            ".PNBRQKpnbrqk"[best]
        })
        val typed = setOf(exact, exact.reversed()).intersect(placements)
        if (typed.size == 1) return typed.single()
        val grouped = (0 until 64).map { square ->
            val offset = square * 13
            val groups = doubleArrayOf(probabilities[offset].toDouble(),
                (1..6).sumOf { probabilities[offset+it].toDouble() },
                (7..12).sumOf { probabilities[offset+it].toDouble() })
            ".Wb"[groups.indices.maxBy { groups[it] }]
        }.joinToString("")
        return (groupedPlacements[grouped].orEmpty() + groupedPlacements[grouped.reversed()].orEmpty()).singleOrNull()
    }

    fun matches(fen: String, probabilities: FloatArray): Boolean {
        if (probabilities.size != 832 || probabilities.any { !it.isFinite() || it < 0 }) return false
        val symbols = ".PNBRQKpnbrqk"
        val observed = CharArray(64)
        val observedGroups = CharArray(64)
        var exactConfident = true
        for (square in 0 until 64) {
            val offset = square * 13
            val total = (0 until 13).sumOf { probabilities[offset + it].toDouble() }
            val best = (0 until 13).maxBy { probabilities[offset + it] }
            if (total <= 0) return false
            if (probabilities[offset + best] / total <= 0.5) exactConfident = false
            observed[square] = symbols[best]
            val groups = doubleArrayOf(probabilities[offset].toDouble(),
                (1..6).sumOf { probabilities[offset+it].toDouble() },
                (7..12).sumOf { probabilities[offset+it].toDouble() })
            val group = groups.indices.maxBy { groups[it] }
            if (groups[group] / total <= 0.5) return false
            observedGroups[square] = ".Wb"[group]
        }
        if (cachedFen != fen) {
            val board = Board().apply { loadFromFen(fen) }
            val reachable = mutableSetOf(labels(board.fen))
            for (move in board.legalMoves()) {
                val first = board.clone().apply { check(doMove(move)) }
                reachable += labels(first.fen)
                for (reply in first.legalMoves()) {
                    val second = first.clone().apply { check(doMove(reply)) }
                    reachable += labels(second.fen)
                }
            }
            placements = reachable
            groupedPlacements = reachable.groupBy(::groups).mapValues { it.value.toSet() }
            cachedFen = fen
        }
        val value = String(observed)
        if (exactConfident && (value in placements || value.reversed() in placements)) return true
        val grouped = String(observedGroups)
        // Piece identity comes from legal history only when the whole measured occupancy/color
        // admits exactly one placement. In particular, promotion types must remain ambiguous.
        val possible = groupedPlacements[grouped].orEmpty() + groupedPlacements[grouped.reversed()].orEmpty()
        return possible.size == 1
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
