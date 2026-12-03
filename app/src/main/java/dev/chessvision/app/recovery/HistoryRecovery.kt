package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.CastleRight
import com.github.bhlangonijr.chesslib.game.GameContext
import com.github.bhlangonijr.chesslib.move.Move
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point

/** Historical evidence only. No tensor produced here may enter the live camera tracker. */
data class RecoveryFrame(val sequence: Long, val elapsedMs: Long, val imageTimestampNs: Long, val inputs: List<MeasuredInput>, val runId: String = "")
data class EvidenceRef(val runId: String, val sequence: Long)
data class RecoveryResult(val status: String, val sans: List<String> = emptyList(), val nodes: Int = 0,
    val frames: List<Long> = emptyList(), val lastElapsedMs: Long = 0, val paths: Int = 0,
    val references: List<EvidenceRef> = emptyList(), val lastRunId: String = "", val horizon: Int = 4)

/** Exhaustive, bounded Chesslib search. A cutoff is UNKNOWN, never a winning beam branch. */
class HistoryRecovery(private val maxPlies: Int = 6, private val maxNodes: Int = 300_000,
    private val maxMillis: Long = 1200, private val nanoTime: () -> Long = System::nanoTime) {
    init { require(maxPlies in 1..6); require(maxNodes > 0 && maxMillis > 0) }
    private data class Read(val input: MeasuredInput, val groups: String, val totals: DoubleArray)
    private data class Witness(val frame: RecoveryFrame, val key: String, val reads: List<Read>)
    private data class Checkpoint(val first: Witness, val last: Witness)
    private data class Path(val moves: List<Move>, val labels: List<String>)
    private data class Alignment(val path: Path, val depths: List<Int>)
    private val symbols = ".PNBRQKpnbrqk"

    fun recover(anchorFen: String, frames: List<RecoveryFrame>): RecoveryResult = recover(anchorFen, frames.asSequence())

    fun recover(anchorFen: String, frames: Sequence<RecoveryFrame>): RecoveryResult {
        val readingStarted = nanoTime()
        var frameCount = 0
        var endpoint: RecoveryFrame? = null
        val checkpoints = mutableListOf<Checkpoint>()
        val recent = java.util.ArrayDeque<Witness>()
        for (frame in frames) {
            if (++frameCount > 100_000) return RecoveryResult("WINDOW_LIMIT")
            if ((nanoTime()-readingStarted)/1_000_000 >= 750) return RecoveryResult("BUDGET_EXHAUSTED")
            endpoint = frame
            val witness = witness(frame)
            val prior = recent.peekLast()
            if (witness == null) { recent.clear(); continue }
            if (prior == null || frame.runId != prior.frame.runId || witness.key != prior.key || frame.sequence != prior.frame.sequence + 1 ||
                frame.imageTimestampNs <= prior.frame.imageTimestampNs ||
                frame.elapsedMs - prior.frame.elapsedMs !in 1..3000) recent.clear()
            while (recent.isNotEmpty() && frame.elapsedMs-recent.first().frame.elapsedMs > 3000) recent.removeFirst()
            val first = recent.lastOrNull { frame.elapsedMs-it.frame.elapsedMs >= 500 }
            if (first != null) {
                val checkpoint = Checkpoint(first,witness)
                if (checkpoints.lastOrNull()?.last?.let { it.key == witness.key && it.frame.runId == frame.runId } == true) checkpoints[checkpoints.lastIndex] = checkpoint
                else checkpoints += checkpoint
                if (checkpoints.size > maxPlies + 1) return RecoveryResult("WINDOW_LIMIT")
            }
            recent.addLast(witness)
            while (recent.size > 16) recent.removeFirst()
        }
        if (checkpoints.isEmpty()) return RecoveryResult("WAITING_FOR_EVIDENCE")
        if (checkpoints.size > maxPlies + 1) return RecoveryResult("WINDOW_LIMIT")
        val last = checkpoints.last().last.frame
        // The final observed frame must corroborate the endpoint; a later loss cannot be ignored.
        if (endpoint?.let { it.sequence == last.sequence && it.runId == last.runId } != true) return RecoveryResult("WAITING_FOR_EVIDENCE")
        val started = nanoTime()
        val evidence = checkpoints.flatMap { listOf(it.first.frame.sequence, it.last.frame.sequence) }.distinct()
        val target = checkpoints.last().last.key
        val board = Board(GameContext(), false).apply { loadFromFen(anchorFen); isEnableEvents = false }
        val paths = mutableListOf<Path>()
        val moves = mutableListOf<Move>()
        fun mask(group: String, color: Char): Long {
            var bits=0L
            for (square in group.indices) if(group[square]==color) bits=bits or (1L shl (square xor 56))
            return bits
        }
        val targets=listOf(target,target.reversed()).map { mask(it,'W') to mask(it,'b') }
        val checkpointTargets=checkpoints.map { c -> listOf(c.last.key,c.last.key.reversed()).map { mask(it,'W') to mask(it,'b') } }
        fun pathLabels(): List<String> {
            val replay=Board().apply { loadFromFen(anchorFen) }
            return listOf(labels(anchorFen)) + moves.map { check(replay.doMove(it));labels(replay.fen) }
        }
        var nodes = 0
        var cutoff = false
        fun search(depth: Int, reached: Int) {
            if (cutoff) return
            if (++nodes > maxNodes || (nanoTime() - started) / 1_000_000 >= maxMillis) { cutoff = true; return }
            val white=board.getBitboard(Side.WHITE)
            val black=board.getBitboard(Side.BLACK)
            var next = reached
            while (next < checkpointTargets.size && checkpointTargets[next].any { it.first==white && it.second==black }) next++
            if (next == checkpointTargets.size && targets.any { it.first==white && it.second==black }) {
                paths += Path(moves.toList(), pathLabels())
                if (paths.size > 256) { cutoff = true; return }
            }
            val remaining = maxPlies - depth
            if (remaining == 0) return
            // Chesslib bitboards avoid constructing a FEN at every search node. The bounds
            // only reject impossible color changes; they never assume a model piece type.
            // Every new square of a color requires that side to move. A castle can
            // populate two squares once; captures cannot create pieces. These are
            // optimistic lower bounds, independent of the observed piece types.
            val whiteTurns = (remaining + if (board.sideToMove == Side.WHITE) 1 else 0) / 2
            val blackTurns = remaining - whiteTurns
            fun reachable(targets: List<Pair<Long,Long>>) = targets.any { (w,b) ->
                val whiteLost = java.lang.Long.bitCount(white) - java.lang.Long.bitCount(w)
                val blackLost = java.lang.Long.bitCount(black) - java.lang.Long.bitCount(b)
                val whiteCastle = if (board.getCastleRight(Side.WHITE) != CastleRight.NONE) 1 else 0
                val blackCastle = if (board.getCastleRight(Side.BLACK) != CastleRight.NONE) 1 else 0
                whiteLost in 0..blackTurns && blackLost in 0..whiteTurns &&
                    java.lang.Long.bitCount(w and white.inv()) <= whiteTurns + whiteCastle &&
                    java.lang.Long.bitCount(b and black.inv()) <= blackTurns + blackCastle &&
                    java.lang.Long.bitCount(white and w.inv()) <= whiteTurns + whiteCastle + whiteLost &&
                    java.lang.Long.bitCount(black and b.inv()) <= blackTurns + blackCastle + blackLost
            }
            if (!reachable(targets) || (next < checkpointTargets.size && !reachable(checkpointTargets[next]))) return
            for (move in board.legalMoves()) {
                check(board.doMove(move))
                moves += move
                search(depth + 1, next)
                moves.removeAt(moves.lastIndex); board.undoMove()
                if (cutoff) return
            }
        }
        search(0, 0)
        if (cutoff) return RecoveryResult("BUDGET_EXHAUSTED", nodes = nodes, frames = evidence, lastElapsedMs = last.elapsedMs)
        // Preserve coordinate histories AND all chronological alignments, even at identical FENs.
        val alignments = mutableListOf<Alignment>()
        for (path in paths) {
            fun align(index: Int, from: Int, depths: List<Int>) {
                if (alignments.size > 1024) return
                if (index == checkpoints.size) {
                    if (depths.last() == path.moves.size) alignments += Alignment(path, depths)
                    return
                }
                for (depth in from..path.moves.size) {
                    if (canonical(groups(path.labels[depth])) == checkpoints[index].last.key)
                        align(index + 1, depth, depths + depth)
                }
            }
            align(0, 0, emptyList())
        }
        if (alignments.size > 1024 || (nanoTime() - started) / 1_000_000 >= maxMillis)
            return RecoveryResult("BUDGET_EXHAUSTED", nodes = nodes, frames = evidence, lastElapsedMs = last.elapsedMs)
        // As ADR-016: use types only on squares distinguishing legal color-equivalent placements.
        val possibilities = checkpoints.indices.map { i -> alignments.map { it.path.labels[it.depths[i]] }.toSet() }
        val supported = alignments.filter { alignment ->
            if ((nanoTime()-started)/1_000_000 >= maxMillis) { cutoff=true; return@filter false }
            checkpoints.indices.all { i ->
                val placement = alignment.path.labels[alignment.depths[i]]
                listOf(checkpoints[i].first, checkpoints[i].last).all { witness ->
                    witness.reads.filter { supports(it, placement, possibilities[i]) }.map { it.input.pieceInput }.distinct().size >= 2
                }
            }
        }.map { it.path }.distinctBy { it.moves.map(Move::toString) }
        if (cutoff || (nanoTime()-started)/1_000_000 >= maxMillis)
            return RecoveryResult("BUDGET_EXHAUSTED", nodes=nodes, frames=evidence, lastElapsedMs=last.elapsedMs)
        if (supported.size != 1) return RecoveryResult(if (supported.isEmpty()) "NO_PATH" else "AMBIGUOUS",
            nodes = nodes, frames = evidence, lastElapsedMs = last.elapsedMs, paths = supported.size)
        val sans = MoveList(anchorFen).apply { addAll(supported.single().moves) }.toSanArray().toList()
        return RecoveryResult("UNIQUE", sans, nodes, evidence, last.elapsedMs, 1,
            checkpoints.flatMap { listOf(it.first.frame,it.last.frame) }.map { EvidenceRef(it.runId,it.sequence) }.distinct(),last.runId,maxPlies)
    }
    private fun supports(read: Read, placement: String, alternatives: Set<String>): Boolean {
        val oriented = listOf(placement, placement.reversed()).filter { groups(it) == read.groups }
        val possibilities = alternatives.flatMap { listOf(it, it.reversed()) }.filter { groups(it) == read.groups }
        return oriented.any { candidate -> candidate.indices.all { square ->
            possibilities.all { it[square] == candidate[square] } ||
                read.input.probabilities!![square * 13 + symbols.indexOf(candidate[square])] / read.totals[square] > .5
        } }
    }
    private fun witness(frame: RecoveryFrame): Witness? {
        if (frame.imageTimestampNs <= 0) return null
        val reads = frame.inputs.mapNotNull { read(it) }.distinctBy { it.input.pieceInput }
        val supported = reads.groupBy { canonical(it.groups) }.filterValues { it.size >= 2 }
        val entry = supported.entries.singleOrNull() ?: return null
        return Witness(frame, entry.key, entry.value)
    }
    private fun read(input: MeasuredInput): Read? {
        val g = input.geometry
        if (g.size != 12 || g.any { !it.isFinite() } || !input.sigma.isFinite()) return null
        val fit = BoardFit((0..3).map { Point(g[4+2*it],g[5+2*it]) },input.inliers,input.sigma)
        if (!BoardGeometry.goodFit(fit)) return null
        val p = input.probabilities ?: return null
        if (p.size != 832 || p.any { !it.isFinite() || it < 0 }) return null
        val totals = DoubleArray(64)
        val group = CharArray(64)
        for (s in 0..63) {
            val offset = s*13
            val values = doubleArrayOf(p[offset].toDouble(), (1..6).sumOf { p[offset+it].toDouble() }, (7..12).sumOf { p[offset+it].toDouble() })
            val total = values.sum(); totals[s] = total
            val best = values.indices.maxBy { values[it] }
            if (total <= 0 || values[best]/total <= .5) return null
            group[s] = ".Wb"[best]
        }
        return Read(input,String(group),totals)
    }
    companion object {
        fun labels(fen: String) = buildString { for (c in fen.substringBefore(' ')) when {
            c == '/' -> Unit
            c in '1'..'8' -> repeat(c.digitToInt()) { append('.') }
            else -> append(c)
        } }
        private fun groups(labels: String) = labels.map { when { it == '.' -> '.'; it.isUpperCase() -> 'W'; else -> 'b' } }.joinToString("")
        private fun canonical(groups: String) = minOf(groups, groups.reversed())
    }
}
