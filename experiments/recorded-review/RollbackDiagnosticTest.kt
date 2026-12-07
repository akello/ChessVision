package dev.chessvision.app.recovery
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory
import java.io.*
import java.util.zip.GZIPInputStream
import org.junit.Test
class RollbackDiagnosticTest {
 @Test fun diagnose() {
  val frames=DataInputStream(GZIPInputStream(File("../diagnostics/review-2026-12-06/replay-frames.bin.gz").inputStream())).use { d -> List(d.readInt()) {
   val seq=d.readLong();val ms=d.readLong();d.readLong();d.readInt();val bytes=ByteArray(d.readInt());d.readFully(bytes);d.readUTF()
   WorkingPathRepair.Observation(seq,ms,EvidenceCodec.decode(bytes).mapNotNull { it.probabilities })
  } }
  val old=File("../docs/data/REVIEW_2026_12_06_LATEST_BEAM.tsv").readLines().drop(1).map { it.split('\t') }
  val prefix=old.first { it[0]=="599" }.last().split(" ")
  val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,prefix.joinToString(" ")).fen
  val result=WorkingPathRepair(6,1_000_000).search(fen,frames.filter { it.sequence in 600..632 })
  println("REPAIR nodes=${result.nodes} cutoff=${result.cutoff} paths=${result.paths.size} top=${result.paths.take(12)}")
 }
}
