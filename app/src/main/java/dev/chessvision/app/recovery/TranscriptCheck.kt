package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/** Passive display guard. Never discards observations or prunes the working beam. */
class TranscriptCheck {
    private var last=-1L
    private var start=0L
    private var misses=0
    private var matches=0
    var divergenceMs:Long?=null
        private set

    fun observe(ms:Long,consistent:Boolean?) {
        if(ms<=last) return
        if(ms-last>6000 || consistent==null) { misses=0;matches=0 }
        last=ms
        when(consistent) {
            null -> return
            true -> {
                misses=0
                if(++matches>=2) divergenceMs=null
            }
            false -> {
                matches=0
                if(misses++==0) start=ms
                if(misses>=3 && ms-start>=3000 && divergenceMs==null) divergenceMs=start
            }
        }
    }

    /** A brief exchange may obscure several successive frames. Wait for two
     * clean matches in the same short interval. A persistent alternative board
     * or an unresolved gap must not be erased by a much later transposition. */
    internal class HistoricalGuard {
        private val guard=TranscriptCheck()
        private var unresolved:Long?=null
        private var last=-1L
        private var previous=emptySet<String>()
        private var repeated=emptySet<String>()

        fun accept(ms:Long,consistent:Boolean?,strongMaps:Set<String>):Long? {
            if(ms<=last) return null
            val gap=last>=0 && ms-last>6000
            last=ms
            unresolved?.let { if(gap || ms-it>24000) return it }
            val current=if(consistent==false) strongMaps else emptySet()
            val persistent=!gap && repeated.any { it in current }
            repeated=if(gap) emptySet() else current.intersect(previous)
            previous=current
            guard.observe(ms,consistent)
            unresolved=guard.divergenceMs
            return if(persistent) unresolved else null
        }
        fun finish()=unresolved
    }

    companion object {
        /** Earliest compatible ply preserves repetitions. A single bad
         * frame cannot move the lower bound past the actual game. */
        fun firstConflict(startFen:String,sans:List<String>,frames:List<WorkingHistoryReplay.Frame>,
            checkActive:()->Unit={}):Long? {
            val board=Board().apply { loadFromFen(startFen) }
            val line=MoveList(startFen).apply { if(sans.isNotEmpty()) loadFromSan(sans.joinToString(" ")) }
            val states=mutableListOf(HistoricalMoveGraph.colors(board.fen))
            for(move in line) { check(board.doMove(move));states+=HistoricalMoveGraph.colors(board.fen) }
            val targets=states.map { colors -> IntArray(64) { ".Wb".indexOf(colors[it]) } }
            val guard=HistoricalGuard()
            var minimum=0
            var pending=0
            var last=-1L
            for(f in frames) {
                checkActive()
                if(f.elapsedMs<=last) continue
                if(f.elapsedMs-last>6000) pending=minimum
                last=f.elapsedMs
                val valid=f.inputs.filter(WorkingHistoryReplay::valid)
                val earliest=valid.minOfOrNull { input ->
                    val p=requireNotNull(input.probabilities)
                    val errors=DoubleArray(192)
                    for(i in 0 until 64) {
                        val j=i*13
                        val w=(1..6).sumOf { p[j+it].toDouble() }
                        val b=(7..12).sumOf { p[j+it].toDouble() }
                        val total=(p[j]+w+b).coerceAtLeast(1e-12)
                        errors[3*i]=1-p[j]/total
                        errors[3*i+1]=1-w/total
                        errors[3*i+2]=1-b/total
                    }
                    (minimum..targets.lastIndex).firstOrNull { index ->
                        val target=targets[index]
                        var cost=0.0
                        for(i in 0 until 64) {
                            cost+=errors[i*3+target[i]]
                            if(cost>1.25) break
                        }
                        cost<=1.25
                    } ?: Int.MAX_VALUE
                }
                val consistent=earliest?.let { it!=Int.MAX_VALUE }
                val strong=if(consistent==false) valid.mapNotNull { input ->
                    val p=requireNotNull(input.probabilities)
                    WorkingObservationGate.colors(p)?.takeIf { colors ->
                        WorkingPathRepair.colorCost(colors,p)<=.5
                    }
                }.toSet() else emptySet()
                guard.accept(f.elapsedMs,consistent,strong)?.let { return it }
                if(earliest==null || earliest==Int.MAX_VALUE) pending=minimum
                else {
                    minimum=minOf(pending,earliest)
                    pending=earliest
                }
            }
            return guard.finish() ?: WorkingLineAudit.typeConflict(board.fen,frames)
        }
    }
}
