package dev.chessvision.app.recovery

import dev.chessvision.app.journal.ReviewedBatch

/** One recording epoch only. All access except Plan.solve is on the session
 * writer. Never feed historical evidence to a live gate or proof reducer. */
internal class DelayedWorkingReview {
    internal data class Sample(val sequence:Long,val ms:Long,val stamp:Long,
        val branches:List<SpeculativeMoveBeam.Candidate>,val settled:List<FloatArray>?)
    private val history=ArrayDeque<Sample>()
    private var consumed=0L
    private var generation=0L

    fun record(sequence:Long,ms:Long,stamp:Long,beam:SpeculativeMoveBeam,settled:List<FloatArray>?) {
        if(history.lastOrNull()?.sequence?.plus(1)?.let { it!=sequence }==true) reset()
        history.addLast(Sample(sequence,ms,stamp,beam.branches(),settled))
        while(history.size>96 || ms-history.first().ms>45000) history.removeFirst()
    }

    fun reset() { history.clear();generation++ }

    class Plan internal constructor(val generation:Long,val end:Long,val through:Long,
        private val samples:List<Sample>,private val reads:List<FloatArray>) {
        fun solve(cancelled:()->Boolean={false}):List<SpeculativeMoveBeam.Candidate>? {
            val colors=reads.map { WorkingObservationGate.colors(it) ?: return null }.distinct().singleOrNull() ?: return null
            val matches=samples.first().branches.filter { HistoricalMoveGraph.colors(it.fen)==colors }
            // A transposition need not decide the earlier move order. Share
            // only the continuation computation, retaining all parent lines.
            val root=matches.firstOrNull() ?: return null
            if(matches.size>32 || matches.any { it.fen!=root.fen }) return null
            if(reads.any { WorkingPathRepair.cost(root.fen,listOf(it))>.25 }) return null
            // Do not replace a supported line merely because replay scored a
            // later move differently. This batch only reviews its own time.
            val leader=samples.last().branches.first().sans
            if(matches.any { it.sans.isNotEmpty() && leader.take(it.sans.size)==it.sans }) return null
            val scratch=SpeculativeMoveBeam(root.fen,width=32,protectDepths=false,allowRollback=false,offlineFit=true)
            var previous=setOf(colors)
            for(sample in samples) {
                if(cancelled()) return null
                if(sample.sequence<=through) continue
                val inputs=sample.settled ?: continue
                val maps=inputs.mapNotNull(WorkingObservationGate::colors).toSet()
                if(maps.isEmpty() || maps==previous) continue
                previous=maps
                if(scratch.observeAlternatives(inputs).status!=SpeculativeMoveBeam.Status.UPDATED) return null
            }
            return matches.flatMap { parent -> scratch.branches().take(32/matches.size).map { child ->
                child.copy(sans=parent.sans+child.sans,score=parent.score-root.score+child.score)
            } }.sortedByDescending { it.score }
        }
    }

    fun plan(batch:ReviewedBatch):Plan? {
        if(batch.frames.size!=2) return null
        val (first,last)=batch.frames
        if(first.sequence<=consumed || last.sequence<=first.sequence || last.elapsedMs-first.elapsedMs !in 500..3000 ||
            batch.completedElapsedMs-last.elapsedMs !in 0..30000) return null
        val samples=history.filter { it.sequence>=first.sequence }
        val reads=batch.frames.flatMap { frame ->
            val sample=samples.find { it.sequence==frame.sequence } ?: return null
            if(sample.ms!=frame.elapsedMs || sample.stamp!=frame.imageTimestampNs ||
                frame.inputs.size!=2 || frame.inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
                frame.inputs.any { it.source!="lite-review" || !WorkingHistoryReplay.valid(it) }) return null
            frame.inputs.map { requireNotNull(it.probabilities) }
        }
        return Plan(generation,samples.last().sequence,last.sequence,samples,reads)
    }

    fun needsCatchUp(plan:Plan)=history.any { it.sequence>plan.end && it.settled!=null }

    fun merge(plan:Plan,beam:SpeculativeMoveBeam,reviewed:List<SpeculativeMoveBeam.Candidate>):SpeculativeMoveBeam? {
        if(plan.generation!=generation || plan.through<=consumed ||
            history.none { it.sequence==plan.end } || needsCatchUp(plan)) return null
        consumed=plan.through
        if(reviewed.firstOrNull()?.sans==beam.best() || reviewed.isEmpty()) return null
        reset()
        return beam.withHistoricalReview(reviewed)
    }
}
