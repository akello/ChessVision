package dev.chessvision.app.video

/** A changed SAN list and a plausible last position are separate facts.
 * Neither proves the route. Keep legacy DONE rows readable without guessing. */
data class ReplayOutcome(val changed:Boolean, val end:End) {
    enum class End { NO_MOVES, NO_BOARD, GAP, CONFLICT, HISTORY_CONFLICT, MATCH }

    val state get()="$DONE:${if(changed) "CHANGED" else "SAME"}:$end"

    companion object {
        const val DONE="WORKING_REPLAY_DONE"
        fun completed(state:String) = state.substringBefore(':')==DONE
        fun parse(state:String):ReplayOutcome? {
            val fields=state.removeSuffix(":DEEP").substringBefore(":HINT-").split(':')
            if(fields.size!=3 || fields[0]!=DONE || fields[1] !in setOf("CHANGED","SAME")) return null
            val end=End.entries.find { it.name==fields[2] } ?: return null
            return ReplayOutcome(fields[1]=="CHANGED",end)
        }
        fun assess(before:List<String>,after:List<String>,confirmed:Int,lastUsable:Long?,
            lastTime:Long,unresolved:Boolean,historyConflict:Boolean=false) = ReplayOutcome(before!=after,when {
            lastUsable==null -> End.NO_BOARD
            historyConflict -> End.HISTORY_CONFLICT
            after.size<=confirmed -> End.NO_MOVES
            lastTime-lastUsable>3000 -> End.GAP
            unresolved -> End.CONFLICT
            else -> End.MATCH
        })
    }
}
