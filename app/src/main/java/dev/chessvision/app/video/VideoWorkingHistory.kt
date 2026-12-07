package dev.chessvision.app.video

import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.recovery.SpeculativeMoveBeam
import dev.chessvision.app.recovery.WorkingObservationGate
import dev.chessvision.app.recovery.HistoricalMoveGraph

/** Replays retained model measurements into a legal, explicitly unverified
 * continuation. A proved checkpoint is the anchor, never a licence to commit
 * this tail to the confirmed game. All crops of one frame count once. */
class VideoWorkingHistory(anchorFen: String) {
    private val beam = SpeculativeMoveBeam(anchorFen)
    private val gates = mutableMapOf<String, WorkingObservationGate>()
    var lastSequence = -1L
        private set
    var updates = 0
        private set

    fun accept(frame: RecoveryFrame) {
        if (frame.sequence <= lastSequence) return
        lastSequence = frame.sequence
        val inputs = frame.encodedInputs?.let(EvidenceCodec::decode) ?: frame.inputs
        beam.retainObservation(inputs.mapNotNull { it.probabilities })
        val settled = inputs.mapNotNull { input ->
            val p = input.probabilities ?: return@mapNotNull null
            val key = "${input.source}:${input.pieceInput}"
            // A legal move changes at least two occupancy cells (or three for
            // en passant). Emit settled changes promptly, but revisit an
            // unchanged board only every 30 s instead of expanding the same
            // beam hundreds of times during a long thinking pause.
            gates.getOrPut(key) { WorkingObservationGate(refreshMs=30_000,maxColorChanges=1) }
                .offer(p,frame.elapsedMs)
        }
        if (settled.isEmpty()) return
        val bestColors=HistoricalMoveGraph.colors(beam.bestFen())
        if(settled.all { read ->
                WorkingObservationGate.colors(read)?.let { colors ->
                    colors.indices.count { colors[it]!=bestColors[it] }<=1
                }==true
            }) return
        if (beam.observeAlternatives(settled).status == SpeculativeMoveBeam.Status.UPDATED) updates++
    }

    fun best() = beam.best()
    fun alternatives() = beam.alternativeCount()
}
