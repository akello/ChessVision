package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board

/** Checks observed piece labels against Chesslib's zero/one/two-ply reachable positions.
 * This selects a fresh camera observation only; it never creates probabilities or plays moves.
 * Like BayesianMoveTracker, the horizon is a move and its legal reply.
 */
class LegalObservationMatcher {
    private var cachedFen: String? = null
    private var placements = emptySet<String>()

    fun matches(fen: String, probabilities: FloatArray): Boolean {
        if (probabilities.size != 832 || probabilities.any { !it.isFinite() || it < 0 }) return false
        val symbols = ".PNBRQKpnbrqk"
        val observed = CharArray(64)
        for (square in 0 until 64) {
            val offset = square * 13
            val total = (0 until 13).sumOf { probabilities[offset + it].toDouble() }
            val best = (0 until 13).maxBy { probabilities[offset + it] }
            // A tied/uncertain argmax must not authorize the alternative observation.
            if (total <= 0 || probabilities[offset + best] / total <= 0.5) return false
            observed[square] = symbols[best]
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
            cachedFen = fen
        }
        val value = String(observed)
        return value in placements || value.reversed() in placements
    }

    private fun labels(fen: String): String = buildString {
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { append('.') }
            else -> append(c)
        }
    }
}
