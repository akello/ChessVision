package dev.chessvision.app.recovery

/** Optimistic color-only distance through ALL remaining observations, in chronological order.
 * No move/type is inferred here. Chesslib still enumerates every surviving legal history.
 */
internal class CheckpointBound(
    private val targets: List<List<Pair<Long, Long>>>,
    private val whiteCastle: Boolean,
    private val blackCastle: Boolean,
) {
    // [checkpoint][orientation][side to move: white=0, black=1]
    private val suffix = Array(targets.size) { Array(2) { IntArray(2) } }

    init {
        for (i in targets.lastIndex - 1 downTo 0) for (orientation in 0..1) for (side in 0..1) {
            val from = targets[i][orientation]
            suffix[i][orientation][side] = distance(from.first, from.second, side, i + 1, whiteCastle, blackCastle)
        }
    }

    fun reachable(white: Long, black: Long, side: Int, next: Int, remaining: Int,
                  canWhiteCastle: Boolean, canBlackCastle: Boolean): Boolean =
        distance(white, black, side, next, canWhiteCastle, canBlackCastle) <= remaining

    private fun distance(white: Long, black: Long, side: Int, next: Int, wc: Boolean, bc: Boolean): Int {
        var best = IMPOSSIBLE
        for (orientation in 0..1) {
            val (w, b) = targets[next][orientation]
            val lostW = java.lang.Long.bitCount(white) - java.lang.Long.bitCount(w)
            val lostB = java.lang.Long.bitCount(black) - java.lang.Long.bitCount(b)
            if (lostW < 0 || lostB < 0) continue // Neither side can acquire an extra piece.
            val newW = java.lang.Long.bitCount(w and white.inv())
            val newB = java.lang.Long.bitCount(b and black.inv())
            val castleW = if (wc) 1 else 0
            val castleB = if (bc) 1 else 0
            // A capture removes at most one opponent. Each newly occupied own square
            // requires a move, except the one extra square supplied by a castle.
            // Vacated own squares can also be explained by our pieces being captured.
            val turnsW = maxOf(lostB, newW - castleW,
                java.lang.Long.bitCount(white and w.inv()) - lostW - castleW, if (newW > 0) 1 else 0)
            val turnsB = maxOf(lostW, newB - castleB,
                java.lang.Long.bitCount(black and b.inv()) - lostB - castleB, if (newB > 0) 1 else 0)
            val minimum = maxOf(0, 2 * turnsW - if (side == 0) 1 else 0,
                2 * turnsB - if (side == 1) 1 else 0)
            // Keep BOTH parities: a longer segment can leave a different side to move.
            // Adding two more plies cannot improve this lower bound (same side).
            for (plies in minimum..minimum + 1) {
                best = minOf(best, plies + suffix[next][orientation][side xor (plies and 1)])
            }
        }
        return best
    }

    private companion object { const val IMPOSSIBLE = 1000 }
}
