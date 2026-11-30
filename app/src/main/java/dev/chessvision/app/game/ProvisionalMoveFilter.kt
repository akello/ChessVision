package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import kotlin.math.ln
import kotlin.math.max

/** Conservative publication gate; never modifies the upstream beam posterior or confirmed history. */
class ProvisionalMoveFilter {
    private var key: String? = null
    private var since = 0L
    private var lastTime = 0L
    private var frames = 0

    fun apply(state: BayesianMoveTracker.Snapshot, probabilities: FloatArray, now: Long): BayesianMoveTracker.Snapshot {
        val san = state.provisionalSan
        val current = if (san == null) null else state.fen + "|" + san
        if (current == null || !supported(state.fen, san!!, probabilities)) {
            key = null
            frames = 0
            return state.copy(provisionalSan = null)
        }
        if (current != key || now < lastTime || now - lastTime > 1000) {
            key = current
            since = now
            frames = 0
        }
        if (frames == 0 || now > lastTime) frames++
        lastTime = now
        return state.copy(provisionalSan = if (frames >= 3 && now - since >= 500) san else null)
    }

    private fun labels(fen: String): String = buildString {
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { append('.') }
            else -> append(c)
        }
    }

    private fun supported(fen: String, san: String, p: FloatArray): Boolean {
        if (p.size != 832 || p.any { !it.isFinite() || it < 0 }) return false
        val before = labels(fen)
        val move = MoveList(fen).apply { loadFromSan(san) }.singleOrNull() ?: return false
        val board = Board().apply { loadFromFen(fen) }
        if (!board.doMove(move)) return false
        val after = labels(board.fen)
        val symbols = ".PNBRQKpnbrqk"
        // Select global orientation using the whole expected board; don't choose it per square.
        fun orientationScore(turned: Boolean): Double = (0 until 64).sumOf { square ->
            ln(max(p[(if (turned) 63 - square else square) * 13 + symbols.indexOf(after[square])].toDouble(), 1e-6))
        }
        val turned = orientationScore(true) > orientationScore(false)
        val changed = (0 until 64).filter { before[it] != after[it] }
        return changed.isNotEmpty() && changed.all { square ->
            val offset = (if (turned) 63 - square else square) * 13
            val total = (0 until 13).sumOf { p[offset + it].toDouble() }
            val empty = p[offset].toDouble()
            total > 0 && if (after[square] == '.') empty > total / 2 else empty < total / 2
        }
    }
}
