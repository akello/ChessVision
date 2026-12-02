package dev.chessvision.app.game

import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class SparseCaptureReplayTest {
    @Test fun liveRuleMatchedBe3KeepsMeasuredPawnLabelButTracksBishopFromHistory() {
        val before="r5k1/p5pp/2p1p3/3n4/2P5/5Q2/P4PPP/R1B3K1 b - - 0 21"
        val afterNb6="r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1 w - - 1 22"
        val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
        val filter=ProvisionalMoveFilter()
        val matcher=LegalObservationMatcher()
        var count=0
        var visible=0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/be3-rule-live.tsv.gz")))
            .bufferedReader().useLines { lines -> lines.forEach { line ->
                val (time,values)=line.split('\t')
                val p=values.split(',').map { it.toFloat() }.toFloatArray()
                assertEquals("raw model still sees a white pawn on e3",1,(0 until 13).maxBy { p[44*13+it] })
                assertTrue(matcher.matches(tracker.snapshot().fen,p))
                val shown=filter.apply(tracker.update(p,time.toLong()),p,time.toLong())
                assertTrue(shown.fen == before || shown.fen == afterNb6)
                assertTrue(shown.provisionalSan == null || shown.provisionalSan == if(shown.fen==before) "Nb6" else "Be3")
                if(shown.provisionalSan=="Be3")visible++
                count++
            } }
        assertEquals(80,count)
        assertEquals(afterNb6,tracker.snapshot().fen)
        assertTrue("Be3 should stay visible after qualification: $visible",visible>=70)
    }

    @Test fun actualBe3MisclassificationCannotPublishBlackKnightOnWhitePiece() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4"
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val initial = tracker.snapshot()
        val filter = ProvisionalMoveFilter()
        val forcedCandidateFilter = ProvisionalMoveFilter()
        val afterNb6 = "r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1 w - - 1 22"
        var sawBe3=false
        var count=0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/be3-missed.tsv.gz")))
            .bufferedReader().useLines { lines -> lines.forEach { line ->
                val (time,values)=line.split('\t')
                val p=values.split(',').map { it.toFloat() }.toFloatArray()
                val raw=tracker.update(p,time.toLong())
                assertNotEquals("raw frame $count", "Ne3", raw.provisionalSan)
                val shown=filter.apply(raw,p,time.toLong())
                assertTrue(shown.fen == initial.fen || shown.fen == afterNb6)
                val expected = if(shown.fen == initial.fen) "Nb6" else "Be3"
                assertTrue(shown.provisionalSan == null || shown.provisionalSan == expected)
                sawBe3 = sawBe3 || shown.provisionalSan == "Be3"
                // Independently test the UI gate even if a caller supplies the wrong legal SAN.
                assertNull(forcedCandidateFilter.apply(initial.copy(provisionalSan="Ne3"),p,time.toLong()).provisionalSan)
                count++
            } }
        assertEquals(80,count)
        assertEquals(afterNb6,tracker.snapshot().fen)
        assertTrue("Real Be3 must be recovered without substituting model labels",sawBe3)
    }

    @Test fun actualCameraNb6SequenceKeepsExactPlacementAndStableCandidate() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4"
        val truth = buildString {
            for(c in "r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1") when {
                c=='/' -> Unit
                c.isDigit() -> repeat(c.digitToInt()) { append('.') }
                else -> append(c)
            }
        }
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val initial = tracker.snapshot()
        val filter = ProvisionalMoveFilter()
        var count=0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/nb6-rotated-live.tsv.gz")))
            .bufferedReader().useLines { lines -> lines.forEach { line ->
                val (time,values)=line.split('\t')
                val p=values.split(',').map { it.toFloat() }.toFloatArray()
                val labels=(0 until 64).map { square ->
                    ".PNBRQKpnbrqk"[(0 until 13).maxBy { p[square*13+it] }]
                }.joinToString("")
                assertEquals("physical placement at frame $count",truth,labels)
                val shown=filter.apply(tracker.update(p,time.toLong()),p,time.toLong())
                assertEquals(initial.fen,shown.fen)
                assertEquals(initial.moves,shown.moves)
                if(count>=2) assertEquals("frame $count","Nb6",shown.provisionalSan)
                else assertNull(shown.provisionalSan)
                count++
            } }
        assertEquals(80,count)
    }

    @Test fun measuredAndroidRotatedInputSupportsNb6WithoutInventingAnotherMove() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6 fxe6 Qf3 Nd5 c4"
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val initial = tracker.snapshot()
        val filter = ProvisionalMoveFilter()
        val p = GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/nb6-rotated-90.txt.gz")))
            .bufferedReader().use { it.readText() }.split(',').map { it.toFloat() }.toFloatArray()
        assertTrue(LegalObservationMatcher().matches(initial.fen,p))
        repeat(20) { i ->
            val shown = filter.apply(tracker.update(p,i*900L),p,i*900L)
            assertEquals(initial.fen,shown.fen)
            assertEquals(initial.moves,shown.moves)
            if(i>=2) assertEquals("Nb6",shown.provisionalSan)
        }
    }

    @Test fun realFxe6StaysVisibleDespiteGhostRookWithoutChangingHistory() {
        val seed = "d4 d5 c4 dxc4 e3 Nf6 Bxc4 e6 Nf3 Be7 O-O O-O Qe2 Nc6 Rd1 Bd6 e4 e5 d5 Nd4 Nxd4 exd4 Rxd4 c5 dxc6 bxc6 e5 Bxe5 Rxd8 Rxd8 Nc3 Bxc3 bxc3 Rd1+ Qxd1 Be6 Bxe6"
        val tracker = BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val filter = ProvisionalMoveFilter()
        val initial = tracker.snapshot()
        var count = 0
        GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/fxe6-rotation-live.tsv.gz")))
            .bufferedReader().useLines { lines -> lines.forEach { line ->
                val (time,values) = line.split('\t')
                val p = values.split(',').map { it.toFloat() }.toFloatArray()
                val shown = filter.apply(tracker.update(p,time.toLong()),p,time.toLong())
                assertEquals(initial.fen,shown.fen)
                assertEquals(initial.moves,shown.moves)
                if (count >= 2) assertEquals("frame $count", "fxe6",shown.provisionalSan)
                else assertNull(shown.provisionalSan)
                count++
            } }
        assertEquals(80,count)
    }
}
