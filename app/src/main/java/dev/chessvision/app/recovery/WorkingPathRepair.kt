package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import com.github.bhlangonijr.chesslib.CastleRight
import com.github.bhlangonijr.chesslib.move.Move
import com.github.bhlangonijr.chesslib.move.MoveList
import kotlin.math.min

/** Bounded retrospective candidates, never a proof or permission to edit confirmed moves. */
class WorkingPathRepair(private val maxPlies:Int=6,private val maxNodes:Int=300_000) {
    init { require(maxPlies in 1..8 && maxNodes>0) }
    data class Observation(val sequence:Long,val elapsedMs:Long,val reads:List<FloatArray>)
    data class Path(val sans:List<String>,val fen:String,val cost:Double)
    data class Result(val paths:List<Path>,val nodes:Int,val cutoff:Boolean)

    fun search(anchorFen:String,observations:List<Observation>):Result {
        if(observations.isEmpty()) return Result(emptyList(),0,false)
        val targets=observations.last().reads.mapNotNull(WorkingObservationGate::colors).distinct()
        if(targets.isEmpty()) return Result(emptyList(),0,false)
        fun mask(s:String,c:Char):Long { var bits=0L;s.forEachIndexed { i,v->if(v==c) bits=bits or (1L shl (i xor 56)) };return bits }
        val ends=targets.map { mask(it,'W') to mask(it,'b') }
        val board=Board().apply { loadFromFen(anchorFen);isEnableEvents=false }
        val scoring=ScoreTable(observations)
        val path=ArrayList<Move>()
        val positions=mutableListOf(anchorFen)
        val found=ArrayList<Path>()
        var nodes=0;var cutoff=false
        val horizon=maxPlies
        fun reachable(w:Long,b:Long,remaining:Int):Boolean {
            val wt=(remaining+if(board.sideToMove==Side.WHITE) 1 else 0)/2;val bt=remaining-wt
            val wc=if(board.getCastleRight(Side.WHITE)!=CastleRight.NONE) 1 else 0
            val bc=if(board.getCastleRight(Side.BLACK)!=CastleRight.NONE) 1 else 0
            return ends.any { (tw,tb)->
                val wl=java.lang.Long.bitCount(w)-java.lang.Long.bitCount(tw);val bl=java.lang.Long.bitCount(b)-java.lang.Long.bitCount(tb)
                wl in 0..bt && bl in 0..wt && java.lang.Long.bitCount(tw and w.inv())<=wt+wc &&
                    java.lang.Long.bitCount(tb and b.inv())<=bt+bc &&
                    java.lang.Long.bitCount(w and tw.inv())<=wt+wc+wl && java.lang.Long.bitCount(b and tb.inv())<=bt+bc+bl
            }
        }
        fun visit(depth:Int) {
            if(cutoff) return
            if(++nodes>maxNodes) { cutoff=true;return }
            val w=board.getBitboard(Side.WHITE);val b=board.getBitboard(Side.BLACK)
            if(ends.any { it.first==w && it.second==b }) {
                val sans=MoveList(anchorFen).apply { addAll(path) }.toSanArray().toList()
                found+=Path(sans,board.fen,scoring.alignmentCost(positions))
                if(found.size>=512) { cutoff=true;return }
            }
            if(depth==horizon || !reachable(w,b,horizon-depth)) return
            for(move in board.legalMoves()) {
                check(board.doMove(move));path+=move;positions+=board.fen
                visit(depth+1)
                positions.removeAt(positions.lastIndex);path.removeAt(path.lastIndex);board.undoMove()
                if(cutoff) break
            }
        }
        visit(0)
        return Result(found.distinctBy { it.sans }.sortedBy { it.cost },nodes,cutoff)
    }

