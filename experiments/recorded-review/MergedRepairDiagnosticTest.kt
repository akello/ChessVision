package dev.chessvision.app.recovery
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.session.GameHistory
import java.io.*
import java.util.zip.GZIPInputStream
import org.junit.Test
class MergedRepairDiagnosticTest {
 data class Frame(val pts:Long,val reads:List<MeasuredInput>,val selected:Int,val anchor:String?,val source:String)
 @Test fun replay() {
  val frames=DataInputStream(GZIPInputStream(File("../diagnostics/review-2026-12-06/replay-frames.bin.gz").inputStream())).use { d -> MutableList(d.readInt()) {
   d.readLong();d.readLong();val pts=d.readLong();val selected=d.readInt();val bytes=ByteArray(d.readInt());d.readFully(bytes)
   Frame(pts,EvidenceCodec.decode(bytes),selected,d.readUTF(),"nano")
  } }
  DataInputStream(File("/tmp/repair-tail-lite.bin").inputStream()).use { d ->
   check(d.readInt()==1)
   while(d.available()>28) {
    d.readLong();val pts=d.readLong();d.readLong();val n=d.readInt();if(d.available()<n) break
    val bytes=ByteArray(n);d.readFully(bytes);frames+=Frame(pts,EvidenceCodec.decode(bytes),0,null,"lite")
   }
  }
  var beam=SpeculativeMoveBeam(BayesianMoveTracker.START_FEN)
  val gate=WorkingObservationGate();var prefix=emptyList<String>()
  File("/tmp/merged-repair.tsv").printWriter().use { out ->
   for((i,f) in frames.sortedBy { it.pts }.withIndex()) {
    val anchor=f.anchor?.let(GameHistory::sans) ?: prefix
    if(anchor!=prefix) { val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,anchor.joinToString(" ")).fen;beam=beam.rebase(anchor.drop(prefix.size),fen);prefix=anchor;gate.reset() }
    val reads=(listOfNotNull(f.reads.getOrNull(f.selected))+f.reads.filterIndexed { j,_->j!=f.selected }).mapNotNull { it.probabilities }.take(4)
    beam.retainObservation(reads)
    val settled=gate.offerAlternatives(reads,f.pts+1) ?: continue
    beam.observeAlternatives(settled)
    out.println("${f.pts}\t${f.source}\t${beam.rollbacks}\t${(prefix+beam.best()).joinToString(" ")}");out.flush()
   }
  }
  val best=prefix+beam.best()
  val truth=File("../diagnostics/review-2026-12-06/reconstructed.san").readText().trim().split(" ")
  println("MERGED plies=${best.size} common=${best.zip(truth).takeWhile { it.first==it.second }.size} rollbacks=${beam.rollbacks} sans=${best.joinToString(" ")}")
 }
}
