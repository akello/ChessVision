package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.CastleRight
import com.github.bhlangonijr.chesslib.game.GameContext
import com.github.bhlangonijr.chesslib.move.Move
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point

/** Historical evidence only. No tensor produced here may enter the live camera tracker. */
data class RecoveryFrame(val sequence: Long, val elapsedMs: Long, val imageTimestampNs: Long, val inputs: List<MeasuredInput>, val runId: String = "", val reviewBatch: String? = null, val encodedInputs: ByteArray? = null)
data class EvidenceRef(val runId: String, val sequence: Long)
/** A checkpoint with the same depth in every supported chronological alignment. */
data class RecoveryAnchor(val depth: Int, val first: EvidenceRef)
data class RecoveryResult(val status: String, val sans: List<String> = emptyList(), val nodes: Int = 0,
    val frames: List<Long> = emptyList(), val lastElapsedMs: Long = 0, val paths: Int = 0,
    val references: List<EvidenceRef> = emptyList(), val lastRunId: String = "", val horizon: Int = 4, val colorPaths: Int = -1,
    val reviewedReferences: List<EvidenceRef> = emptyList(), val rejectedReferences: List<EvidenceRef> = emptyList(),
    val anchors: List<RecoveryAnchor> = emptyList(), val readStart: EvidenceRef? = null) {
    val historical: Boolean get() = references.lastOrNull()?.let { it in reviewedReferences } == true
}

