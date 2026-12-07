package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

/** Saved model outputs from the 06.12 game; no camera image or player data. */
class RecordedMultiCropWorkingTest {
    @Test fun wrongCropDoesNotFreezeRevisableLiveHistoryAfterFirstMove() {
        val resource=requireNotNull(javaClass.getResourceAsStream("/live-multicrop-2026-12-06.bin.gz"))
        val gate=WorkingObservationGate()
        val beam=SpeculativeMoveBeam(BayesianMoveTracker.START_FEN)
        var settled=0
        DataInputStream(GZIPInputStream(resource)).use { input ->
            assertEquals(1,input.readInt())
            repeat(input.readInt()) {
                input.readLong() // saved sequence
                val elapsed=input.readLong()
                val selected=input.readInt()
                val bytes=ByteArray(input.readInt())
                input.readFully(bytes)
                val reads=EvidenceCodec.decode(bytes)
                val ordered=(listOfNotNull(reads.getOrNull(selected))+reads.filterIndexed { index,_ -> index!=selected })
                    .mapNotNull { it.probabilities }
                val alternatives=gate.offerAlternatives(ordered,elapsed) ?: return@repeat
                assertEquals(SpeculativeMoveBeam.Status.UPDATED,beam.observeAlternatives(alternatives).status)
                settled++
            }
            assertEquals(-1,input.read())
        }
        assertTrue("Expected several settled physical positions",settled>=5)
        assertEquals(listOf("e4","e5","Qh5","Nc6","Bc4","Nf6","Qxf7#"),beam.best())
    }
}
