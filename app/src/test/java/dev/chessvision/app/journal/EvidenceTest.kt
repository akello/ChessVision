package dev.chessvision.app.journal

import dev.chessvision.app.session.*
import dev.chessvision.app.game.BayesianMoveTracker
import org.junit.Assert.*
import org.junit.Test
import java.util.zip.GZIPInputStream

class EvidenceTest {
    private val before = GameHistory.replay(BayesianMoveTracker.START_FEN, "e4 e5")
    private fun frame(seq: Long, time: Long, kind: String = "CONSISTENT") = FrameEvidence(seq, time, 10000+time,
        time*1000000, kind, before, before, emptyList(), -1)
    private fun input(p: FloatArray?, source: String = "primary") = MeasuredInput(source,"board-crop","optical-flow",
        .2, 64, 1920,1080,90,doubleArrayOf(0.0,0.0,1.0,1.0),p)

    @Test fun codecPreservesEveryBitOfMeasuredRealModelOutputAndRejectedAlternatives() {
        val line = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/after-kxg7-live.tsv.gz")))
            .bufferedReader().use { it.readLine() }
        val values = line.substringAfterLast('\t').split(',').map { it.toFloat() }.toFloatArray()
        val samples = listOf(input(values), input(values.reversedArray(),"alternative:CROP_180"), input(null,"rejected-geometry"))
        val bytes = EvidenceCodec.encode(samples)
        val restored = EvidenceCodec.decode(bytes)
        assertEquals(3, restored.size)
        assertArrayEquals(values.map { it.toRawBits() }.toIntArray(), restored[0].probabilities!!.map { it.toRawBits() }.toIntArray())
        assertArrayEquals(samples[1].probabilities, restored[1].probabilities,0f)
        assertNull(restored[2].probabilities)
        assertEquals("alternative:CROP_180",restored[1].source)
        try { EvidenceCodec.decode(bytes.copyOf(bytes.size-1));fail() } catch (_: java.io.EOFException) { }
    }
    @Test fun nonFiniteOrWrongSizedVectorsCannotBeSilentlyPersistedAsEvidence() {
        for (p in listOf(FloatArray(832){Float.NaN}, FloatArray(831))) {
            try { EvidenceCodec.encode(listOf(input(p)));fail() } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun boundedInboxReportsLossAndRejectsFramesFromAnOldRun() {
        val q=EvidenceInbox(2);q.activate("run1")
        assertTrue(q.offer("run1",frame(1,0)));assertTrue(q.offer("run1",frame(2,500)))
        assertFalse(q.offer("run1",frame(3,1000)));assertFalse(q.offer("run1",frame(4,1500)))
        val batch=q.switchTo("run2")
        assertEquals(listOf(1L,2L,4L),batch.map { it.sequence })
        assertEquals("QUEUE_OVERFLOW",batch.last().kind);assertEquals(2,batch.last().droppedCount)
        assertEquals(11000,batch.last().wallMs.toInt());assertNull(batch.last().after)
        assertFalse(q.offer("run1",frame(5,2000)))
        assertTrue(q.offer("run2",frame(1,2000)))
    }
    @Test fun briefNoiseDoesNotOpenAProblemAndVisibilityRecoveryDoesNotResolveMoves() {
        val d=DisputeTracker("run")
        assertTrue(d.observe(frame(1,0,"NO_GEOMETRY")).isEmpty())
        assertTrue(d.observe(frame(2,500)).isEmpty())
        assertTrue(d.observe(frame(3,1000,"CONFLICT")).isEmpty())
        val opened=d.observe(frame(4,3000,"CONFLICT")).single()
        assertEquals("OPEN",opened.state);assertEquals(11000,opened.startedAtMs.toInt())
        val closed=d.observe(frame(5,3500)).single()
        assertEquals("UNRESOLVED",closed.state);assertEquals(opened.id,closed.id)
        assertEquals(before.moves,closed.anchorMoves)
    }
    @Test fun frameGapsAndTerminalLossRemainExplicitWithoutFreshImageSupport() {
        val d=DisputeTracker("run")
        d.observe(frame(1,0))
        val updates=d.observe(frame(3,4000))
        assertEquals(listOf("OPEN","UNRESOLVED"),updates.map { it.state })
        assertEquals("FRAME_GAP",updates.first().reason)
        d.observe(frame(4,4500,"NO_OBSERVATION"))
        assertEquals("UNRESOLVED",d.end(15000).single().state)
        // A bad frame followed by a silent camera gap must not become a brief ignored glitch.
        val interrupted=DisputeTracker("other")
        interrupted.observe(frame(1,0,"NO_GEOMETRY"))
        val recovered=interrupted.observe(frame(2,4000))
        assertEquals(listOf("OPEN","UNRESOLVED"),recovered.map { it.state })
        assertEquals("NO_GEOMETRY",recovered.first().reason)
        assertEquals(10000L,recovered.last().startedAtMs)
    }
    @Test fun failedBatchReducerCanBeDiscardedWithoutChangingLiveState() {
        val d=DisputeTracker("run");d.observe(frame(1,0,"CONFLICT"))
        val failed=d.fork();assertEquals(1,failed.observe(frame(2,2500,"CONFLICT")).size)
        assertEquals(1,d.observe(frame(2,2500,"CONFLICT")).size)
    }
    @Test fun unresolvedIntervalCannotBeExportedAsAnUnbrokenCompleteGame() {
        val original=SavedGame("x",0,0)
        val game=GameHistory.withObservation(original,GameHistory.replay(original.startFen,"e4 e5 Nf3 Nc6"),1)
            .copy(result="1-0",uncertainties=listOf(ProtocolIssue("issue",1,2,"CONFLICT",before.moves,before.fen,"UNRESOLVED")))
        val pgn=GameExport.create(game,ExportFormat.PGN).text
        assertTrue(pgn.contains("unresolved observation"));assertTrue(pgn.endsWith("1. e4 e5 *\n"))
        assertFalse(pgn.contains("Nf3"));assertTrue(pgn.contains("[Result \"*\"]"))
        assertEquals(game.snapshot().fen+"\n",GameExport.create(game,ExportFormat.FEN).text)
        val resolved=game.copy(uncertainties=game.uncertainties.map { it.copy(state="RESOLVED") })
        val complete=GameExport.create(resolved,ExportFormat.PGN).text
        assertTrue(complete.contains("Nf3 Nc6"));assertTrue(complete.endsWith("1-0\n"))
        assertFalse(complete.contains("unresolved observation"))
        assertEquals(4,GameExport.verifiedPrefixCount(resolved))
        // A manual edit of the prefix cannot make an old observation anchor authoritative.
        val edited=GameHistory.withObservation(game,GameHistory.replay(game.startFen,"d4 d5"),2)
        assertEquals(0,GameExport.verifiedPrefixCount(edited))
    }
}
