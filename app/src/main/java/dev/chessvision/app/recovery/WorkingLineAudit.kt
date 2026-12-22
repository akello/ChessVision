package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/** Only ranks revisable hypotheses. A crop is an alternative for a whole
 * exposure, never an additional vote or a source of individual squares. */
internal object WorkingLineAudit {
    private const val LABELS=".PNBRQKpnbrqk"

    class Cost(reads:List<FloatArray>) {
        private val views=reads.map { p ->
            DoubleArray(832).also { cost ->
                for(i in 0 until 64) {
                    val j=i*13
                    val w=(1..6).sumOf { p[j+it].toDouble() }
                    val b=(7..12).sumOf { p[j+it].toDouble() }
                    val total=(p[j]+w+b).coerceAtLeast(1e-12)
                    cost[j]=1-p[j]/total
                    for(t in 1..12) {
                        val group=if(t<=6) w else b
                        // Type can break a colour tie, but cannot outweigh
                        // a clear source/destination occupancy change.
                        cost[j+t]=1-group/total+.25*(group-p[j+t])/total
                    }
                }
            }
        }
        fun cost(fen:String):Double {
            val labels=HistoryRecovery.labels(fen)
            return views.minOf { view ->
                labels.indices.sumOf { view[it*13+LABELS.indexOf(labels[it])] }
            }.coerceAtMost(5.0)
        }
    }

    /** A material substitution on two same-colour squares can leave the
     * occupancy map identical. Require repeated agreement across views. */
    fun typeConflict(fen:String,frames:List<WorkingHistoryReplay.Frame>):Long? {
        val labels=HistoryRecovery.labels(fen)
        val colors=HistoricalMoveGraph.colors(fen)
        var prior=emptySet<Int>()
        var at=-1L
        for(f in frames.asReversed()) {
            if(frames.last().elapsedMs-f.elapsedMs>6000) break
            val reads=f.inputs.filter(WorkingHistoryReplay::valid).mapNotNull { it.probabilities }
                .filter { WorkingObservationGate.colors(it)==colors }
            if(reads.isEmpty()) continue
            val wrong=labels.indices.filter { i -> labels[i]!='.' && reads.all { p ->
                val j=i*13
                val total=(0..12).sumOf { p[j+it].toDouble() }
                val expected=LABELS.indexOf(labels[i])
                (1..12).any { it!=expected && p[j+it]>.95*total }
            } }.toSet()
            if(wrong.size<2) return null
            if(at-f.elapsedMs>=500 && prior.intersect(wrong).size>=2) return f.elapsedMs
            if(at<0 || prior.intersect(wrong).size<2) { prior=wrong;at=f.elapsedMs }
        }
        return null
    }

    /** A reversible excursion returns to the same board, turn and rights.
     * Keep it only with chronological observations of its intermediate
     * positions. Do not use two crops or one timestamp as two moves. */
    fun withoutUnseenCycles(start:String,line:List<String>,protected:Int,
        frames:List<WorkingHistoryReplay.Frame>):List<String> {
        if(line.size-protected<4) return line
        val moves=MoveList(start).apply { loadFromSan(line.joinToString(" ")) }
        val board=Board().apply { loadFromFen(start);isEnableEvents=false }
        val states=mutableListOf(board.fen)
        for(move in moves) { check(board.doMove(move));states+=board.fen }
        val seen=mutableMapOf<String,Int>()
        val kept=mutableListOf<Int>()
        val evidence by lazy {
            frames.map { frame ->
                frame.elapsedMs to frame.inputs.filter(WorkingHistoryReplay::valid).mapNotNull { input ->
                    val p=input.probabilities ?: return@mapNotNull null
                    WorkingObservationGate.colors(p)?.takeIf { WorkingPathRepair.colorCost(it,p)<=.5 }
                }.toSet()
            }
        }
        var used=-1L
        for(i in states.indices) {
            if(i>0) kept+=i
            if(i<protected) continue
            val key=states[i].substringBeforeLast(' ').substringBeforeLast(' ')
            val first=seen[key]
            if(first!=null) {
                var time=used
                val witnessed=kept.filter { it>first }.all { j ->
                    val map=HistoricalMoveGraph.colors(states[j])
                    val next=evidence.firstOrNull { it.first>time && map in it.second }
                    if(next!=null) time=next.first
                    next!=null
                }
                if(!witnessed) {
                    kept.removeAll { it>first }
                    seen.entries.removeAll { it.value>first }
                    continue
                }
                used=time
            }
            seen[key]=i
        }
        return kept.map { line[it-1] }
    }
}
