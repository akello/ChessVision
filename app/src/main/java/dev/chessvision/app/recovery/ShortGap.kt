package dev.chessvision.app.recovery

import dev.chessvision.app.session.GameHistory

/** A fleeting intermediate board followed by a stable two-ply endpoint.
 * Only used inside the ordered historical Lite audit. */
internal class ShortGap {
    data class Bridge(val move:String,val reply:String,val mid:Long,val first:Long)
    private data class Sample(val seq:Long,val ms:Long,val views:List<Pair<String,FloatArray>>) {
        fun endpoint():String? {
            val key=views.firstOrNull()?.first ?: return null
            return key.takeIf { views.size==2 && views.all { it.first==key } &&
                views.any { WorkingPathRepair.colorCost(key,it.second)<=.5 } }
        }
    }
    private var anchor:String?=null
    private val recent=mutableListOf<Sample>()
    private var searches=0
    fun reset() {
        recent.clear()
        anchor=null
    }

    fun observe(frame:RecoveryFrame,fen:String,colors:String,legal:List<String>,seen:Set<String>,
        grouped:Map<String,List<FloatArray>>,lastMatch:Long,pending:String?):Bridge? {
        val prev=recent.lastOrNull()
        if(anchor!=fen || prev!=null && frame.elapsedMs-prev.ms>1500) reset()
        anchor=fen
        if(frame.inputs.size!=2 || frame.inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
            frame.inputs.any { it.source!="archive-lite" && it.source!="video-lite" }) {
            reset()
            return null
        }
        val sample=Sample(frame.sequence,frame.elapsedMs,grouped.flatMap { (key,reads) -> reads.map { key to it } })
        recent.removeAll { it.ms<lastMatch }
        recent+=sample
        if(recent.size>24) { reset();return null }
        val key=sample.endpoint() ?: return null
        if(key in seen || key in legal || colors.indices.count { colors[it]!=key[it] }!=4 ||
            recent.size<3 || searches>=16) return null
        val earlier=recent.firstOrNull { sample.ms-it.ms in 500..6000 && it.endpoint()==key } ?: return null
        if(earlier.ms-lastMatch>6000 || sample.ms-lastMatch>10000) return null

        // Exhaust both depths. Never select a path on a partial search.
        searches++
        val graph=HistoricalMoveGraph(fen,maxGenerated=10000)
        val result=graph.advance(setOf(key),2)
        if(result.status!=HistoricalMoveGraph.Status.ADVANCED || result.states!=1) return null
        val path=graph.commonPrefix()
        if(path.size!=2 || pending!=null && pending!=path.first()) return null
        val midFen=GameHistory.replay(fen,path.first()).fen
        val mid=HistoricalMoveGraph.colors(midFen)
        if(mid in seen || path.any { '=' in it }) return null
        val a=colors.indices.filter { colors[it]!=mid[it] }
        val b=colors.indices.filter { mid[it]!=key[it] }
        if(a.size!=2 || b.size!=2 || a.any { it in b }) return null
        val dest=a.singleOrNull { mid[it]!='.' } ?: return null
        val replyTo=b.singleOrNull { key[it]!='.' } ?: return null
        val endFen=GameHistory.replay(midFen,path.last()).fen
        val arrived=HistoryRecovery.labels(midFen)[dest]
        val answered=HistoryRecovery.labels(endFen)[replyTo]
        fun typed(s:Sample,index:Int,label:Char)=s.views.any { (_,p) ->
            p[index*13+".PNBRQKpnbrqk".indexOf(label)]>.5*(0..12).sumOf { p[index*13+it].toDouble() }
        }
        if(!typed(earlier,dest,arrived) || !typed(sample,dest,arrived) ||
            !typed(earlier,replyTo,answered) && !typed(sample,replyTo,answered)) return null
        val witness=recent.firstOrNull { s ->
            earlier.ms-s.ms in 500..6000 && s.views.size==2 && typed(s,dest,arrived) &&
                s.views.all { (map,p) -> WorkingPathRepair.colorCost(map,p)<=.5 &&
                    (a+b).all { map[it]==mid[it] } && map.indices.count { map[it]!=mid[it] }<=2 } &&
                mid.indices.all { i -> s.views.any { it.first[i]==mid[i] } }
        } ?: return null
        // A competing move, a return, or an intervening settled position
        // invalidates the bridge even if the desired endpoint appears later.
        for(s in recent) {
            for((map,_) in s.views) {
                if(map in legal && map!=mid || map in seen && map!=colors ||
                    s.ms>witness.ms && map==colors || s.ms>=earlier.ms && map==mid ||
                    s.ms<witness.ms && map==key) return null
            }
            val stable=s.endpoint()
            if(stable!=null && stable!=colors && stable!=mid && stable!=key) return null
        }
        return Bridge(path.first(),path.last(),witness.seq,earlier.seq)
    }
}
