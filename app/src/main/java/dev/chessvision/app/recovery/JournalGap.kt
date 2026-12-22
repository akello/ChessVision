package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory

/** A complete camera checkpoint can constrain noisy Lite views. Each
 * transition must independently be visible twice, in chronological order.
 * No interpolation of missing probabilities or access to the working PGN. */
internal object JournalGap {
    data class Extension(val steps:List<ObservedPrefix.Step>,val lastMs:Long,val result:String?)

    private fun keys(f:RecoveryFrame):Set<String> =
        (f.encodedInputs?.let(EvidenceCodec::decode) ?: f.inputs)
            .filter(WorkingHistoryReplay::valid).mapNotNull { input ->
                val p=input.probabilities ?: return@mapNotNull null
                WorkingObservationGate.colors(p)?.takeIf { WorkingPathRepair.colorCost(it,p)<=.5 }
            }.toSet()

    private fun views(f:RecoveryFrame,delta:List<Int> = emptyList()):List<String> {
        if(f.inputs.size!=2 || f.inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
            f.inputs.any { !WorkingHistoryReplay.valid(it) || it.source !in setOf("video-lite","archive-lite") })
            return emptyList()
        return f.inputs.map { input ->
            val p=input.probabilities ?: return emptyList()
            val map=WorkingObservationGate.colors(p) ?: return emptyList()
            // The original checkpoint covers stationary cells. Require
            // positive, high-confidence evidence for every changed cell.
            if(WorkingPathRepair.colorCost(map,p)>1.0) return emptyList()
            for(i in delta) {
                val group=when(map[i]) { '.' -> 0..0; 'W' -> 1..6; else -> 7..12 }
                val sum=(0..12).sumOf { p[i*13+it].toDouble() }
                if(group.sumOf { p[i*13+it].toDouble() }<.9*sum) return emptyList()
            }
            map
        }
    }

    private fun changed(before:String,after:String)=before.indices.filter { before[it]!=after[it] }

    private fun successors(fen:String):Set<String> {
        val board=Board().apply { loadFromFen(fen) }
        return board.legalMoves().mapTo(mutableSetOf()) { move ->
            check(board.doMove(move))
            val colors=HistoricalMoveGraph.colors(board.fen)
            board.undoMove()
            colors
        }
    }

    private fun pair(samples:List<RecoveryFrame>,expected:String,delta:List<Int>,
        after:Long,until:Long):Pair<RecoveryFrame,RecoveryFrame>? {
        var first:RecoveryFrame?=null
        for(sample in samples) {
            if(sample.elapsedMs<=after || sample.elapsedMs>until) continue
            val maps=views(sample,delta)
            if(maps.isEmpty() || maps.any { map ->
                    delta.any { map[it]!=expected[it] } || changed(map,expected).size>3
                }) continue
            // Only one unchanged field may be missing in both views. It
            // must be present in the independent whole-board checkpoint.
            val hidden=expected.indices.filter { i -> maps.none { it[i]==expected[i] } }
            if(hidden.size>1 || hidden.any { i -> expected[i]=='.' || maps.any { it[i]!='.' } }) continue
            val a=first
            if(a==null || sample.elapsedMs-a.elapsedMs>4500) first=sample
            else if(sample.elapsedMs-a.elapsedMs>=500) return a to sample
        }
        return null
    }

    /** A local sample alone cannot prove mate. Require the closed journal
     * through its last row, a separate full camera checkpoint, then a
     * continuous tail witnessing the mating move and both kings. */
    private fun mate(fen:String,previous:String,checkpoint:RecoveryFrame,
        samples:List<RecoveryFrame>,journal:List<RecoveryFrame>):String? {
        val end=journal.last().elapsedMs
        if(end-checkpoint.elapsedMs<1000 || end-samples.last().elapsedMs !in 0..750) return null
        val board=Board().apply { loadFromFen(fen) }
        if(!board.isMated || board.legalMoves().isNotEmpty()) return null
        val labels=HistoryRecovery.labels(fen)
        val colors=HistoricalMoveGraph.colors(fen)
        val delta=changed(previous,colors)
        val to=delta.singleOrNull { colors[it]!='.' } ?: return null
        val replies=(checkpoint.encodedInputs?.let(EvidenceCodec::decode) ?: checkpoint.inputs)
            .filter(WorkingHistoryReplay::valid).distinctBy { it.pieceInput }.mapNotNull { it.probabilities }
            .filter { WorkingObservationGate.colors(it)==colors && WorkingPathRepair.colorCost(colors,it)<=.5 }
        val label=".PNBRQKpnbrqk".indexOf(labels[to])
        if(replies.size<2 || replies.none { p ->
                p[13*to+label]>.5*(0..12).sumOf { p[13*to+it].toDouble() }
            }) return null
        val tail=samples.filter { it.elapsedMs>checkpoint.elapsedMs }
        if(checkpoint.sequence>=journal.last().sequence) return null
        if(tail.size<3 || tail.first().elapsedMs-checkpoint.elapsedMs>1500 ||
            tail.zipWithNext().any { (a,b) -> b.elapsedMs-a.elapsedMs>1500 }) return null
        val missing=mutableSetOf<Int>()
        for(f in tail) {
            val maps=views(f,delta)
            if(maps.isEmpty() || maps.any { map -> changed(map,colors).size>3 ||
                    delta.any { map[it]!=colors[it] } }) return null
            for(i in colors.indices) if(maps.none { it[i]==colors[i] }) {
                if(colors[i]=='.' || maps.any { it[i]!='.' }) return null
                missing+=i
            }
        }
        if(missing.size>1) return null
        val critical=delta+missing+labels.indices.filter { labels[it].uppercaseChar()=='K' }
        for(row in journal.takeLastWhile { it.elapsedMs>checkpoint.elapsedMs }) {
            val maps=(row.encodedInputs?.let(EvidenceCodec::decode) ?: row.inputs)
                .filter(WorkingHistoryReplay::valid).mapNotNull { it.probabilities?.let(WorkingObservationGate::colors) }
            if(maps.none { map -> critical.all { map[it]==colors[it] } && changed(map,colors).size<=1 })
                return null
            // An isolated stationary error is admissible only if both
            // independent neighbouring Lite exposures contradict it.
            for(map in keys(row)) {
                if(map==colors) continue
                val i=changed(map,colors).singleOrNull() ?: return null
                if(i in critical) return null
                val nearby=tail.filter { f ->
                    kotlin.math.abs(f.elapsedMs-row.elapsedMs) in 100..2000 &&
                        views(f,delta).let { pair -> pair.size==2 && pair.all { it[i]==colors[i] } }
                }
                if(nearby.size<2 || nearby.last().elapsedMs-nearby.first().elapsedMs<500) return null
            }
        }
        return if(board.sideToMove==Side.BLACK) "1-0" else "0-1"
    }

