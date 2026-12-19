package dev.chessvision.app.session

/** A legal hypothesis kept separate from the confirmed game history. */
data class WorkingPgnCandidate(
    val sans: List<String>,
    val source: String,
    val checkpointPlies: Int,
    val alternatives: Int,
    val analyzedThroughMs: Long,
    val reviewFen:String?=null,
) {
    companion object {
        fun live(startFen:String,sans:List<String>,confirmed:List<String>,alternatives:Int):WorkingPgnCandidate? {
            if(sans.isEmpty() || sans==confirmed) return null
            GameHistory.replay(startFen,sans.joinToString(" "))
            return if(sans.take(confirmed.size)==confirmed)
                WorkingPgnCandidate(sans,"live",0,alternatives,0)
            else WorkingPgnCandidate(sans,"live-independent",0,alternatives,0,startFen)
        }

        // Independent runs are stored newest first. Preserve that order even
        // when a correction removes a large number of spurious moves.
        val presentationOrder=compareByDescending<WorkingPgnCandidate> { it.reviewFen!=null && it.source!="live-independent" }
            .thenByDescending { it.reviewFen==null && (it.source=="replay" || it.source.startsWith("hint-")) }
            .thenByDescending { if(it.reviewFen==null) it.sans.size else 0 }
            .thenByDescending { if(it.reviewFen==null) it.checkpointPlies else 0 }
            .thenByDescending { if(it.reviewFen==null) it.analyzedThroughMs else 0L }
    }
}
