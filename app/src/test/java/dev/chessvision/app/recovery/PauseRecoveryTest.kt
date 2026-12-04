package dev.chessvision.app.recovery

import dev.chessvision.app.journal.EvidenceCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

class PauseRecoveryTest {
    private val anchor = "rnbqkbnr/pppp1ppp/8/4p3/4P3/5N2/PPPP1PPP/RNBQKB1R b KQkq - 1 2"
    private fun recordedFrames(file: String = "pause-followup"): List<RecoveryFrame> = DataInputStream(GZIPInputStream(
        requireNotNull(javaClass.getResourceAsStream("/recovery/$file.bin.gz")))).use { input ->
        List(input.readInt()) {
            val run = input.readUTF(); val seq = input.readLong(); val elapsed = input.readLong(); val stamp = input.readLong()
            val bytes = ByteArray(input.readInt()); input.readFully(bytes)
            RecoveryFrame(seq, elapsed, stamp, if(bytes.isEmpty()) emptyList() else EvidenceCodec.decode(bytes), run)
        }
    }
    @Test fun delayedLiteWindowMustNotStarveTheSameFreshRawObservations() {
        val raw=recordedFrames("autonomous-castling")
        val reviews=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream(
            "/recovery/autonomous-castling-reviews.bin.gz")))).use { input ->
            List(input.readInt()) {
                val run=input.readUTF();val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val batch=input.readUTF();val bytes=ByteArray(input.readInt());input.readFully(bytes)
                RecoveryFrame(seq,elapsed,stamp,EvidenceCodec.decode(bytes),run,batch)
            }
        }.associateBy { it.sequence }
        val fen="r1bqk2r/pppp1ppp/2n2n2/2b1p3/2B1P3/3P1N2/PPP2PPP/RNBQ1RK1 b kq - 0 5"
        val oldWindow=raw.filter { it.sequence<=582 }.map { reviews[it.sequence] ?: it }
        val old=HistoryRecovery(nanoTime={0L}).recover(fen,oldWindow)
        val fresh=HistoryRecovery(nanoTime={0L}).recover(fen,raw.filter { it.sequence<=582 })
        println("reviewed=${old.status}/${old.nodes} raw=${fresh.status}/${fresh.nodes}")
        assertEquals("BUDGET_EXHAUSTED",old.status)
        assertTrue(old.sans.isEmpty())
        assertEquals("UNIQUE",fresh.status)
        assertEquals(listOf("d6","Nc3","O-O"),fresh.sans)
        assertEquals(6,fresh.horizon)
        assertTrue(fresh.nodes<10_000)
        assertTrue(fresh.rejectedReferences.isEmpty())
    }
    @Test fun actualAutonomousCastlingTailRecoversWithoutManualReview() {
        val frames = recordedFrames("autonomous-castling")
        val fen = "r1bqk2r/pppp1ppp/2n2n2/2b1p3/2B1P3/3P1N2/PPP2PPP/RNBQ1RK1 b kq - 0 5"
        assertEquals((553L..597L).toList(), frames.map { it.sequence })
        val result = HistoryRecovery(nanoTime = { 0L }).recover(fen, frames)
        assertEquals("UNIQUE", result.status)
        assertEquals(listOf("d6", "Nc3", "O-O"), result.sans)
        assertEquals(6, result.horizon)
        assertTrue(result.nodes < 10_000)
        assertEquals(listOf(556L,557L,563L,564L,596L,597L), result.frames)
        assertTrue(result.reviewedReferences.isEmpty())
        assertTrue(result.rejectedReferences.isEmpty())
        val cutoff = HistoryRecovery(maxNodes = result.nodes - 1, nanoTime = { 0L }).recover(fen, frames)
        assertEquals("BUDGET_EXHAUSTED", cutoff.status)
        assertTrue(cutoff.sans.isEmpty())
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