    /** Only start at a genuine timeout with a settled anchor. Never step
     * past a disputed observation in the main chronological scan. */
    fun recover(fen:String,atMs:Long,timeline:List<RecoveryFrame>,journal:List<RecoveryFrame>,
        mediaAt:(RecoveryFrame)->Boolean,seen:Set<String>):Extension? {
        val initial=HistoricalMoveGraph.colors(fen)
        val anchor=journal.lastOrNull { it.elapsedMs<=atMs } ?: return null
        if(atMs-anchor.elapsedMs>3000 || initial !in keys(anchor)) return null
        val accepted=mutableListOf<ObservedPrefix.Step>()
        var current=fen
        var after=atMs
        val visited=seen.toMutableSet()
        val samples=timeline.dropWhile { it.elapsedMs<=atMs }.takeWhile(mediaAt)
        if(samples.isEmpty() || samples.first().elapsedMs-atMs>1500) return null
        val end=samples.last().elapsedMs
        var attempts=0
        var resultText:String?=null
        for(row in journal) {
            if(row.elapsedMs<=after) continue
            if(row.elapsedMs>end || row.elapsedMs-after>12000 || accepted.size>=6) break
            val before=HistoricalMoveGraph.colors(current)
            val maps=keys(row)
            if(maps.any { it!=before && it in visited }) break
            val candidates=maps-before
            if(candidates.isEmpty()) continue
            if(++attempts>8) break
            val graph=HistoricalMoveGraph(current,maxGenerated=10000)
            val result=graph.advance(candidates,2)
            if(result.status==HistoricalMoveGraph.Status.NO_MATCH) continue
            if(result.status!=HistoricalMoveGraph.Status.ADVANCED || result.states!=1 || before in maps) break
            val line=graph.commonPrefix()
            if(line.isEmpty() || line.any { '=' in it } || accepted.size+line.size>6) break
            val path=line.runningFold(current) { pos,san -> GameHistory.replay(pos,san).fen }
            val colors=path.map(HistoricalMoveGraph::colors)
            val delta=changed(before,colors.last())
            if(colors.last() !in candidates || delta.size!=line.size*2 || colors.drop(1).any { it in visited } ||
                colors.zipWithNext().any { (a,b) -> changed(a,b).size!=2 }) break
            val local=samples.filter { it.elapsedMs>after && it.elapsedMs<=row.elapsedMs+1500 }
            if(local.isEmpty() || local.first().elapsedMs-after>1500 ||
                local.zipWithNext().any { (a,b) -> b.elapsedMs-a.elapsedMs>1500 }) break
            var since=after
            val block=mutableListOf<ObservedPrefix.Step>()
            for((i,san) in line.withIndex()) {
                val (a,b)=pair(local,colors[i+1],delta,since,row.elapsedMs+1500) ?: break
                if(a.elapsedMs-since>6000 || b.elapsedMs-after>12000 ||
                    listOf(a,b).any { kotlin.math.abs(it.elapsedMs-row.elapsedMs)<100 }) break
                block+=ObservedPrefix.Step(san,a.sequence,b.sequence,checkpoint=row.sequence)
                since=b.elapsedMs
            }
            if(block.size!=line.size || kotlin.math.abs(row.elapsedMs-since)>4500) break
            // Reject a chronological contradiction, including a takeback.
            var reached=0
            var conflict=false
            val alternatives=path.dropLast(1).flatMap { successors(it) }.toSet()-colors.toSet()
            for(f in local) {
                if(f.elapsedMs>maxOf(since,row.elapsedMs)) break
                val reads=keys(f)
                val strong=reads.filter { it in colors || it in visited }
                if(reads.any { it in alternatives } ||
                    strong.any { colors.indexOf(it)<reached || colors.indexOf(it)>reached+1 } ||
                    views(f).let { it.size==2 && it[0]==it[1] && it[0] !in colors }) {
                    conflict=true
                    break
                }
                if(reached<block.size && f.sequence>=block[reached].first) reached++
            }
            if(conflict) break
            accepted+=block
            visited+=colors
            current=path.last()
            after=maxOf(row.elapsedMs,since)
            if(line.last().endsWith("#")) {
                if(row.elapsedMs-since>=500)
                    resultText=mate(current,colors[colors.lastIndex-1],row,samples,journal)
                break
            }
        }
        return if(accepted.isEmpty()) null else Extension(accepted,after,resultText)
    }
}
