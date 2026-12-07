package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.session.GameHistory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.math.ln

/**
 * Revisable working transcript for settled frames. It deliberately allows
 * imperfect model evidence, but its output is NEVER a confirmed PGN. Every
 * input must also be retained in the journal for later wider replay.
 */
class SpeculativeMoveBeam(private val startFen: String, private val width: Int = 256,
    private val maxGenerated: Int = 100_000, private val protectDepths: Boolean = true,
    private val transitionAware: Boolean = false) {
    init { require(width > 1 && maxGenerated > width) }
    private data class Candidate(val fen: String, val sans: List<String>, val score: Double)
    private var candidates = listOf(Candidate(startFen, emptyList(), 0.0))
    private var previousReads = emptyList<FloatArray>()

    enum class Status { UPDATED, NO_OBSERVATION, BUDGET_EXHAUSTED }
    data class Step(val status: Status, val alternatives: Int, val provisionalSans: List<String>)

    fun best(): List<String> = candidates.first().sans
    fun bestFen(): String = candidates.first().fen
    fun alternativeCount(): Int = candidates.size

    /** A committed legal prefix is stronger than every speculative score.
     * Preserve compatible tails and their distinct SAN histories only. */
    fun rebase(confirmed: List<String>, confirmedFen: String): SpeculativeMoveBeam {
        require(GameHistory.replay(startFen, confirmed.joinToString(" ")).fen == confirmedFen)
        val rebased = SpeculativeMoveBeam(confirmedFen, width, maxGenerated, protectDepths,transitionAware)
        rebased.previousReads=previousReads.map { it.copyOf() }
        val compatible = candidates.filter { candidate ->
            candidate.sans.size >= confirmed.size && candidate.sans.take(confirmed.size) == confirmed
        }.map { candidate -> candidate.copy(sans = candidate.sans.drop(confirmed.size)) }
        if (compatible.isNotEmpty()) {
            val top = compatible.maxOf { it.score }
            rebased.candidates = compatible.map { it.copy(score = it.score - top) }
                .sortedByDescending { it.score }.take(width)
        }
        return rebased
    }

    /** Bounded checkpoint of the whole working frontier. The original frame
     * probabilities stay in the immutable journal for a wider replay. */
    fun checkpoint(): ByteArray = ByteArrayOutputStream().let { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(if(transitionAware) 2 else 1)
            out.writeUTF(startFen)
            out.writeInt(candidates.size)
            for (candidate in candidates) {
                out.writeUTF(candidate.fen)
                out.writeInt(candidate.sans.size)
                candidate.sans.forEach(out::writeUTF)
                out.writeDouble(candidate.score)
            }
            if(transitionAware) {
                out.writeInt(previousReads.size)
                previousReads.forEach { p -> p.forEach(out::writeFloat) }
            }
        }
        bytes.toByteArray()
    }

    /** Generates zero or more LEGAL moves before this settled position. A
     * low-scoring legal path is a provisional guess, not evidence of a move. */
    fun observe(probabilities: FloatArray?, maxPlies: Int = 1): Step {
        if (probabilities == null) return Step(Status.NO_OBSERVATION, candidates.size, best())
        return observeAlternatives(listOf(probabilities), maxPlies)
    }

    /** Alternative crops of one image describe one observation. Select the
     * best matching crop per legal position; never multiply their likelihoods. */
    fun observeAlternatives(reads: List<FloatArray>, maxPlies: Int = 1): Step {
        if (reads.isEmpty() || reads.any { p -> p.size != 64 * 13 ||
                p.any { !it.isFinite() || it < 0f } })
            return Step(Status.NO_OBSERVATION, candidates.size, best())
        require(maxPlies in 1..if(transitionAware) 6 else 2)
        if(transitionAware) return observeTransitions(reads,maxPlies)
        val grouped = reads.map { probabilities -> Array(64) { square ->
            val offset = square * 13
            doubleArrayOf(probabilities[offset].toDouble(),
                (1..6).sumOf { probabilities[offset + it].toDouble() },
                (7..12).sumOf { probabilities[offset + it].toDouble() })
        } }
        fun inputLikelihood(colors: String, groups: Array<DoubleArray>): Double =
            colors.indices.sumOf { index ->
                val values = groups[index]
                val total = values.sum().coerceAtLeast(1e-12)
                val group = when (colors[index]) { '.' -> 0; 'W' -> 1; else -> 2 }
                ln((values[group] / total).coerceAtLeast(1e-6))
            }
        fun likelihood(fen: String): Double {
            val colors = HistoricalMoveGraph.colors(fen)
            return grouped.maxOf { inputLikelihood(colors,it) }
        }
        val expanded = ArrayList<Candidate>()
        var layer = candidates
        var generated = 0
        for (depth in 0..maxPlies) {
            for (candidate in layer) expanded += candidate.copy(score = candidate.score + likelihood(candidate.fen))
            if (depth == maxPlies) break
            val next = ArrayList<Candidate>()
            for (candidate in layer) {
                val board = Board().apply { loadFromFen(candidate.fen); isEnableEvents = false }
                for (move in board.legalMoves()) {
                    if (++generated > maxGenerated)
                        return Step(Status.BUDGET_EXHAUSTED, candidates.size, best())
                    val san = MoveList(candidate.fen).apply { add(move) }.toSanArray().single()
                    check(board.doMove(move))
                    next += Candidate(board.fen, candidate.sans + san, candidate.score - .5)
                    board.undoMove()
                }
            }
            layer = next
        }
        // Keep distinct SAN histories even when they reach the same full FEN.
        val sorted = expanded.sortedByDescending { it.score }.distinctBy { it.sans }
        val protected = if (protectDepths) sorted.groupBy { it.sans.size }.values
            .flatMap { it.take(2) }.sortedByDescending { it.score }.take(width / 2) else emptyList()
        val reserved = protected.map { it.sans }.toHashSet()
        val ranked = (protected + sorted.asSequence().filter { it.sans !in reserved }
            .take(width - protected.size).toList()).sortedByDescending { it.score }
        val topScore = ranked.first().score
        candidates = ranked.map { it.copy(score = it.score - topScore) }
        return Step(Status.UPDATED, candidates.size, best())
    }

    /** A stationary classification error must not gain another vote on every
     * refresh. Carry transition evidence forward, but replace endpoint likelihood.
     * Whole crops remain alternatives; never assemble a map from convenient cells. */
    private fun observeTransitions(reads:List<FloatArray>,maxPlies:Int):Step {
        fun grouped(p:FloatArray)=Array(64) { square ->
            val offset=square*13
            val values=doubleArrayOf(p[offset].toDouble(),(1..6).sumOf { p[offset+it].toDouble() },
                (7..12).sumOf { p[offset+it].toDouble() })
            val total=values.sum().coerceAtLeast(1e-12)
            DoubleArray(3) { ln((values[it]/total).coerceAtLeast(.01)) }
        }
        val current=reads.map(::grouped)
        val previous=previousReads.map(::grouped)
        fun mixture(inputs:List<Array<DoubleArray>>)=Array(64) { square -> DoubleArray(3) { group ->
            ln(inputs.sumOf { kotlin.math.exp(it[square][group]) }/inputs.size)
        } }
        val currentMixture=mixture(current)
        val previousMixture=if(previous.isEmpty()) null else mixture(previous)
        val colors=HashMap<String,IntArray>()
        fun map(fen:String)=colors.getOrPut(fen) {
            HistoricalMoveGraph.colors(fen).map { when(it) { '.'->0;'W'->1;else->2 } }.toIntArray()
        }
        fun fit(fen:String,inputs:List<Array<DoubleArray>>):Double {
            if(inputs.isEmpty()) return 0.0
            val labels=map(fen)
            return inputs.maxOf { p -> labels.indices.sumOf { p[it][labels[it]] } }
        }
        fun transition(before:String,after:String):Double {
            if(previous.isEmpty()) return 0.0
            val a=map(before);val b=map(after)
            val changed=a.indices.filter { a[it]!=b[it] }
            if(changed.isEmpty()) return 0.0
            val old=requireNotNull(previousMixture);val fresh=currentMixture
            return changed.sumOf { i ->
                (.5*(old[i][a[i]]-old[i][b[i]]+fresh[i][b[i]]-fresh[i][a[i]])).coerceIn(-4.0,4.0)
            }
        }
        data class Expansion(val candidate:Candidate,val origin:String,val carried:Double)
        var layer=candidates.map { Expansion(it,it.fen,it.score-fit(it.fen,previous)) }
        val expanded=ArrayList<Candidate>()
        var generated=0
        for(depth in 0..maxPlies) {
            fun score(e:Expansion)=e.carried+.25*transition(e.origin,e.candidate.fen)-3.0*depth+
                fit(e.candidate.fen,current)
            val ranked=layer.sortedByDescending(::score)
            for(e in ranked) expanded+=e.candidate.copy(score=score(e))
            if(depth==maxPlies) break
            val next=ArrayList<Expansion>()
            // Working search is explicitly bounded; intermediate pruning must not
            // prevent the already evaluated zero/one-ply candidates being retained.
            for(e in ranked.take(width)) {
                val board=Board().apply { loadFromFen(e.candidate.fen);isEnableEvents=false }
                for(move in board.legalMoves()) {
                    if(++generated>maxGenerated) break
                    val san=MoveList(e.candidate.fen).apply { add(move) }.toSanArray().single()
                    check(board.doMove(move))
                    next+=Expansion(Candidate(board.fen,e.candidate.sans+san,0.0),e.origin,e.carried)
                    board.undoMove()
                }
                if(generated>maxGenerated) break
            }
            layer=next
        }
        val sorted=expanded.sortedByDescending { it.score }.distinctBy { it.sans }
        val protected=if(protectDepths) sorted.groupBy { it.sans.size }.values.flatMap { it.take(2) }
            .sortedByDescending { it.score }.take(width/2) else emptyList()
        val reserved=protected.map { it.sans }.toHashSet()
        val ranked=(protected+sorted.filter { it.sans !in reserved }.take(width-protected.size)).sortedByDescending { it.score }
        val top=ranked.first().score
        candidates=ranked.map { it.copy(score=it.score-top) }
        previousReads=reads.map { it.copyOf() }
        return Step(Status.UPDATED,candidates.size,best())
    }

    companion object {
        fun restore(startFen: String, bytes: ByteArray, width: Int = 256,
            maxGenerated: Int = 100_000, protectDepths: Boolean = true,
            transitionAware:Boolean = false): SpeculativeMoveBeam {
            require(bytes.size <= 512 * 1024)
            return SpeculativeMoveBeam(startFen, width, maxGenerated, protectDepths,transitionAware).also { beam ->
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readInt()
                    require(version in 1..2 && input.readUTF() == startFen)
                    require(version==1 || transitionAware)
                    val count = input.readInt()
                    require(count in 1..width)
                    val loaded = List(count) {
                        val fen = input.readUTF()
                        val moveCount = input.readInt()
                        require(moveCount in 0..512)
                        val sans = List(moveCount) { input.readUTF() }
                        val score = input.readDouble()
                        require(score.isFinite() && score <= 0)
                        require(GameHistory.replay(startFen, sans.joinToString(" ")).fen == fen)
                        Candidate(fen, sans, score)
                    }
                    if(version==2) {
                        val reads=input.readInt();require(reads in 0..12)
                        beam.previousReads=List(reads) { FloatArray(832){input.readFloat()}.also { p ->
                            require(p.all { it.isFinite() && it>=0 })
                        } }
                    }
                    require(input.available() == 0 && loaded.map { it.sans }.distinct().size == count)
                    beam.candidates = loaded.sortedByDescending { it.score }
                }
            }
        }
    }
}