    companion object {
        /** Do not fill an unobserved gap with piece round trips just to save a
         * mistaken starting hypothesis. A return is eligible only when an
         * actual intermediate full-board observation supports the excursion. */
        fun observedDetours(anchorFen:String,sans:List<String>,observations:List<Observation>):Boolean {
            val board=Board().apply { loadFromFen(anchorFen);isEnableEvents=false }
            val identities=com.github.bhlangonijr.chesslib.Square.entries.filter {
                it!=com.github.bhlangonijr.chesslib.Square.NONE && board.getPiece(it)!=com.github.bhlangonijr.chesslib.Piece.NONE
            }.associateWith { it.ordinal }.toMutableMap()
            val visited=identities.map { (square,id) -> id to mutableMapOf(square to 0) }.toMap()
            val positions=mutableListOf(anchorFen)
            for((index,san) in sans.withIndex()) {
                val move=MoveList(board.fen).apply { loadFromSan(san) }.single()
                val id=identities.remove(move.from) ?: return false
                val prior=visited.getValue(id)[move.to]
                if(prior!=null && (prior+1..index).none { step ->
                    observations.any { cost(positions[step],it.reads)<.25 }
                }) return false
                identities[move.to]=id
                visited.getValue(id)[move.to]=index+1
                val piece=board.getPiece(move.from)
                if(piece in setOf(com.github.bhlangonijr.chesslib.Piece.WHITE_KING,com.github.bhlangonijr.chesslib.Piece.BLACK_KING) &&
                    kotlin.math.abs(move.to.ordinal-move.from.ordinal)==2) {
                    val short=move.to.ordinal>move.from.ordinal
                    val rookFrom=com.github.bhlangonijr.chesslib.Square.entries[move.from.ordinal+if(short) 3 else -4]
                    val rookTo=com.github.bhlangonijr.chesslib.Square.entries[move.from.ordinal+if(short) 1 else -1]
                    val rook=identities.remove(rookFrom) ?: return false
                    identities[rookTo]=rook;visited.getValue(rook)[rookTo]=index+1
                }
                check(board.doMove(move));positions+=board.fen
            }
            return true
        }
        /** A small total color error can still hide one confidently missing
         * piece. One alternative without such a contradiction is sufficient;
         * do not combine squares from different crops into a synthetic board. */
        fun strongConflict(fen:String,reads:List<FloatArray>):Boolean {
            if(reads.isEmpty()) return false
            val colors=HistoricalMoveGraph.colors(fen)
            return reads.all { p -> colors.indices.any { i ->
                val offset=i*13
                val total=(0..12).sumOf { p[offset+it].toDouble() }.coerceAtLeast(1e-12)
                val mass=when(colors[i]) { '.'->p[offset].toDouble();'W'->(1..6).sumOf { p[offset+it].toDouble() };else->(7..12).sumOf { p[offset+it].toDouble() } }
                mass/total<.05
            } }
        }
        /** Bounded color error: a confidently wrong crop cannot accumulate an
         * unbounded log penalty. Each whole crop is an alternative, not a vote. */
        fun cost(fen:String,reads:List<FloatArray>):Double {
            val colors=HistoricalMoveGraph.colors(fen)
            return reads.minOfOrNull { p -> colorCost(colors,p) } ?: 64.0
        }
        internal fun colorCost(colors:String,p:FloatArray):Double =
            colors.indices.sumOf { i ->
                val offset=i*13;val total=(0..12).sumOf { p[offset+it].toDouble() }
                val mass=when(colors[i]) { '.'->p[offset].toDouble();'W'->(1..6).sumOf { p[offset+it].toDouble() };else->(7..12).sumOf { p[offset+it].toDouble() } }
                1.0-mass/total.coerceAtLeast(1e-12)
            }
        fun alignmentCost(positions:List<String>,observations:List<Observation>):Double = ScoreTable(observations).alignmentCost(positions)
    }

    /** Same bounded emission/temporal objective, memoized only inside one
     * immutable historical window. These values never enter a camera tracker. */
    class ScoreTable(private val observations:List<Observation>) {
        private val groups=observations.map { o -> o.reads.map { p -> Array(64) { i ->
            val offset=i*13
            val values=doubleArrayOf(p[offset].toDouble(),(1..6).sumOf { p[offset+it].toDouble() },(7..12).sumOf { p[offset+it].toDouble() })
            val total=values.sum().coerceAtLeast(1e-12)
            DoubleArray(3) { 1.0-values[it]/total }
        } } }
        private val scores=HashMap<String,DoubleArray>()
        private fun costs(fen:String):DoubleArray=scores.getOrPut(fen.substringBefore(' ')) {
            val colors=HistoricalMoveGraph.colors(fen).map { when(it) { '.'->0;'W'->1;else->2 } }
            DoubleArray(observations.size) { index -> groups[index].minOfOrNull { p -> colors.indices.sumOf { p[it][colors[it]] } } ?: 64.0 }
        }
        fun alignmentCost(positions:List<String>):Double {
            val table=positions.map(::costs)
            var previous=DoubleArray(positions.size) { if(it==0) 0.0 else Double.POSITIVE_INFINITY }
            for(frame in observations.indices) {
                var best=Double.POSITIVE_INFINITY
                val next=DoubleArray(positions.size)
                for(i in positions.indices) {
                    best=min(if(i==0) Double.POSITIVE_INFINITY else best+3.0,previous[i])
                    if(i>0) best=min(best,previous[i-1])
                    next[i]=best+min(4.0,table[i][frame])
                }
                previous=next
            }
            return previous.last()+positions.lastIndex*2.0
        }
    }
}
