package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

/** Real measured tensors. Expected SAN is consulted only after the replay. */
class WorkingRollbackRecordedTest {
    private fun stream(name:String)=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/rollback/$name.bin.gz"))))
    private fun live()=stream("latest-live").use { d -> List(d.readInt()) {
        d.readLong();d.readLong();val pts=d.readLong();val selected=d.readInt()
        val bytes=ByteArray(d.readInt());d.readFully(bytes)
        WorkingHistoryReplay.Frame(pts,EvidenceCodec.decode(bytes),selected,GameHistory.sans(d.readUTF()))
    } }
    private fun lite(name:String="latest-lite")=stream(name).use { d ->
        check(d.readInt()==1)
        val frames=mutableListOf<WorkingHistoryReplay.Frame>()
        while(true) {
            val sequence=try { d.readLong() } catch(end:java.io.EOFException) { break }
            val pts=d.readLong();d.readLong();val bytes=ByteArray(d.readInt());d.readFully(bytes)
            assertTrue(sequence>0)
            frames+=WorkingHistoryReplay.Frame(pts,EvidenceCodec.decode(bytes))
        }
        frames
    }
    private fun expected()=requireNotNull(javaClass.getResourceAsStream("/rollback/latest-expected.san")).bufferedReader().use { it.readText().trim().split(" ") }

    @Test fun laterOriginalFramesRestoreThePrunedRookCaptureChain() {
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        live().filter { it.elapsedMs<=1_603_000 }.forEach(replay::accept)
        val expected=expected().take(64)
        assertEquals(expected,replay.best())
        assertTrue("The removed branch must be rebuilt from a saved anchor",replay.rollbacks>0)
        assertEquals(10,replay.anchorMoves.size)
    }
    @Test fun historicalLiteSupplementRecoversAll75PliesWithoutExpectedMovesAsInput() {
        val frames=WorkingHistoryReplay.ordered(live()+lite())
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        frames.forEach(replay::accept)
        val expected=expected()
        println("AUTOMATIC_REPLAY frames=${frames.size} rollbacks=${replay.rollbacks} plies=${replay.best().size} common=${replay.best().zip(expected).takeWhile { it.first==it.second }.size} sans=${replay.best().joinToString(" ")}")
        assertEquals(expected,replay.best())
        assertEquals("1R6/6pp/3n1p2/2k1p3/1p6/rB6/2P1KPPP/8 b - - 9 38",GameHistory.replay(BayesianMoveTracker.START_FEN,replay.best().joinToString(" ")).fen)
        assertEquals(10,replay.anchorMoves.size)
    }
    @Test fun remeasuredThinnedJpegsPreserveAll75PliesWithTheOriginalJournalAndVideoTail() {
        // Actual HONOR outputs from the 256 MiB copy: 187 samples,
        // including one rejected geometry. No expected labels enter replay.
        val frames=WorkingHistoryReplay.ordered(live()+lite()+lite("latest-thinned-lite"))
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        frames.forEach(replay::accept)
        assertEquals(expected(),replay.best())
        assertEquals(10,replay.anchorMoves.size)
    }
    @Test fun unifiedColdMeasurementsRestore75WithoutThePreviouslyPreparedLiteTail() {
        // 212 actual HONOR measurements selected by production postanalysis,
        // 07.12.2026. The old historical Lite tail is deliberately absent.
        val measured=lite("latest-unified-lite")
        assertEquals(212,measured.size)
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        WorkingHistoryReplay.ordered(live()+measured).forEach(replay::accept)
        assertEquals(expected(),replay.best())
        assertEquals(10,replay.anchorMoves.size)
        assertFalse("The already measured complete game must not request video again",replay.needsAdditionalEvidence)
    }
}
