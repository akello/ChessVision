package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/** Display-only alignment. Every link uses a measured image of this board.
 * Maximize the number of different plies in temporal order, then image fit. */
internal class MovePhotoIndex<T>(start:String,sans:List<String>) {
    private data class Hit<T>(val time:Long,val ply:Int,val image:T,val quality:Double)
    private data class Chain<T>(val hit:Hit<T>,val before:Chain<T>?,val count:Int,val quality:Double)
    private val hits=mutableListOf<Hit<T>>()
    private val positions=buildList {
        val board=Board().apply { loadFromFen(start) }
        add(board.fen)
        if(sans.isNotEmpty()) for(move in MoveList(start).apply { loadFromSan(sans.joinToString(" ")) }) {
            check(board.doMove(move));add(board.fen)
        }
    }
    private val maps=positions.map { HistoricalMoveGraph.colors(it) }
    private val byMap=positions.indices.groupBy { maps[it] }
    fun offer(time:Long,image:T,read:FloatArray,lite:Boolean,jpeg:Boolean=false) {
        val colors=WorkingObservationGate.colors(read) ?: return
        val plies=byMap[colors] ?: return
        val cost=WorkingPathRepair.cost(positions[plies.first()],listOf(read))
        if(cost>1.25) return
        val quality=(if(lite) 2.0 else 1.0)+(if(jpeg) 1.0 else 0.0)-cost
        for(ply in plies) hits+=Hit(time,ply,image,quality)
    }

    fun resolve():Map<Int,T> {
        val best=arrayOfNulls<Chain<T>>(positions.size)
        val order=compareBy<Chain<T>> { it.count }.thenBy { it.quality }
        // Descending ply at equal times prevents two crops of one frame from
        // representing two moves. A repeated board needs an intervening photo.
        for(hit in hits.sortedWith(compareBy<Hit<T>> { it.time }.thenByDescending { it.ply })) {
            val prior=(0 until hit.ply).asSequence().mapNotNull { best[it] }
                .filter { maps[it.hit.ply]!=maps[hit.ply] }
                .maxWithOrNull(order)
            val chain=Chain(hit,prior,1+(prior?.count ?: 0),hit.quality+(prior?.quality ?: 0.0))
            val current=best[hit.ply]
            if(current==null || order.compare(chain,current)>0) best[hit.ply]=chain
        }
        val end=best.filterNotNull().maxWithOrNull(order)
        return generateSequence(end) { it.before }.associate { it.hit.ply to it.hit.image }
    }
}
