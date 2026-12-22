package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import dev.chessvision.app.session.GameHistory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.math.ln

/**
 * Revisable working transcript for settled frames. It deliberately allows
 * imperfect model evidence, but its output is NEVER a confirmed PGN. Every
 * input must also be retained in the journal for later wider replay.
 */
class SpeculativeMoveBeam(private val startFen: String, private val width: Int = 256,
    private val maxGenerated: Int = 100_000, private val protectDepths: Boolean = true,
    private val allowRollback: Boolean = true, private val offlineFit:Boolean=false) {
    init { require(width > 1 && maxGenerated > width) }
    internal data class Candidate(val fen: String, val sans: List<String>, val score: Double)
    private data class Transition(val fen:String,val san:String)
    private val transitions=object:LinkedHashMap<String,List<Transition>>(256,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,List<Transition>>?)=size>2048
    }
    private fun successors(fen:String):List<Transition> = transitions.getOrPut(fen) {
        val board=Board().apply { loadFromFen(fen);isEnableEvents=false }
        board.legalMoves().map { move ->
            val san=MoveList(fen).apply { add(move) }.toSanArray().single()
            check(board.doMove(move));val next=board.fen;board.undoMove()
            Transition(next,san)
        }
    }
    private var candidates = listOf(Candidate(startFen, emptyList(), 0.0))

    private data class Anchor(val sequence:Long,val fen:String,val sans:List<String>)
    private val observations=ArrayDeque<WorkingPathRepair.Observation>()
    private val anchors=ArrayDeque<Anchor>()
    private var sequence=0L
    private var badFrames=0
    private var singleConflictFrames=0
    private var lastSingleConflictAttempt=0L
    private var lastAttempt=0L
    private var lastTargets=emptySet<String>()
    private var suppliedFrame=false
    private var anchorVoteSequence=-1L
    private var anchorVoteSans=emptyList<String>()
    private var anchorVotes=0
    /** Retain the original chronological context, including frames omitted by
     * the live scheduling gate. Historical reads never become fresh votes. */
    private var lastCaptureMs:Long?=null
    private var consecutiveCaptures=false
    fun retainObservation(reads:List<FloatArray>,captureMs:Long?=null) {
        val previous=lastCaptureMs
        lastCaptureMs=null
        consecutiveCaptures=false
        if(!allowRollback || reads.isEmpty() || reads.any { it.size!=832 || it.any { v->!v.isFinite() || v<0 } }) return
        lastCaptureMs=captureMs
        consecutiveCaptures=previous!=null && captureMs!=null && captureMs-previous in 500..6000
        suppliedFrame=true
        val distinct=reads.fold(mutableListOf<FloatArray>()) { out,p ->
            if(out.none { it.contentEquals(p) }) out+=p.copyOf()
            out
        }.take(4)
        observations.addLast(WorkingPathRepair.Observation(++sequence,sequence,distinct))
        while(observations.size>192) observations.removeFirst()
        while(anchors.isNotEmpty() && anchors.first().sequence<observations.first().sequence-1) anchors.removeFirst()
        rememberAnchor(reads)
    }
    /** A scheduling skip may hide two good, consecutive readings while a
     * previous repair is still catching up. Rewind the working history
     * only. Do not feed either reading to the live tracker again. */
    fun repairSkipped():Step? {
        if(!consecutiveCaptures || rollbacks==0 || badFrames<2 || observations.size<2 ||
            sequence-lastAttempt<3 || !suppliedFrame) return null
        val pair=observations.takeLast(2)
        if(pair.any { WorkingPathRepair.cost(bestFen(),it.reads)<=1.25 }) return null
        fun maps(o:WorkingPathRepair.Observation)=o.reads.mapNotNull { p ->
            WorkingObservationGate.colors(p)?.takeIf { WorkingPathRepair.colorCost(it,p)<=.75 }
        }.toSet()
        val supported=maps(pair.first()).intersect(maps(pair.last())).singleOrNull() ?: return null
        lastAttempt=sequence
        if(!attemptRepair(supported)) return null
        return Step(Status.UPDATED,candidates.size,best())
    }

    private fun rememberAnchor(reads:List<FloatArray>) {
        if(WorkingPathRepair.cost(bestFen(),reads)>1.25 || anchorVoteSequence==sequence) return
        anchorVotes=if(anchorVoteSans==best() && sequence-anchorVoteSequence<=12) anchorVotes+1 else 1
        anchorVoteSequence=sequence;anchorVoteSans=best()
        if(anchorVotes<2) return
        if(anchors.lastOrNull()?.sans==best()) anchors.removeLast()
        anchors.addLast(Anchor(sequence,bestFen(),best()))
        while(anchors.size>16) anchors.removeFirst()
    }
    var repairStartSequence:Long?=null
        private set
    var repairDiagnostic=""
        private set
    var rollbacks=0
        private set
    var lastRollbackFrom:Int?=null
        private set

    enum class Status { UPDATED, NO_OBSERVATION, BUDGET_EXHAUSTED }
    data class Step(val status: Status, val alternatives: Int, val provisionalSans: List<String>)

    internal var pathScore=0.0
        private set
    fun best(): List<String> = candidates.first().sans
    fun bestFen(): String = candidates.first().fen
    internal fun finishLine(sans:List<String>) {
        if(sans==best()) return
        val fen=GameHistory.replay(startFen,sans.joinToString(" ")).fen
        candidates=listOf(Candidate(fen,sans,0.0))
        anchors.clear()
        anchorVotes=0
    }
    fun alternativeCount(): Int = candidates.size

    // Candidates and their SAN lists are immutable. Keep no images, mutable
    // search tables or camera state in deferred snapshots.
    internal fun branches():List<Candidate> = candidates

    private var reviewSteps=0
    internal fun withHistoricalReview(reviewed:List<Candidate>):SpeculativeMoveBeam {
        require(reviewed.isNotEmpty())
        val result=SpeculativeMoveBeam(startFen,width,maxGenerated,protectDepths,allowRollback,offlineFit)
        // Temporary damping for correlated Nano errors, never a permanent
        // anchor. A restarted camera returns to the normal scoring policy.
        result.reviewSteps=8
        // A finite advantage of two strong square observations. The old
        // leader remains available, and subsequent frames can reverse this.
        val retained=candidates.map { it.copy(score=it.score+2*ln(1e-6)) }
        result.candidates=(reviewed.take(width/2)+retained).sortedByDescending { it.score }
            .distinctBy { it.sans }.take(width)
        result.sequence=sequence
        result.observations.addAll(observations)
        result.anchors.addAll(anchors)
        result.rollbacks=rollbacks
        return result
    }

    /** A committed legal prefix is stronger than every speculative score.
     * Preserve compatible tails and their distinct SAN histories only. */
    fun rebase(confirmed: List<String>, confirmedFen: String): SpeculativeMoveBeam {
        require(GameHistory.replay(startFen, confirmed.joinToString(" ")).fen == confirmedFen)
        val rebased = SpeculativeMoveBeam(confirmedFen, width, maxGenerated, protectDepths,allowRollback)
        val compatible = candidates.filter { candidate ->
            candidate.sans.size >= confirmed.size && candidate.sans.take(confirmed.size) == confirmed
        }.map { candidate -> candidate.copy(sans = candidate.sans.drop(confirmed.size)) }
        if (compatible.isNotEmpty()) {
            val top = compatible.maxOf { it.score }
            rebased.candidates = compatible.map { it.copy(score = it.score - top) }
                .sortedByDescending { it.score }.take(width)
        }
        return rebased
    }

    /** Bounded checkpoint of the whole working frontier. The original frame
     * probabilities stay in the immutable journal for a wider replay. */
    fun checkpoint(): ByteArray = ByteArrayOutputStream().let { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(2)
            out.writeUTF(startFen)
            out.writeInt(candidates.size)
            for (candidate in candidates) {
                out.writeUTF(candidate.fen)
                out.writeInt(candidate.sans.size)
                candidate.sans.forEach(out::writeUTF)
                out.writeDouble(candidate.score)
            }
            out.writeLong(sequence);out.writeInt(rollbacks);out.writeInt(badFrames);out.writeLong(lastAttempt)
            out.writeInt(anchors.size)
            anchors.forEach { a -> out.writeLong(a.sequence);out.writeUTF(a.fen);out.writeInt(a.sans.size);a.sans.forEach(out::writeUTF) }
            out.writeInt(observations.size)
            observations.forEach { o ->
                out.writeLong(o.sequence);out.writeInt(o.reads.size);o.reads.forEach { p -> p.forEach(out::writeFloat) }
            }
        }
        bytes.toByteArray()
    }

    /** Generates zero or more LEGAL moves before this settled position. A
     * low-scoring legal path is a provisional guess, not evidence of a move. */
    fun observe(probabilities: FloatArray?, maxPlies: Int = 1): Step {
        if (probabilities == null) return Step(Status.NO_OBSERVATION, candidates.size, best())
        return observeAlternatives(listOf(probabilities), maxPlies)
    }

    /** Alternative crops of one image describe one observation. Select the
     * best matching crop per legal position; never multiply their likelihoods. */
    fun observeAlternatives(reads: List<FloatArray>, maxPlies: Int = 1): Step =
        observeAlternativesWithPaths(reads,maxPlies,emptyList())

    /** Measured historical endpoints can supply short legal continuations of
     * the current leader. Other branches still advance normally; do not expand
     * two arbitrary moves from every branch merely because one path is clear. */
    internal fun observeHistoricalAlternatives(reads:List<FloatArray>,paths:List<WorkingPathRepair.Path>):Step =
        observeAlternativesWithPaths(reads,1,paths)

    internal data class HistoricalAdvance(val paths:List<WorkingPathRepair.Path> = emptyList(),val awaiting:Boolean=false)
    private data class PendingAdvance(val fen:String,val sequence:Long,val paths:List<WorkingPathRepair.Path>)
    private var pendingAdvance:PendingAdvance?=null

    /** A historical sampling gap may contain several moves. Use its actual
     * intermediate observations to rank routes, not just the final board.
     * Only a completely explored horizon supplies working continuations. */
    internal fun historicalContinuations(reads:List<FloatArray>):HistoricalAdvance {
        val pending=pendingAdvance?.takeIf { it.fen==bestFen() && it.sequence<sequence }
        pendingAdvance=null
        val recorded=observations.toList()
        val support=recorded.indexOfLast { WorkingPathRepair.cost(bestFen(),it.reads)<.25 }
        val window=if(support>=0) recorded.drop(support+1) else recorded.takeLast(1)
        if(window.isEmpty()) return HistoricalAdvance()
        var remaining=300_000
        for(horizon in 1..6) {
            if(horizon>2 && support<0) break
            if(remaining<=0) break
            val result=WorkingPathRepair(maxPlies=horizon,maxNodes=remaining).search(bestFen(),window)
            remaining-=result.nodes
            if(result.cutoff) continue
            val coherent=result.paths.filter { it.sans.isNotEmpty() && WorkingPathRepair.cost(it.fen,reads)<.25 &&
                (horizon<=2 || WorkingPathRepair.observedDetours(bestFen(),it.sans,window)) }
            if(coherent.isNotEmpty()) {
                if(horizon<=2) return HistoricalAdvance(coherent)
                // Before filling a long gap from a speculative endpoint,
                // check whether a shorter explanation starts before its error.
                if(attemptRepair()) return HistoricalAdvance()
                val supported=coherent.filter { next -> pending?.paths?.any { prior ->
                    next.sans.take(prior.sans.size)==prior.sans
                }==true }
                if(supported.isNotEmpty()) return HistoricalAdvance(supported)
                pendingAdvance=PendingAdvance(bestFen(),sequence,coherent)
                return HistoricalAdvance(awaiting=true)
            }
        }
        return HistoricalAdvance()
    }

    private fun observeAlternativesWithPaths(reads:List<FloatArray>,maxPlies:Int,
        paths:List<WorkingPathRepair.Path>):Step {
        if (reads.isEmpty() || reads.any { p -> p.size != 64 * 13 ||
                p.any { !it.isFinite() || it < 0f } })
            return Step(Status.NO_OBSERVATION, candidates.size, best())
        require(maxPlies in 1..2)
        val limited=reviewSteps>0
        val grouped = if(offlineFit || limited) emptyList() else reads.map { probabilities -> Array(64) { square ->
            val offset = square * 13
            val values=doubleArrayOf(probabilities[offset].toDouble(),
                (1..6).sumOf { probabilities[offset + it].toDouble() },
                (7..12).sumOf { probabilities[offset + it].toDouble() })
            val total=values.sum().coerceAtLeast(1e-12)
            DoubleArray(3) { ln((values[it]/total).coerceAtLeast(1e-6)) }
        } }
        fun inputLikelihood(colors: String, groups: Array<DoubleArray>): Double =
            colors.indices.sumOf { index -> groups[index][when(colors[index]) { '.'->0;'W'->1;else->2 }] }
        val offline=if(offlineFit) WorkingLineAudit.Cost(reads) else null
        val conflicts=if(offlineFit) null else WorkingTypeConflict(bestFen(),reads)
        val scores=HashMap<String,Double>()
        fun likelihood(fen: String): Double = scores.getOrPut(fen.substringBefore(' ')) {
            if(offline!=null) return@getOrPut -offline.cost(fen)
            val colors = HistoricalMoveGraph.colors(fen)
            val score=if(limited) -WorkingPathRepair.cost(fen,reads).coerceAtMost(5.0) else grouped.maxOf { inputLikelihood(colors,it) }
            // Cancel at most the gain from one extra occupied square (the
            // same probability floor as above), without pruning the path.
            if(conflicts!!.unsupported(fen,colors)) score+ln(1e-6) else score
        }
        // One isolated colour error should not pay for an excursion
        // and its reply when sampling a dense independent video stream.
        val moveCost=if(offlineFit) 1.25 else .5
        val expanded = ArrayList<Candidate>()
        var layer = candidates
        var generated = 0
        for (depth in 0..maxPlies) {
            for (candidate in layer) expanded += candidate.copy(score = candidate.score + likelihood(candidate.fen))
            if (depth == maxPlies) break
            val next = ArrayList<Candidate>()
            for (candidate in layer) {
                for (edge in successors(candidate.fen)) {
                    if (++generated > maxGenerated)
                        return Step(Status.BUDGET_EXHAUSTED, candidates.size, best())
                    next += Candidate(edge.fen, candidate.sans + edge.san, candidate.score - moveCost)
                }
            }
            layer = next
        }
        require(paths.size<=512)
        val leader=candidates.first()
        val bestPathCost=paths.minOfOrNull { it.cost } ?: 0.0
        for(path in paths) {
            require(path.sans.size in 1..6)
            require(GameHistory.replay(leader.fen,path.sans.joinToString(" ")).fen==path.fen)
            expanded+=Candidate(path.fen,leader.sans+path.sans,
                leader.score-moveCost*path.sans.size+likelihood(path.fen)-(path.cost-bestPathCost))
        }
        // Keep distinct SAN histories even when they reach the same full FEN.
        val sorted = expanded.sortedByDescending { it.score }.distinctBy { it.sans }
        val protected = if (protectDepths) sorted.groupBy { it.sans.size }.values
            .flatMap { it.take(2) }.sortedByDescending { it.score }.take(width / 2) else emptyList()
        val reserved = protected.map { it.sans }.toHashSet()
        val ranked = (protected + sorted.asSequence().filter { it.sans !in reserved }
            .take(width - protected.size).toList()).sortedByDescending { it.score }
        val topScore = ranked.first().score
        if(offlineFit) pathScore+=topScore
        candidates = ranked.map { it.copy(score = it.score - topScore) }
        if(limited) reviewSteps--
        if(allowRollback) reconsider(reads)
        return Step(Status.UPDATED, candidates.size, best())
    }

    private fun reconsider(reads:List<FloatArray>) {
        if(!suppliedFrame) retainObservation(reads)
        suppliedFrame=false
        val fit=WorkingPathRepair.cost(bestFen(),reads)
        repairDiagnostic="fit=$fit anchor=${anchors.lastOrNull()?.sans?.size} at=${anchors.lastOrNull()?.sequence}"
        if(fit<=1.25) {
            rememberAnchor(reads)
            badFrames=0
            singleConflictFrames=if(WorkingPathRepair.strongConflict(bestFen(),reads)) singleConflictFrames+1 else 0
            if(singleConflictFrames>=6 && sequence-lastSingleConflictAttempt>=3) {
                lastSingleConflictAttempt=sequence
                attemptRepair()
            }
            return
        }
        singleConflictFrames=0
        badFrames++
        val targets=reads.mapNotNull(WorkingObservationGate::colors).toSet()
        // Settling may skip many camera observations. Try an early
        // rewind only when the leader is well off a clean endpoint and
        // the search is in danger of falling behind a rapid sequence.
        val delayed=anchors.lastOrNull()?.let { sequence-it.sequence>=6 }==true
        val strong=reads.any { p -> WorkingObservationGate.colors(p)?.let {
            WorkingPathRepair.colorCost(it,p)<=.5
        }==true }
        val early=badFrames==2 && delayed && strong && fit>=3.0
        if((badFrames<6 && !early) || (targets==lastTargets && sequence-lastAttempt<3)) return
        lastAttempt=sequence;lastTargets=targets
        attemptRepair()
    }

    private fun attemptRepair(supported:String?=null):Boolean {
        // A recently visited alternative is not necessarily an ancestor of the
        // current leader. Rewinding from it cannot score the incumbent fairly.
        // Try older compatible anchors too: a speculative capture in the newest
        // anchor can make the true later board unreachable from that anchor.
        val eligible=anchors.reversed().filter {
            it.sequence<sequence-1 && best().take(it.sans.size)==it.sans
        }.distinctBy { it.sans }.take(4)
        if(eligible.isEmpty()) return false
        val diagnostics=mutableListOf<String>()
        var applied=false
        for(anchor in eligible) {
            if(repairAt(anchor,300_000/eligible.size,diagnostics,supported)) { applied=true;break }
        }
        repairDiagnostic+=" attempts=${diagnostics.joinToString(";")}"
        return applied
    }

    private fun repairAt(anchor:Anchor,nodeBudget:Int,diagnostics:MutableList<String>,supported:String?):Boolean {
        repairStartSequence=minOf(repairStartSequence ?: anchor.sequence,anchor.sequence)
        val window=observations.filter { it.sequence>anchor.sequence }
        var remaining=nodeBudget
        for(horizon in 1..6) {
            if(remaining<=0) break
            val result=WorkingPathRepair(maxPlies=horizon,maxNodes=remaining).search(anchor.fen,window)
            remaining-=result.nodes
            diagnostics+="anchor=${anchor.sans.size}@${anchor.sequence} horizon=$horizon nodes=${result.nodes} cutoff=${result.cutoff} found=${result.paths.size}"
            if(!result.cutoff && result.paths.isNotEmpty() && applyRepair(anchor,window,result,diagnostics,supported)) return true
        }
        return false
    }

    private fun applyRepair(anchor:Anchor,window:List<WorkingPathRepair.Observation>,result:WorkingPathRepair.Result,diagnostics:MutableList<String>,supported:String?):Boolean {
        // Keep every retained alternative; this is a revision of the working
        // frontier only. No UNIQUE/confirmed claim follows from a scored path.
        val repaired=result.paths.filter {
            it.sans.size<3 || WorkingPathRepair.observedDetours(anchor.fen,it.sans,window)
        }.map { p -> Candidate(p.fen,anchor.sans+p.sans,-p.cost) }
        // A noisy endpoint is not permission to discard "no move" or every
        // incumbent. Compare all explanations on exactly the same time window.
        val scoring=WorkingPathRepair.ScoreTable(window)
        val unchanged=Candidate(anchor.fen,anchor.sans,-scoring.alignmentCost(listOf(anchor.fen)))
        val incumbents=candidates.take(32).filter { it.sans.take(anchor.sans.size)==anchor.sans }.map { c ->
            val board=com.github.bhlangonijr.chesslib.Board().apply { loadFromFen(anchor.fen);isEnableEvents=false }
            val positions=mutableListOf(anchor.fen)
            for(san in c.sans.drop(anchor.sans.size)) {
                val moves=MoveList(board.fen).apply { loadFromSan(san) }
                check(board.doMove(moves.single()));positions+=board.fen
            }
            c.copy(score=-scoring.alignmentCost(positions))
        }
        val ranked=(repaired+unchanged+incumbents).sortedByDescending { it.score }.distinctBy { it.sans }.take(width)
        val bestScore=ranked.first().score
        val incumbentScore=incumbents.firstOrNull { it.sans==best() }?.score ?: return false
        diagnostics+="gain=${bestScore-incumbentScore} candidate=${ranked.first().sans.drop(anchor.sans.size).joinToString(" ")}"
        if(bestScore-incumbentScore<5.0) return false
        val proposed=ranked.first().fen
        if(supported!=null && HistoricalMoveGraph.colors(proposed)!=supported) return false
        if(WorkingTypeConflict(bestFen(),window.last().reads).unsupported(proposed,HistoricalMoveGraph.colors(proposed)))
            return false
        val changed=best()!=ranked.first().sans
        candidates=ranked.map { it.copy(score=it.score-bestScore) }
        if(changed) {
            rollbacks++
            lastRollbackFrom=anchor.sans.size
            // Retained readings are distinct exposures. A recovered board
            // already witnessed twice can anchor the next short rewind.
            if(consecutiveCaptures && window.size>=2 && window.takeLast(2).all { WorkingPathRepair.cost(proposed,it.reads)<=.5 }) {
                anchors.addLast(Anchor(sequence,proposed,best()))
                while(anchors.size>16) anchors.removeFirst()
            }
        }
        badFrames=0
        return true
    }

    companion object {
        fun restore(startFen: String, bytes: ByteArray, width: Int = 256,
            maxGenerated: Int = 100_000, protectDepths: Boolean = true,allowRollback:Boolean=true): SpeculativeMoveBeam {
            require(bytes.size <= 8 * 1024 * 1024)
            return SpeculativeMoveBeam(startFen, width, maxGenerated, protectDepths,allowRollback).also { beam ->
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val version = input.readInt()
                    require(version in 1..2 && input.readUTF() == startFen)
                    val count = input.readInt()
                    require(count in 1..width)
                    val loaded = List(count) {
                        val fen = input.readUTF()
                        val moveCount = input.readInt()
                        require(moveCount in 0..512)
                        val sans = List(moveCount) { input.readUTF() }
                        val score = input.readDouble()
                        require(score.isFinite() && score <= 0)
                        require(GameHistory.replay(startFen, sans.joinToString(" ")).fen == fen)
                        Candidate(fen, sans, score)
                    }
                    if(version==2) {
                        beam.sequence=input.readLong();beam.rollbacks=input.readInt();beam.badFrames=input.readInt();beam.lastAttempt=input.readLong()
                        require(beam.sequence>=0 && beam.rollbacks>=0 && beam.badFrames>=0 && beam.lastAttempt in 0..beam.sequence)
                        val ac=input.readInt();require(ac in 0..16)
                        repeat(ac) {
                            val seq=input.readLong();val fen=input.readUTF();val n=input.readInt();require(n in 0..512 && seq in 0..beam.sequence)
                            val sans=List(n) { input.readUTF() }
                            require(GameHistory.replay(startFen,sans.joinToString(" ")).fen==fen)
                            beam.anchors.addLast(Anchor(seq,fen,sans))
                        }
                        val countFrames=input.readInt();require(countFrames in 0..192)
                        repeat(countFrames) {
                            val seq=input.readLong();val n=input.readInt();require(n in 1..4 && seq in 1..beam.sequence)
                            require(beam.observations.lastOrNull()?.sequence?.let { seq>it }!=false)
                            val reads=List(n) { FloatArray(832) { input.readFloat() }.also { p->require(p.all { it.isFinite() && it>=0 }) } }
                            beam.observations.addLast(WorkingPathRepair.Observation(seq,seq,reads))
                        }
                    }
                    require(input.available() == 0 && loaded.map { it.sans }.distinct().size == count)
                    beam.candidates = loaded.sortedByDescending { it.score }
                }
            }
        }
    }
}
