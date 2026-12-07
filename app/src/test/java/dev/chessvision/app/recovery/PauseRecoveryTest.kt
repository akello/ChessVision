package dev.chessvision.app.recovery

import dev.chessvision.app.journal.EvidenceCodec
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

class PauseRecoveryTest {
    @Test fun fullGameOpeningGapRecoversOnlyAfterTheActualLaterCheckpoint() {
        val frames=recordedFrames("full-game-opening-gap")
        val fen=dev.chessvision.app.session.GameHistory.replay(
            dev.chessvision.app.game.BayesianMoveTracker.START_FEN,"e4 e5 Nf3 Nc6 Bc4 Bc5 Nc3 Nf6 d3 d6 Bg5").fen
        val early=HistoryRecovery(nanoTime={0L}).recover(fen,frames.filter { it.elapsedMs<=120202 })
        assertEquals("BUDGET_EXHAUSTED",early.status);assertTrue(early.sans.isEmpty())
        val through=frames.filter { it.elapsedMs<=129202 }
        val proof=HistoryRecovery(nanoTime={0L}).recover(fen,through)
        assertEquals("UNIQUE",proof.status)
        assertEquals(listOf("Be6","Bxe6","fxe6","O-O","h6"),proof.sans)
        assertEquals(6,proof.horizon);assertTrue(proof.nodes in 1..300000)
        assertEquals("BUDGET_EXHAUSTED",HistoryRecovery(maxNodes=proof.nodes-1,nanoTime={0L}).recover(fen,through).status)
        // A later endpoint unsupported from the old anchor cannot reuse the earlier proof.
        assertEquals("NO_PATH",HistoryRecovery(nanoTime={0L}).recover(fen,frames).status)
    }
    @Test fun compactCachePreservesWholeWindowResultsAndDoesNotCacheFreshnessOrProofs() {
        val frames=recordedFrames("live-bishops-followup")
        val fen="r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 w - - 2 7"
        val encoded=frames.map { it.copy(inputs=emptyList(),encodedInputs=EvidenceCodec.encode(it.inputs)) }
        val through=encoded.takeWhile { it.runId==encoded.first().runId || it.sequence<=498 }
        val cache=HistoryRecovery.InputCache()
        val recovery=HistoryRecovery(nanoTime={0L},inputCache=cache)
        val expected=HistoryRecovery(nanoTime={0L}).recover(fen,frames.take(through.size))
        assertEquals(expected,recovery.recover(fen,through))
        assertEquals(expected,recovery.recover(fen,through))
        assertEquals("WAITING_FOR_EVIDENCE",recovery.recover(fen,encoded).status)
        assertEquals("BUDGET_EXHAUSTED",HistoryRecovery(maxNodes=1,nanoTime={0L},inputCache=cache).recover(fen,through).status)
        assertEquals("WAITING_FOR_EVIDENCE",recovery.recover(fen,through.map { it.copy(imageTimestampNs=0) }).status)
        assertEquals(expected.copy(lastElapsedMs=expected.lastElapsedMs+10000),
            recovery.recover(fen,through.map { it.copy(elapsedMs=it.elapsedMs+10000) }))
        // A changed original byte invalidates the parse, even when the caller mutates
        // the very same array. No cached valid input may hide corruption or revisions.
        val damaged=through.last().encodedInputs!!
        val first=damaged[0];damaged[0]=127
        try { recovery.recover(fen,through);fail("corrupt codec version accepted") }
        catch(expectedError:IllegalArgumentException) { }
        damaged[0]=first
        assertEquals(expected,recovery.recover(fen,through))
    }
    @Test fun compactCacheIsBoundedAndSeparatesRunsAndReviewBatches() {
        val cache=HistoryRecovery.InputCache(maxBytes=4,maxEntries=2)
        var decodes=0
        fun read(frame:RecoveryFrame) = cache.reads(frame) { decodes++;emptyList() }
        val f=RecoveryFrame(1,0,1,emptyList(),"one",encodedInputs=byteArrayOf(1,2))
        read(f);read(f);assertEquals(1,decodes)
        read(f.copy(runId="two"));read(f.copy(reviewBatch="review"))
        assertEquals(3,decodes);assertEquals(2,cache.size);assertEquals(4,cache.byteCount)
        read(f);assertEquals(4,decodes) // evicted, not reused across runs/batches
        read(f.copy(encodedInputs=ByteArray(5)))
        assertTrue(cache.byteCount<=4);assertTrue(cache.size<=2)
    }
    @Test fun rareFreshEndpointSignalsTheUniqueFollowupWithoutReusingTheFollowingConflict() {
        val frames=recordedFrames("live-bishops-followup")
        val fen="r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 w - - 2 7"
        assertEquals(503,frames.size)
        val hint=RecoveryEndpointHint()
        val ready=frames.map { hint.observe(1,it) }
        val endpoint=frames.indexOfLast { it.sequence==498L }
        assertTrue(ready[endpoint]);assertFalse(ready[endpoint+1])
        val proof=HistoryRecovery(nanoTime={0L}).recover(fen,frames.take(endpoint+1))
        assertEquals("UNIQUE",proof.status)
        assertEquals(listOf("Be3","Bxe3","fxe3","Na5","Nxe5"),proof.sans)
        assertEquals(6,proof.horizon);assertEquals(209,proof.nodes)
        assertEquals("WAITING_FOR_EVIDENCE",HistoryRecovery(nanoTime={0L}).recover(fen,frames).status)
        // A signal cannot carry over a changed run, epoch, sequence gap or absence.
        val a=frames[endpoint-1];val b=frames[endpoint]
        val isolated=RecoveryEndpointHint()
        assertFalse(isolated.observe(1,a));assertTrue(isolated.observe(1,b))
        assertFalse(isolated.observe(2,b))
        assertFalse(isolated.observe(2,a.copy(runId="other")))
        assertFalse(isolated.observe(2,b))
        assertFalse(isolated.observe(2,a.copy(inputs=emptyList())))
        assertFalse(isolated.observe(2,b))
        assertFalse(isolated.observe(2,b.copy(sequence=b.sequence+2,elapsedMs=b.elapsedMs+1000,imageTimestampNs=b.imageTimestampNs+1)))
    }
    @Test fun hiddenBishopCapturesDoNotChooseTheShortestHistoryAgainstConflictingTypes() {
        val frames=recordedFrames("live-hidden-bishops")
        val fen="r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2NP1N2/PPP2PPP/R1BQ1RK1 w - - 2 7"
        assertEquals(224,frames.size)
        val bounded=HistoryRecovery(nanoTime={0L}).recover(fen,frames)
        assertEquals("BUDGET_EXHAUSTED",bounded.status)
        assertTrue(bounded.sans.isEmpty())
        // Diagnostic larger budget is ONLY in this test. Six color-equivalent paths
        // disagree in types; the measured bishop on e3 cannot prove the actual fxe3.
        val complete=HistoryRecovery(maxNodes=1_000_000,nanoTime={0L}).recover(fen,frames)
        assertEquals("NO_PATH",complete.status)
        assertEquals(6,complete.colorPaths)
        assertTrue(complete.sans.isEmpty())
    }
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
        // The reachability precheck now stops at the first legal path instead
        // of enumerating harmless histories. Both paths must prove the same SAN.
        assertEquals("UNIQUE",old.status)
        assertEquals(listOf("d6","Nc3","O-O"),old.sans)
        assertEquals(6,old.horizon)
        assertTrue(old.nodes<10_000)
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
