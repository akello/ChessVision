package dev.chessvision.app.game

import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.GameHistory
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class ObservedMoveSequenceTest {
    @Test fun contextReferenceSurvivesContradictionOnlyAsEvidenceAndResetsWithHistory() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        fun frame(s:String,t:Long)=LiveObservationGate.update(tracker,filter,matcher,measured(s),t)
        frame("e4",1000);frame("e4 e5",1700);frame("e4 e5 Nf3",2400)
        assertEquals(1000L,tracker.observedContextStart())
        frame("e4 e5 Nf3 Nc6",3100)
        assertEquals(listOf("e4"),GameHistory.sans(tracker.snapshot().moves))
        assertEquals(1700L,tracker.observedContextStart())
        val reference=tracker.observedContextStart()
        LiveObservationGate.update(tracker,filter,matcher,null,7000)
        assertEquals(1700L,reference) // caller can journal this SOURCE before expiration
        assertNull(tracker.observedContextStart())
        assertFalse(tracker.acceptsObservedContinuation(measured("e4 e5 Nf3 Nc6"),7001))
        tracker.replaceMoves("d4")
        assertNull(tracker.observedContextStart())
        assertNull(BeamMoveTracker().observedContextStart())
    }
    private fun measured(sans: String): FloatArray {
        val labels=HistoryRecovery.labels(GameHistory.replay(BayesianMoveTracker.START_FEN,sans).fen)
        return FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
    }
    @Test fun actualFullGameJournalUnsticksFirstMovesWithoutInventingContinuation() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val expected=javaClass.getResourceAsStream("/recovery/full-game-expected.san")!!.bufferedReader()
            .use { it.readText().trim().split(Regex("\\s+")) }
        DataInputStream(GZIPInputStream(javaClass.getResourceAsStream("/full-game-selected.bin.gz")!!)).use { input ->
            repeat(input.readInt()) {
                val sequence=input.readInt();val now=input.readLong()
                val p=if(input.readBoolean()) FloatArray(832){input.readFloat()} else null
                if(sequence<3) return@repeat
                val state=LiveObservationGate.update(tracker,filter,matcher,p,now)
                val played=GameHistory.sans(state.moves)
                assertEquals("sequence $sequence must not invent a move",expected.take(played.size),played)
                if(sequence==160) assertEquals(listOf("e4","e5","Nf3","Nc6"),played)
            }
        }
    }
    @Test fun rapidIndividuallySeenMovesConfirmOnlyAfterThreeFreshReplyWitnesses() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val chain=listOf("e4","e5","Nf3","Nc6","Bc4")
        for(i in chain.indices) {
            val state=LiveObservationGate.update(tracker,filter,matcher,measured(chain.take(i+1).joinToString(" ")),i*700L)
            assertEquals(chain.take((i-2).coerceAtLeast(0)),GameHistory.sans(state.moves))
        }
    }
    @Test fun actualNativeOpeningAdvancesElevenPliesAndAbstainsAfterLongUnobservedGap() {
        val expected="e4 e5 Nf3 Nc6 Bc4 Bc5 Nc3 Nf6 d3 d6 Bg5".split(" ")
        for (resource in listOf("full-game-native-opening","full-game-native-alternative")) {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        DataInputStream(GZIPInputStream(javaClass.getResourceAsStream("/$resource.bin.gz")!!)).use { input ->
            repeat(input.readInt()) {
                val now=input.readLong();val corroborated=input.readBoolean()
                val p=if(input.readBoolean()) FloatArray(832){input.readFloat()} else null
                val state=LiveObservationGate.update(tracker,filter,matcher,p,now,corroborated)
                val played=GameHistory.sans(state.moves)
                assertEquals("No invented continuation at $now",expected.take(played.size),played)
                if(now==105202L || now==120202L) assertEquals(expected,played)
            }
        }
        }
    }
    @Test fun observedChainPreservesLegalCastlesCapturesAndEnPassant() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val chain="e4 a6 e5 d5 exd6 cxd6 Nf3 Nf6 Be2 e6 O-O Be7 d4 O-O Nc3".split(" ")
        chain.indices.forEach { i ->
            val state=LiveObservationGate.update(tracker,filter,matcher,measured(chain.take(i+1).joinToString(" ")),i*700L)
            assertEquals(chain.take((i-2).coerceAtLeast(0)),GameHistory.sans(state.moves))
        }
        repeat(3) { LiveObservationGate.update(tracker,filter,matcher,measured(chain.joinToString(" ")),(chain.size+it)*700L) }
        assertEquals(chain.dropLast(1),GameHistory.sans(tracker.snapshot().moves))
    }
    @Test fun promotionNeedsMeasuredDistinguishingType() {
        val initial="7k/P7/8/8/8/8/8/7K w - - 0 1"
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true,startFen=initial)
        val seq=ObservedMoveSequence()
        fun vector(s:String):FloatArray {
            val labels=HistoryRecovery.labels(GameHistory.replay(initial,s).fen)
            return FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
        }
        val ambiguous=vector("a8=N").apply { for(i in 1..6) this[i]=1f/6 }
        repeat(4) { assertTrue(seq.observe(tracker.snapshot(),ambiguous,it*700L).isEmpty()) }
        assertNull(seq.consistentAt)
        assertTrue(seq.observe(tracker.snapshot(),vector("a8=N"),2800).isEmpty())
        assertTrue(seq.observe(tracker.snapshot(),vector("a8=N Kg7"),3500).isEmpty())
        assertTrue(seq.observe(tracker.snapshot(),vector("a8=N Kg7"),4200).isEmpty())
        assertEquals(listOf("a8=N"),seq.observe(tracker.snapshot(),vector("a8=N Kg7"),4900))
    }
    @Test fun falseSingleObservationRepeatedTimestampGapAndManualEditDoNotProvideVotes() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        fun frame(s:String,t:Long)=LiveObservationGate.update(tracker,filter,matcher,measured(s),t)
        frame("e4",0);frame("",700);frame("",1400);assertEquals("",tracker.snapshot().moves)
        frame("e4",2100);frame("e4 e5",2800)
        repeat(5){frame("e4 e5 Nf3",2800)}
        assertEquals("",tracker.snapshot().moves)
        LiveObservationGate.update(tracker,filter,matcher,null,7000)
        repeat(3){frame("e4 e5 Nf3 Nc6",7700+it*700L)}
        assertEquals("",tracker.snapshot().moves)
        tracker.replaceMoves("d4")
        repeat(3){frame("e4 e5 Nf3 Nc6",10000+it*700L)}
        assertEquals(listOf("d4"),GameHistory.sans(tracker.snapshot().moves))
    }
    @Test fun unseenTwoMoveJumpCannotSeedTheSequence() {
        val seq=ObservedMoveSequence();val state=BeamMoveTracker(requireOccupancyEvidence=true).snapshot()
        repeat(5) { assertTrue(seq.observe(state,measured("e4 e5"),it*700L).isEmpty()) }
        assertNull(seq.consistentAt)
    }
    @Test fun recordedLoneFalseRf3Gxf3CannotSeedTheObservedChain() {
        // Exact existing Android negative fixture, not a generated expected position.
        val p=GZIPInputStream(javaClass.getResourceAsStream("/qxg7-false-recovery.txt.gz")!!)
            .bufferedReader().use { it.readText() }.split(',').map(String::toFloat).toFloatArray()
        val fen="6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27"
        val state=BeamMoveTracker(requireOccupancyEvidence=true,startFen=fen).snapshot()
        val seq=ObservedMoveSequence()
        repeat(20) { assertTrue(seq.observe(state,p,it*700L,corroborated=false).isEmpty()) }
        assertNull(seq.consistentAt)
    }
    @Test fun corroboratedPairStillNeedsThreeFreshFramesAndCannotConfirmItsLastMove() {
        val seq=ObservedMoveSequence();val state=BeamMoveTracker(requireOccupancyEvidence=true).snapshot()
        assertTrue(seq.observe(state,measured("e4 e5"),0,true).isEmpty())
        assertTrue(seq.observe(state,measured("e4 e5"),700,true).isEmpty())
        assertEquals(listOf("e4"),seq.observe(state,measured("e4 e5"),1400,true))
        val conflicted=ObservedMoveSequence()
        conflicted.observe(state,measured("e4 e5"),0,true)
        conflicted.observe(state,measured("e4 e5 Nf3 Nc6 Bc4"),700,true) // beyond two plies: reset, not a guessed path
        assertTrue(conflicted.observe(state,measured("e4 e5"),1400,true).isEmpty())
        assertTrue(conflicted.observe(state,measured("e4 e5"),2100,true).isEmpty())
    }

    @Test fun incoherentFrameClearsVotesButFreshLegalContinuationCanRecover() {
        val seq=ObservedMoveSequence();val state=BeamMoveTracker(requireOccupancyEvidence=true).snapshot()
        seq.observe(state,measured("e4"),0)
        seq.observe(state,measured("e4 e5"),700)
        val corrupt=measured("e4 e5").apply { this[0]=1f;this[10]=0f } // missing a8 rook, no legal explanation
        assertTrue(seq.observe(state,corrupt,1400).isEmpty());assertNull(seq.consistentAt)
        assertTrue(seq.observe(state,measured("e4 e5 Nf3"),2100).isEmpty())
        assertTrue(seq.observe(state,measured("e4 e5 Nf3 Nc6"),2800).isEmpty())
        assertEquals(listOf("e4","e5"),seq.observe(state,measured("e4 e5 Nf3 Nc6"),3500))
        val alternative=ObservedMoveSequence()
        alternative.observe(state,measured("e4"),0)
        alternative.observe(state,measured("d4"),700) // any contradiction revokes every support vote
        repeat(2) { assertTrue(alternative.observe(state,measured("e4 e5"),1400+it*700L,true).isEmpty()) }
    }
    @Test fun sustainedDifferentLegalPositionExpiresTheOldHypothesisWithoutConfirmingIt() {
        val state=BeamMoveTracker(requireOccupancyEvidence=true).snapshot()
        val seq=ObservedMoveSequence()
        seq.observe(state,measured("e4"),0)
        for(t in listOf(700L,1400L,2100L,2800L)) {
            assertTrue(seq.observe(state,measured("d4"),t).isEmpty())
        }
        assertTrue(seq.observe(state,measured("d4"),3500).isEmpty())
        assertTrue(seq.observe(state,measured("d4 d5"),4200).isEmpty())
        assertTrue(seq.observe(state,measured("d4 d5"),4900).isEmpty())
        assertEquals(listOf("d4"),seq.observe(state,measured("d4 d5"),5600))
    }
    @Test fun onePlausibleFalseReplyCannotEraseTheObservedParentOrBecomeConfirmed() {
        val seed="e4 e5 Nf3 Nc6 Bc4"
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true).apply { replaceMoves(seed) }
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val expected="$seed Bc5 Nc3 Nf6".split(" ")
        val observations=listOf("Bc5","Bc5 Nc3","Bc5 Nc3 a6",
            "Bc5 Nc3 Nf6","Bc5 Nc3 Nf6","Bc5 Nc3 Nf6",
            "Bc5 Nc3 Nf6 d3","Bc5 Nc3 Nf6 d3","Bc5 Nc3 Nf6 d3")
        observations.forEachIndexed { i,s ->
            val state=LiveObservationGate.update(tracker,filter,matcher,measured("$seed $s"),i*700L)
            val played=GameHistory.sans(state.moves)
            assertEquals(expected.take(played.size),played)
        }
        assertEquals(expected,GameHistory.sans(tracker.snapshot().moves))
    }
    @Test fun conflictingFreshHistoriesBlockTheirDifferentStepUntilTheUnsupportedOneExpires() {
        val tracker=BeamMoveTracker(requireOccupancyEvidence=true)
        val matcher=LegalObservationMatcher();val filter=ProvisionalMoveFilter()
        val frames=listOf("e4","e4 c5","e4 e5","e4 e5","e4 e5",
            "e4 e5 Nf3","e4 e5 Nf3","e4 e5 Nf3")
        frames.forEachIndexed { i,s ->
            val state=LiveObservationGate.update(tracker,filter,matcher,measured(s),i*700L,corroborated=true)
            val played=GameHistory.sans(state.moves)
            assertFalse("c5" in played)
            if(i<=5) assertFalse("e5 cannot beat the still-fresh c5 history by ranking", "e5" in played)
        }
        assertEquals(listOf("e4","e5"),GameHistory.sans(tracker.snapshot().moves))
    }

}
