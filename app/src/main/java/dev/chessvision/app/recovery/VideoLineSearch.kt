package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.GameHistory

/** Independent video hypothesis. Never use as the basis of a confirmed edit. */
internal object VideoLineSearch {
    data class Choice(val fen:String,val sans:List<String>,val score:Double,val lastCost:Double=Double.NaN)
    private fun choice(start:String,fen:String,beam:SpeculativeMoveBeam,prefix:List<String>):Choice {
        // Occupancy alone cannot distinguish pieces of one colour at setup.
        // Only sustained downstream improvement can justify a different start.
        return Choice(fen,prefix+beam.best(),beam.pathScore-if(fen==start) 0.0 else 12.0)
    }

    /** Same legal search as the first video pass, advanced once per JPEG. */
    class Incremental(private val start:String) {
        private val beams=starts(start).associateWith {
            SpeculativeMoveBeam(it,width=16,protectDepths=false,allowRollback=false,offlineFit=true)
        }
        private var last=-1L
        private var count=0
        fun offer(ms:Long,p:FloatArray):Choice? {
            if(ms<=last || p.size!=832 || p.any { !it.isFinite() || it<0 }) return null
            last=ms
            for(beam in beams.values) beam.observeAlternatives(listOf(p))
            if(++count<3) return null
            val winner=beams.map { (fen,beam) ->
                choice(start,fen,beam,emptyList())
            }.maxBy { it.score }
            val cost=WorkingPathRepair.cost(beams.getValue(winner.fen).bestFen(),listOf(p))
            return winner.copy(lastCost=cost)
        }
    }

    fun solve(startFen:String,frames:List<WorkingHistoryReplay.Frame>,checkActive:()->Unit,
        prefix:List<String> = emptyList(),width:Int=16,bridge:Boolean=false,tick:(Long)->Unit):Choice {
        val samples=frames.mapNotNull { f ->
            val reads=f.inputs.filter { it.source=="video-lite" && WorkingHistoryReplay.valid(it) }
            reads.mapNotNull { it.probabilities }.takeIf { it.isNotEmpty() }?.let { f.elapsedMs to it }
        }
        require(samples.size>=3 || prefix.isNotEmpty() && samples.isNotEmpty()) { "Слишком мало кадров с найденной доской" }
        return starts(startFen).mapNotNull { fen ->
            val position=try { GameHistory.replay(fen,prefix.joinToString(" ")).fen }
                catch(_:Exception) { return@mapNotNull null }
            val beam=SpeculativeMoveBeam(position,width=width,protectDepths=false,allowRollback=false,offlineFit=true)
            for((ms,reads) in samples) {
                checkActive()
                if(bridge && WorkingPathRepair.cost(beam.bestFen(),reads)>1.25) {
                    // A reply may already be present. Only add complete legal
                    // pairs ending on a measured occupancy map.
                    val anchor=beam.bestFen()
                    val result=WorkingPathRepair(maxPlies=2,maxNodes=10000).search(anchor,
                        listOf(WorkingPathRepair.Observation(ms,ms,reads)))
                    val pairs=if(result.cutoff) emptyList() else result.paths.filter {
                        it.sans.size==2 && WorkingPathRepair.cost(it.fen,reads)<.25
                    }
                    beam.observeHistoricalAlternatives(reads,pairs)
                } else beam.observeAlternatives(reads)
                tick(ms)
            }
            val raw=choice(startFen,fen,beam,prefix)
            raw.copy(sans=WorkingLineAudit.withoutUnseenCycles(fen,raw.sans,prefix.size,frames))
        }.maxBy { it.score }
    }

    fun setupWarning(original:String,candidate:String?):String? {
        if(original!=BayesianMoveTracker.START_FEN || candidate==null) return null
        val pieces=when(starts(original).indexOf(candidate)) {
            1 -> "белый слон на b1, конь на c1"
            2 -> "белый конь на f1, слон на g1"
            3 -> "чёрный слон на b8, конь на c8"
            4 -> "чёрный конь на f8, слон на g8"
            else -> return null
        }
        return "Возможна ошибка расстановки. По видео в начале партии $pieces. Этот вариант сохранён отдельно."
    }

    fun starts(fen:String):List<String> {
        if(fen!=BayesianMoveTracker.START_FEN) return listOf(fen)
        return listOf(fen)+listOf("RNB","BNR","rnb","bnr").map { group ->
            fen.replace(group,if(group.first().lowercaseChar()=='r') "${group[0]}${group[2]}${group[1]}"
                else "${group[1]}${group[0]}${group[2]}")
        }
    }
}
