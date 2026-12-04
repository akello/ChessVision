package dev.chessvision.app.recovery

import dev.chessvision.app.journal.EvidenceCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

class PauseRecoveryTest {
    private val anchor = "rnbqkbnr/pppp1ppp/8/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq - 1 2"
    private fun recordedFrames(): List<RecoveryFrame> = DataInputStream(GZIPInputStream(
        requireNotNull(javaClass.getResourceAsStream("/recovery/pause-followup.bin.gz")))).use { input ->
        List(input.readInt()) {
            val run = input.readUTF(); val seq = input.readLong(); val elapsed = input.readLong(); val stamp = input.readLong()
            val bytes = ByteArray(input.readInt()); input.readFully(bytes)
            RecoveryFrame(seq, elapsed, stamp, if(bytes.isEmpty()) emptyList() else EvidenceCodec.decode(bytes), run)
        }
    }
    @Test fun actualPauseWindowCompletesWithoutDiscardingEvidenceOrReducingHorizon() {
        val frames = recordedFrames()
        assertEquals(630, frames.size)
        val result = HistoryRecovery(nanoTime = { 0L }).recover(anchor, frames)
        println("pause result=$result")
        assertEquals("UNIQUE", result.status)
        assertEquals(listOf("Nc6", "Bb5", "a6", "Bxc6", "dxc6"), result.sans)
        assertEquals(6, result.horizon)
        assertTrue(result.nodes < 10_000)
        assertEquals(listOf(375L,376L,454L,455L,531L,532L,628L,629L), result.frames)
        assertEquals(frames.last().runId, result.lastRunId)
        assertTrue(result.rejectedReferences.isEmpty())
        val cutoff = HistoryRecovery(6, result.nodes - 1, 30_000).recover(anchor, frames)
        assertEquals("BUDGET_EXHAUSTED", cutoff.status)
        assertTrue(cutoff.sans.isEmpty())
    }
}
