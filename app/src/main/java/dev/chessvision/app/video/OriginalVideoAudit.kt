package dev.chessvision.app.video

import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.GameHistory
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/** Conservative independent audit of ALL original rows. Contradictory paired
 * checkpoints are not erased by a better-looking video interpretation. */
object OriginalVideoAudit {
    data class Rejection(val first:EvidenceRef,val last:EvidenceRef,val fromPly:Int,val throughPly:Int,val nodes:Int)
    data class Audit(val accepted:Boolean,val reason:String,val rejected:List<Rejection> = emptyList())
    fun check(startFen:String,sans:List<String>,frames:Sequence<RecoveryFrame>) = audit(startFen,sans,frames).accepted
    fun audit(startFen:String,sans:List<String>,frames:Sequence<RecoveryFrame>,maxNodes:Int=300_000,maxMillis:Long=1200):Audit {
        require(maxNodes>0 && maxMillis>0)
        val moves=MoveList(startFen).apply { if(sans.isNotEmpty()) loadFromSan(sans.joinToString(" ")) }
        require(moves.toSanArray().toList()==sans)
        val board=Board().apply { loadFromFen(startFen) }
        val fens=mutableListOf<String>()
        val keys=(0..moves.size).map { n ->
            if(n>0) require(moves[n-1] in board.legalMoves() && board.doMove(moves[n-1]))
            val labels=HistoryRecovery.labels(board.fen)
            fens+=board.fen
            val groups=labels.map { when { it=='.' -> '.';it.isUpperCase() -> 'W';else -> 'b' } }.joinToString("")
            minOf(groups,groups.reversed())
        }
        val solver=HistoryRecovery()
        val recent=java.util.ArrayDeque<RecoveryFrame>()
        var previousKey:String?=null
        var possible=setOf(0)
        val rejected=mutableListOf<Rejection>()
        val cache=HistoryRecovery.InputCache()
        for(frame in frames) {
            val key=solver.endpointKey(frame)
            val previous=recent.peekLast()
            if(key==null || key!=previousKey || previous==null || frame.runId!=previous.runId ||
                frame.sequence!=previous.sequence+1 || frame.imageTimestampNs<=previous.imageTimestampNs ||
                frame.elapsedMs-previous.elapsedMs !in 1..3000) recent.clear()
            previousKey=key
            if(key==null) continue
            while(recent.isNotEmpty() && frame.elapsedMs-recent.first.elapsedMs>3000) recent.removeFirst()
            if(recent.any { frame.elapsedMs-it.elapsedMs>=500 }) {
                val following=keys.indices.filter { i -> keys[i]==key && possible.any { it<=i } }.toSet()
                if(following.isEmpty()) {
                    // No guessed camera↔video clock offset. Check EVERY remaining video
                    // position, not a convenient nearby anchor. Reject an old observation
                    // only when its COLOR map is unreachable within six plies from all
                    // these positions. One reachable map or one cutoff keeps the dispute.
                    val began=System.nanoTime();var nodes=0
                    val evidence=recent.toList()+frame
                    val from=possible.min()
                    for(index in from..fens.lastIndex) {
                        val remaining=maxMillis-(System.nanoTime()-began)/1_000_000
                        if(remaining<=0 || nodes>=maxNodes) return Audit(false,"ORIGINAL_BUDGET_EXHAUSTED",rejected)
                        val proof=HistoryRecovery(maxNodes=maxNodes-nodes,maxMillis=remaining,inputCache=cache).colorReachability(fens[index],evidence)
                        nodes+=proof.nodes
                        if(proof.status=="BUDGET_EXHAUSTED" || (System.nanoTime()-began)/1_000_000>=maxMillis)
                            return Audit(false,"ORIGINAL_BUDGET_EXHAUSTED",rejected)
                        if(proof.colorPaths!=0) return Audit(false,"ORIGINAL_CONFLICT",rejected)
                    }
                    rejected+=Rejection(EvidenceRef(evidence.first().runId,evidence.first().sequence),EvidenceRef(frame.runId,frame.sequence),from,fens.lastIndex,nodes)
                } else possible=following
            }
            recent.addLast(frame)
            while(recent.size>512) recent.removeFirst()
        }
        return Audit(true,"CONSISTENT",rejected)
    }
}