/** Exhaustive, bounded Chesslib search. A cutoff is UNKNOWN, never a winning beam branch. */
class HistoryRecovery(private val maxPlies: Int = 6, private val maxNodes: Int = 300_000,
    private val maxMillis: Long = 1200, private val nanoTime: () -> Long = System::nanoTime, private val inputCache: InputCache? = null,
    private val minStableMs: Long = 500) {
    init { require(maxPlies in 1..8); require(maxNodes > 0 && maxMillis > 0 && minStableMs in 500..3000) }
    internal data class Read(val pieceInput: String, val groups: String, val types: String)
    /** Recovery-worker confined. Memoizes decoding, never freshness, checkpoints or proofs.
     * Every attempt still reads every SQL row and compares its complete original payload. */
    class InputCache(private val maxBytes: Int = 16*1024*1024, private val maxEntries: Int = 4096) {
        private data class Key(val run: String, val sequence: Long, val batch: String?)
        private data class Entry(val bytes: ByteArray, val reads: List<Read>)
        private val entries=LinkedHashMap<Key,Entry>(16,.75f,true)
        internal var byteCount=0; private set
        internal val size get()=entries.size
        init { require(maxBytes>=0 && maxEntries>=0) }
        internal fun reads(frame: RecoveryFrame, decode: (ByteArray)->List<Read>): List<Read> {
            val bytes=requireNotNull(frame.encodedInputs)
            val key=Key(frame.runId,frame.sequence,frame.reviewBatch)
            val existing=entries[key]
            if(existing!=null && existing.bytes.contentEquals(bytes)) return existing.reads
            entries.remove(key)?.let { byteCount-=it.bytes.size }
            val reads=decode(bytes)
            if(bytes.size<=maxBytes && maxEntries>0) {
                while(entries.isNotEmpty() && (byteCount+bytes.size>maxBytes || entries.size>=maxEntries)) {
                    val iterator=entries.entries.iterator();byteCount-=iterator.next().value.bytes.size;iterator.remove()
                }
                entries[key]=Entry(bytes.copyOf(),reads);byteCount+=bytes.size
            }
            return reads
        }
    }
    private data class Witness(val frame: RecoveryFrame, val key: String, val reads: List<Read>)
    private data class Checkpoint(val first: Witness, val last: Witness)
    private data class Path(val moves: List<Move>, val labels: List<String>)
    private data class Alignment(val path: Path, val depths: List<Int>)
    private val symbols = ".PNBRQKpnbrqk"

    fun recover(anchorFen: String, frames: List<RecoveryFrame>): RecoveryResult = recover(anchorFen, frames.asSequence())

    fun recover(anchorFen: String, frames: Sequence<RecoveryFrame>): RecoveryResult = recover(anchorFen,frames,false)

    /** Existence query only: NEVER returns a move history or UNIQUE. Full-state
     * transpositions are safe here because one counterexample prohibits rejection.
     * Normal history recovery must keep distinct paths and does not use this table. */
    fun colorReachability(anchorFen:String,frames:List<RecoveryFrame>):RecoveryResult {
        require(frames.none { it.reviewBatch!=null })
        return recover(anchorFen,frames.asSequence(),true)
    }

    private fun recover(anchorFen: String, frames: Sequence<RecoveryFrame>, colorOnly:Boolean): RecoveryResult {
        val readingStarted = nanoTime()
        var frameCount = 0
        var endpoint: RecoveryFrame? = null
        var readStart: EvidenceRef? = null
        val checkpoints = mutableListOf<Checkpoint>()
        val regular = java.util.ArrayDeque<Witness>()
        val reviewed = java.util.ArrayDeque<Witness>()
        val runOrder = linkedMapOf<String,Int>()
        for (frame in frames) {
            if(readStart==null) readStart=EvidenceRef(frame.runId,frame.sequence)
            if (++frameCount > 100_000) return RecoveryResult("WINDOW_LIMIT")
            if ((nanoTime()-readingStarted)/1_000_000 >= 750) return RecoveryResult("BUDGET_EXHAUSTED")
            endpoint = frame
            runOrder.getOrPut(frame.runId) { runOrder.size }
            val recent = if(frame.reviewBatch==null) regular else reviewed
            val witness = witness(frame)
            val prior = recent.peekLast()
            if (witness == null) { recent.clear(); continue }
            if (prior == null || frame.runId != prior.frame.runId || witness.key != prior.key || frame.reviewBatch != prior.frame.reviewBatch ||
                (if(frame.reviewBatch==null) frame.sequence != prior.frame.sequence + 1 else frame.sequence<=prior.frame.sequence) ||
                frame.imageTimestampNs <= prior.frame.imageTimestampNs ||
                frame.elapsedMs - prior.frame.elapsedMs !in 1..3000) recent.clear()
            while (recent.isNotEmpty() && frame.elapsedMs-recent.first().frame.elapsedMs > 3000) recent.removeFirst()
            val first = recent.lastOrNull { frame.elapsedMs-it.frame.elapsedMs >= minStableMs }
            if (first != null) {
                val checkpoint = Checkpoint(first,witness)
                if (checkpoints.lastOrNull()?.last?.let { it.key == witness.key && it.frame.runId == frame.runId && it.frame.reviewBatch==frame.reviewBatch } == true) checkpoints[checkpoints.lastIndex] = checkpoint
                else checkpoints += checkpoint
                if (checkpoints.size > 128) return RecoveryResult("WINDOW_LIMIT")
            }
            recent.addLast(witness)
            // A 30 fps tail needs at least 18 samples to span minStableMs=600.
            // Retain the time window; a fixed 16-frame cap silently erased
            // otherwise valid final checkpoints in recorded games.
            while (recent.size > 512) recent.removeFirst()
        }
        if (checkpoints.isEmpty()) return RecoveryResult("WAITING_FOR_EVIDENCE")
        if (checkpoints.size > 128) return RecoveryResult("WINDOW_LIMIT")
        checkpoints.sortWith(compareBy({ runOrder.getValue(it.last.frame.runId) },{ it.last.frame.sequence }))
        val last = checkpoints.last().last.frame
        if (endpoint?.let { it.sequence == last.sequence && it.runId == last.runId } != true) return RecoveryResult("WAITING_FOR_EVIDENCE")
        val started=nanoTime()
        var consumed=0
        val rejected=mutableListOf<EvidenceRef>()
        val eligible=mutableListOf<Checkpoint>()
        val historical=last.reviewBatch!=null
        val tested=mutableMapOf<String,Boolean>()
        for (checkpoint in checkpoints) {
            if(historical && checkpoint.last.frame.reviewBatch==null) {
                val unreachable=tested[checkpoint.last.key] ?: run {
                    val remaining=maxMillis-(nanoTime()-started)/1_000_000
                    if(remaining<=0 || consumed>=maxNodes) return RecoveryResult("BUDGET_EXHAUSTED")
                    // Only existence matters here. Enumerating every history to
                    // a reachable board can exhaust the budget on harmless cycles.
                    val probe=HistoryRecovery(maxPlies,maxNodes-consumed,remaining,nanoTime).solve(anchorFen,listOf(checkpoint),colorOnly=true)
                    consumed+=probe.nodes
                    if(probe.status=="BUDGET_EXHAUSTED") return RecoveryResult("BUDGET_EXHAUSTED",nodes=consumed)
                    (probe.colorPaths==0).also { tested[checkpoint.last.key]=it }
                }
                if(unreachable) {
                    rejected += listOf(checkpoint.first.frame,checkpoint.last.frame).map { EvidenceRef(it.runId,it.sequence) }
                    continue
                }
            }
            // Adjacent logically identical constraints add no ordering information.
            // Coalesce only AFTER unreachable raw checkpoints have been proved impossible.
            val previous=eligible.lastOrNull()
            if(previous!=null && previous.last.key==checkpoint.last.key &&
                previous.last.frame.runId==checkpoint.last.frame.runId &&
                (previous.last.frame.reviewBatch!=null)==(checkpoint.last.frame.reviewBatch!=null) &&
                decisions(previous)==decisions(checkpoint)) eligible[eligible.lastIndex]=checkpoint
            else eligible+=checkpoint
        }
        if(eligible.size>maxPlies+1) return RecoveryResult("WINDOW_LIMIT",nodes=consumed)
        val remaining=maxMillis-(nanoTime()-started)/1_000_000
        if(remaining<=0 || consumed>=maxNodes) return RecoveryResult("BUDGET_EXHAUSTED",nodes=consumed)
        val result=HistoryRecovery(maxPlies,maxNodes-consumed,remaining,nanoTime).solve(anchorFen,eligible,colorOnly)
        return result.copy(nodes=result.nodes+consumed,rejectedReferences=rejected.distinct(),readStart=readStart)
    }

    /** These are exactly the per-square >.5 decisions used by supports, including uncertainty. */
    private fun decisions(checkpoint: Checkpoint): List<List<String>> = listOf(checkpoint.first,checkpoint.last).map { witness ->
        witness.reads.map { read ->
            read.groups + ":" + read.types
        }.sorted()
    }

    private fun solve(anchorFen: String, checkpoints: List<Checkpoint>, colorOnly:Boolean=false): RecoveryResult {
        val last=checkpoints.last().last.frame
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
        val orderedBound = if (checkpoints.size > 1) CheckpointBound(checkpointTargets,
            board.getCastleRight(Side.WHITE) != CastleRight.NONE,
            board.getCastleRight(Side.BLACK) != CastleRight.NONE) else null
        fun pathLabels(): List<String> {
            val replay=Board().apply { loadFromFen(anchorFen) }
            return listOf(labels(anchorFen)) + moves.map { check(replay.doMove(it));labels(replay.fen) }
        }
        var nodes = 0
        var cutoff = false
        var colorFound=false
        val visited=if(colorOnly) HashMap<String,Int>() else null
        fun search(depth: Int, reached: Int) {
            if (cutoff || colorFound) return
            if (++nodes > maxNodes || (nanoTime() - started) / 1_000_000 >= maxMillis) { cutoff = true; return }
            val white=board.getBitboard(Side.WHITE)
            val black=board.getBitboard(Side.BLACK)
            var next = reached
            while (next < checkpointTargets.size && checkpointTargets[next].any { it.first==white && it.second==black }) next++
            if (next == checkpointTargets.size && targets.any { it.first==white && it.second==black }) {
                if(colorOnly) { colorFound=true;return }
                paths += Path(moves.toList(), pathLabels())
                if (paths.size > 256) { cutoff = true; return }
            }
            val remaining = maxPlies - depth
            if (remaining == 0) return
            if(visited!=null) {
                // Piece placement, turn, rights and en passant determine legal moves.
                // Include checkpoint progress; clocks do not alter Chesslib legalMoves.
                val key=board.fen.split(' ').take(4).joinToString(" ")+"|$next"
                if((visited[key] ?: -1)>=remaining) return
                visited[key]=remaining
            }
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
            if (next < checkpointTargets.size && orderedBound?.reachable(white, black,
                    if (board.sideToMove == Side.WHITE) 0 else 1, next, remaining,
                    board.getCastleRight(Side.WHITE) != CastleRight.NONE,
                    board.getCastleRight(Side.BLACK) != CastleRight.NONE) == false) return
            val legal=board.legalMoves()
            val ordered=if(!colorOnly) legal else legal.sortedBy { move ->
                check(board.doMove(move))
                val w=board.getBitboard(Side.WHITE);val b=board.getBitboard(Side.BLACK)
                val score=targets.minOf { java.lang.Long.bitCount(w xor it.first)+java.lang.Long.bitCount(b xor it.second) }
                board.undoMove();score
            }
            for (move in ordered) {
                check(board.doMove(move))
                moves += move
                search(depth + 1, next)
                moves.removeAt(moves.lastIndex); board.undoMove()
                if (cutoff || colorFound) return
            }
        }
        search(0, 0)
        if (cutoff) return RecoveryResult("BUDGET_EXHAUSTED", nodes = nodes, frames = evidence, lastElapsedMs = last.elapsedMs)
        if(colorOnly) return RecoveryResult(if(colorFound) "COLOR_REACHABLE" else "COLOR_UNREACHABLE",
            nodes=nodes,frames=evidence,lastElapsedMs=last.elapsedMs,horizon=maxPlies,colorPaths=if(colorFound) 1 else 0)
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
        val supportedAlignments = alignments.filter { alignment ->
            if ((nanoTime()-started)/1_000_000 >= maxMillis) { cutoff=true; return@filter false }
            checkpoints.indices.all { i ->
                val placement = alignment.path.labels[alignment.depths[i]]
                listOf(checkpoints[i].first, checkpoints[i].last).all { witness ->
                    witness.reads.filter { supports(it, placement, possibilities[i]) }.map { it.pieceInput }.distinct().size >= 2
                }
            }
        }
        val supported = supportedAlignments.map { it.path }.distinctBy { it.moves.map(Move::toString) }
        if (cutoff || (nanoTime()-started)/1_000_000 >= maxMillis)
            return RecoveryResult("BUDGET_EXHAUSTED", nodes=nodes, frames=evidence, lastElapsedMs=last.elapsedMs)
        if (supported.size != 1) return RecoveryResult(if (supported.isEmpty()) "NO_PATH" else "AMBIGUOUS",
            nodes = nodes, frames = evidence, lastElapsedMs = last.elapsedMs, paths = supported.size, colorPaths = paths.size)
        val sans = MoveList(anchorFen).apply { addAll(supported.single().moves) }.toSanArray().toList()
        val anchors = checkpoints.indices.mapNotNull { i ->
            supportedAlignments.map { it.depths[i] }.distinct().singleOrNull()?.let { depth ->
                RecoveryAnchor(depth,EvidenceRef(checkpoints[i].first.frame.runId,checkpoints[i].first.frame.sequence))
            }
        }
        return RecoveryResult("UNIQUE", sans, nodes, evidence, last.elapsedMs, 1,
            checkpoints.flatMap { listOf(it.first.frame,it.last.frame) }.map { EvidenceRef(it.runId,it.sequence) }.distinct(),last.runId,maxPlies,paths.size,
            checkpoints.flatMap { listOf(it.first.frame,it.last.frame) }.filter { it.reviewBatch!=null }
                .map { EvidenceRef(it.runId,it.sequence) }.distinct(), anchors=anchors)
    }
    private fun supports(read: Read, placement: String, alternatives: Set<String>): Boolean {
        val oriented = listOf(placement, placement.reversed()).filter { groups(it) == read.groups }
        val possibilities = alternatives.flatMap { listOf(it, it.reversed()) }.filter { groups(it) == read.groups }
        return oriented.any { candidate -> candidate.indices.all { square ->
            possibilities.all { it[square] == candidate[square] } ||
                read.types[square] == candidate[square]
        } }
    }
    /** Scheduling hint only. A result still requires the complete historical search. */
    internal fun endpointKey(frame: RecoveryFrame): String? = witness(frame)?.key

    private fun witness(frame: RecoveryFrame): Witness? {
        if (frame.imageTimestampNs <= 0) return null
        val decode: (ByteArray)->List<Read> = { bytes -> EvidenceCodec.decode(bytes).mapNotNull { read(it) }.distinctBy { it.pieceInput } }
        val reads = if(frame.encodedInputs!=null) inputCache?.reads(frame,decode) ?: decode(frame.encodedInputs)
            else frame.inputs.mapNotNull { read(it) }.distinctBy { it.pieceInput }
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
        if (p.size != 832) return null
        val group = CharArray(64)
        val types = CharArray(64)
        for (s in 0..63) {
            val offset = s*13
            var empty=0.0;var white=0.0;var black=0.0
            var bestType=0;var bestValue=-1.0
            for(t in 0..12) {
                val value=p[offset+t].toDouble()
                if(!value.isFinite() || value<0) return null
                when(t) { 0 -> empty=value;in 1..6 -> white+=value;else -> black+=value }
                if(value>bestValue) { bestValue=value;bestType=t }
            }
            val total=empty+white+black
            val best=if(empty>=white && empty>=black) 0 else if(white>=black) 1 else 2
            val bestGroup=when(best) { 0 -> empty;1 -> white;else -> black }
            if(total<=0 || bestGroup/total<=.5) return null
            group[s]=".Wb"[best]
            // At most one nonnegative type can exceed half the total. Preserve
            // exactly that decision; uncertainty is '?', never an expected label.
            types[s]=if(bestValue/total>.5) symbols[bestType] else '?'
        }
        return Read(input.pieceInput,String(group),String(types))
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
