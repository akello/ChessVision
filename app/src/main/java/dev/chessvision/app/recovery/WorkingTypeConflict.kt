package dev.chessvision.app.recovery

/** A surplus detection can favour a longer history that both invents a piece
 * and swaps others. Compare only the changed squares, never raw types of
 * unrelated stationary pieces. A real move to an empty square has a source. */
internal class WorkingTypeConflict(incumbent:String,private val reads:List<FloatArray>) {
    private val before=HistoryRecovery.labels(incumbent)
    private val colors=HistoricalMoveGraph.colors(incumbent)

    fun unsupported(fen:String,afterColors:String):Boolean {
        var extra=-1
        for(i in colors.indices) if(colors[i]!=afterColors[i]) {
            if(extra>=0 || colors[i]!='.') return false
            extra=i
        }
        if(extra<0 || reads.isEmpty()) return false
        val after=HistoryRecovery.labels(fen)
        val swapped=before.indices.filter { it!=extra && colors[it]==afterColors[extra] && before[it]!=after[it] }
        if(swapped.isEmpty()) return false
        return reads.all { p ->
            fun contradicts(i:Int):Boolean {
                val offset=13*i
                val range=if(after[i].isUpperCase()) 1..6 else 7..12
                val total=(0..12).sumOf { p[offset+it].toDouble() }
                val label=".PNBRQKpnbrqk".indexOf(after[i])
                return total>0 && range.any { it!=label && p[offset+it]>=.95*total }
            }
            contradicts(extra) && swapped.any(::contradicts)
        }
    }
}
