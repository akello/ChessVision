package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.Point
import java.io.DataInputStream
import java.io.File
import org.junit.Test

/** Temporary diagnostic: reviewed SAN is used ONLY for measuring branch survival. */
class ReviewRecordedGamesDiagnosticTest {
    @Test fun replay() {
        val truth=File("../diagnostics/review-2026-12-06/reconstructed.san").readText().trim().split(" ")
        var beam=SpeculativeMoveBeam(BayesianMoveTracker.START_FEN)
        val gate=WorkingObservationGate()
        var prefix=emptyList<String>()
        File("/tmp/latest-beam-replay.tsv").printWriter().use { out ->
            out.println("sequence\tvideoMs\tbestPlies\tbestCommon\tmaxCommon\ttruePrefixBranches\trollbacks\tbest")
            DataInputStream(File("/tmp/latest-review-frames.bin").inputStream().buffered()).use { input ->
                repeat(input.readInt()) {
                    val seq=input.readLong();val elapsed=input.readLong();val pts=input.readLong();val selected=input.readInt()
                    val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    val anchor=GameHistory.sans(input.readUTF())
                    if(anchor!=prefix) {
                        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,anchor.joinToString(" ")).fen
                        beam=beam.rebase(anchor.drop(prefix.size),fen);prefix=anchor;gate.reset()
                    }
                    val reads=EvidenceCodec.decode(bytes)
                    fun valid(i:Int):Boolean {
                        val r=reads[i];val g=r.geometry
                        return r.probabilities!=null && g.size==12 && g.all { it.isFinite() } &&
                            BoardGeometry.inFrame(BoardFit((0..3).map { Point(g[4+2*it],g[5+2*it]) },r.inliers,r.sigma),r.width,r.height)
                    }
                    val ordered=(listOf(selected).filter { it in reads.indices }+reads.indices.filter { it!=selected })
                        .filter(::valid).take(4).mapNotNull { reads[it].probabilities }
                    beam.retainObservation(ordered)
                    val settled=gate.offerAlternatives(ordered,elapsed) ?: return@repeat
                    val step=beam.observeAlternatives(settled)
                    if(step.status!=SpeculativeMoveBeam.Status.UPDATED) return@repeat
                    val branches=DataInputStream(beam.checkpoint().inputStream()).use { d ->
                        d.readInt();d.readUTF();List(d.readInt()) {
                            d.readUTF();val s=List(d.readInt()){d.readUTF()};d.readDouble();prefix+s
                        }
                    }
                    fun common(s:List<String>)=s.zip(truth).takeWhile { it.first==it.second }.size
                    val best=branches.first()
                    out.println("$seq\t$pts\t${best.size}\t${common(best)}\t${branches.maxOf(::common)}\t${branches.count { common(it)==it.size }}\t${beam.rollbacks}\t${best.joinToString(" ")}")
                    if(seq>=590) println("$seq ${beam.repairDiagnostic} rollbacks=${beam.rollbacks} from=${beam.lastRollbackFrom}")
                    out.flush()
                }
            }
        }
    }
}
