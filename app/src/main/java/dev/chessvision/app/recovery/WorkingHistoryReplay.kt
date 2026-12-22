package dev.chessvision.app.recovery

import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point

/** One chronological historical replay. It changes only the revisable transcript.
 * Reference/expected SAN is deliberately not an input. */
class WorkingHistoryReplay(private val startFen:String) {
    data class Frame(val elapsedMs:Long,val inputs:List<MeasuredInput>,val selected:Int=0,
        val confirmed:List<String>?=null)
    var anchorMoves=emptyList<String>();private set
    var anchorFen=startFen;private set
    private var beam=SpeculativeMoveBeam(startFen)
    private val gate=WorkingObservationGate()
    private var retained=0L
    private val times=linkedMapOf<Long,Long>()
    private var lastMs=-1L
    var lastUsableMs:Long?=null;private set
    private var lastMatchingMs:Long?=null
    private var lastStrongConflict=false
    private var previousRollbacks=0
    var repairFromMs:Long?=null;private set
    var frames=0;private set
    var lastFit=64.0;private set
    /** No observation is not evidence that the old position is still current. */
    val needsAdditionalEvidence get()=lastUsableMs==null || lastMs-requireNotNull(lastUsableMs)>3000 ||
        lastFit>1.25 || lastStrongConflict
    val additionalEvidenceFromMs:Long? get()=if(needsAdditionalEvidence)
        minOf(repairFromMs ?: Long.MAX_VALUE,lastMatchingMs ?: 0L) else null
    val rollbacks get()=previousRollbacks+beam.rollbacks
    val repairDiagnostic get()=beam.repairDiagnostic
    fun best()=anchorMoves+beam.best()
    internal fun finish(frames:List<Frame>,protected:Int) {
        val line=WorkingLineAudit.withoutUnseenCycles(startFen,best(),maxOf(anchorMoves.size,protected),frames)
        beam.finishLine(line.drop(anchorMoves.size))
    }
    fun frontier()=beam.checkpoint()
    fun alternatives()=beam.alternativeCount()

    fun accept(frame:Frame) {
        require(frame.elapsedMs>=lastMs) { "Out-of-order historical frame" }
        lastMs=frame.elapsedMs;frames++
        frame.confirmed?.takeIf { it!=anchorMoves }?.let { prefix ->
            require(prefix.take(anchorMoves.size)==anchorMoves) { "Changed confirmed basis" }
            val fen=GameHistory.replay(startFen,prefix.joinToString(" ")).fen
            previousRollbacks+=beam.rollbacks
            beam=beam.rebase(prefix.drop(anchorMoves.size),fen)
            anchorMoves=prefix;anchorFen=fen;gate.reset();retained=0;times.clear()
        }
        val ordered=(listOfNotNull(frame.inputs.getOrNull(frame.selected))+
            frame.inputs.filterIndexed { i,_->i!=frame.selected }).filter(::valid).take(4).mapNotNull { it.probabilities }
        beam.retainObservation(ordered,frame.elapsedMs)
        if(ordered.isNotEmpty()) {
            lastUsableMs=frame.elapsedMs
            times[++retained]=frame.elapsedMs
            while(times.size>192) times.remove(times.keys.first())
            lastFit=WorkingPathRepair.cost(beam.bestFen(),ordered)
            lastStrongConflict=WorkingPathRepair.strongConflict(beam.bestFen(),ordered)
            if(lastFit<=1.25 && !lastStrongConflict) lastMatchingMs=frame.elapsedMs
        }
        val historicalLite=frame.inputs.any { it.source in setOf("video-lite","archive-lite") && valid(it) }
        val advance=if(historicalLite && ordered.isNotEmpty() && lastFit>.25) {
            beam.historicalContinuations(ordered)
        } else SpeculativeMoveBeam.HistoricalAdvance()
        if(advance.awaiting) { gate.reset();return }
        val continuations=advance.paths
        val settled=if(continuations.isNotEmpty()) { gate.reset();ordered }
            else gate.offerAlternatives(ordered,frame.elapsedMs+1)
        if(settled!=null) beam.observeHistoricalAlternatives(settled,continuations)
        else if(historicalLite || beam.repairSkipped()==null) return
        lastFit=WorkingPathRepair.cost(beam.bestFen(),ordered)
        lastStrongConflict=WorkingPathRepair.strongConflict(beam.bestFen(),ordered)
        if(lastFit<=1.25 && !lastStrongConflict) lastMatchingMs=frame.elapsedMs
        beam.repairStartSequence?.let { seq -> times[seq]?.let { ms -> repairFromMs=minOf(repairFromMs ?: ms,ms) } }
    }

    companion object {
        /** Historical Lite intervals are measured again independently of live
         * Nano. Prefer that complete time coverage for the working replay;
         * retain Nano in gaps. Original rows remain immutable and auditable.
         * Selection depends only on source/time/geometry, never expected SAN. */
        fun ordered(frames:List<Frame>):List<Frame> {
            val sorted=frames.sortedBy { it.elapsedMs }
            fun lite(f:Frame)=f.inputs.any { it.source in setOf("video-lite","archive-lite") && valid(it) }
            val times=sorted.filter(::lite).map { it.elapsedMs }.distinct()
            var at=0
            var confirmed:List<String>?=null
            return sorted.mapNotNull { f ->
                f.confirmed?.let { confirmed=it }
                while(at+1<times.size && times[at+1]<=f.elapsedMs) at++
                val covered=times.isNotEmpty() && (times[at]==f.elapsedMs ||
                    (at+1<times.size && times[at]<=f.elapsedMs && times[at+1]-times[at]<=8000))
                if(!lite(f) && covered) null else f.copy(confirmed=f.confirmed ?: confirmed)
            }
        }
        fun valid(input:MeasuredInput):Boolean {
            val g=input.geometry
            val p=input.probabilities ?: return false
            if(p.size!=832 || p.any { !it.isFinite() || it<0 } || g.size!=12 || g.any { !it.isFinite() }) return false
            return BoardGeometry.inFrame(BoardFit((0..3).map { Point(g[4+2*it],g[5+2*it]) },
                input.inliers,input.sigma),input.width,input.height)
        }
    }
}
