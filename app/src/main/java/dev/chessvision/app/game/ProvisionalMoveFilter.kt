package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import kotlin.math.ln
import kotlin.math.max

/** Conservative publication gate; never modifies the upstream beam posterior or confirmed history. */
class ProvisionalMoveFilter {
    private companion object {
        // Two Nano passes can take >1 s. Cadence is distinct from the grace period:
        // every qualifying frame must still independently support the same legal move.
        const val MAX_OBSERVATION_INTERVAL_MS = ObservationTiming.MAX_FRAME_INTERVAL_MS
        const val UNSUPPORTED_GRACE_MS = 1000L
    }
    private enum class Evidence { SUPPORTED, UNCERTAIN, CONTRADICTED }
    private var key: String? = null
    private var since = 0L
    private var lastTime = 0L
    private var frames = 0
    private var published: String? = null
    private var publishedIdentity: String? = null
    private var lastSupported = 0L
    private var lastObservation: Long? = null

    fun reset() {
        key = null
        frames = 0
        published = null
        publishedIdentity = null
        lastObservation = null
    }

    /** A lost board cannot leave a stale suggestion visible indefinitely. */
    fun missing(state: BayesianMoveTracker.Snapshot, now: Long): BayesianMoveTracker.Snapshot {
        key = null
        frames = 0
        if (publishedIdentity != identity(state) || now < lastSupported || now - lastSupported > UNSUPPORTED_GRACE_MS) {
            published = null
            publishedIdentity = null
        }
        return state.copy(provisionalSan = published)
    }

    private fun identity(state: BayesianMoveTracker.Snapshot) = state.fen + "|" + state.moves

    fun apply(state: BayesianMoveTracker.Snapshot, probabilities: FloatArray, now: Long): BayesianMoveTracker.Snapshot {
        if (lastObservation?.let { now < it || now - it > MAX_OBSERVATION_INTERVAL_MS } == true) reset()
        lastObservation = now
        val identity = identity(state)
        val san = state.provisionalSan
        if (identity != publishedIdentity || (san != null && san != published)) {
            published = null
            publishedIdentity = null
        }
        val checkedSan = san ?: published
        val evidence = if (checkedSan == null) Evidence.UNCERTAIN else evidence(state.fen, checkedSan, probabilities)
        if (san != null && evidence == Evidence.SUPPORTED) {
            val current = identity + "|" + san
            if (current != key || now - lastTime > MAX_OBSERVATION_INTERVAL_MS) {
                key = current
                since = now
                frames = 0
            }
            if (frames == 0 || now > lastTime) frames++
            lastTime = now
            if (published == san || (frames >= 3 && now - since >= 500)) {
                published = san
                publishedIdentity = identity
                lastSupported = now
            }
        } else {
            key = null
            frames = 0
        }
        // Only previously validated candidates get a short grace period. Missing raw candidates
        // and ambiguous occupancy/color never refresh it; clear immediately on strong contrary evidence.
        if (evidence == Evidence.CONTRADICTED || now - lastSupported > UNSUPPORTED_GRACE_MS) {
            published = null
            publishedIdentity = null
        }
        return state.copy(provisionalSan = published)
    }

    private fun labels(fen: String): String = buildString {
        for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { append('.') }
            else -> append(c)
        }
    }

    private fun evidence(fen: String, san: String, p: FloatArray): Evidence {
        if (p.size != 832 || p.any { !it.isFinite() || it < 0 }) return Evidence.UNCERTAIN
        val before = labels(fen)
        val move = MoveList(fen).apply { loadFromSan(san) }.singleOrNull() ?: return Evidence.UNCERTAIN
        val board = Board().apply { loadFromFen(fen) }
        if (!board.doMove(move)) return Evidence.UNCERTAIN
        val after = labels(board.fen)
        val symbols = ".PNBRQKpnbrqk"
        // Select global orientation using the whole expected board; don't choose it per square.
        fun orientationScore(turned: Boolean): Double = (0 until 64).sumOf { square ->
            ln(max(p[(if (turned) 63 - square else square) * 13 + symbols.indexOf(after[square])].toDouble(), 1e-6))
        }
        val turned = orientationScore(true) > orientationScore(false)
        val changed = (0 until 64).filter { before[it] != after[it] }
        if (changed.isEmpty()) return Evidence.CONTRADICTED
        val expectedGroup = changed.map { square ->
            val offset = (if (turned) 63 - square else square) * 13
            val total = (0 until 13).sumOf { p[offset + it].toDouble() }
            if (total <= 0) return Evidence.UNCERTAIN
            when {
                after[square] == '.' -> p[offset].toDouble() / total
                after[square].isUpperCase() -> (1..6).sumOf { p[offset+it].toDouble() } / total
                else -> (7..12).sumOf { p[offset+it].toDouble() } / total
            }
        }
        return when {
            expectedGroup.any { it < 0.2 } -> Evidence.CONTRADICTED
            expectedGroup.all { it > 0.5 } -> Evidence.SUPPORTED
            else -> Evidence.UNCERTAIN
        }
    }
}
