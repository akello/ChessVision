package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class HistoryRecoveryTest {
    private val start = BayesianMoveTracker.START_FEN
    private fun vector(fen: String): FloatArray {
        val labels = HistoryRecovery.labels(fen)
        return FloatArray(832) { if (".PNBRQKpnbrqk"[it%13] == labels[it/13]) 1f else 0f }
    }
    private fun input(p: FloatArray, name: String = "board-crop") = MeasuredInput(name,name,"optical-flow",.2,64,
        400,400,0,doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
    private fun frames(fen: String, sequence: Long = 1, time: Long = 1000) = (0..1).map { i ->
        RecoveryFrame(sequence+i,time+i*600,1000000+time+i*600,listOf(input(vector(fen)),input(vector(fen),"full-frame")))
    }
    private fun solver(depth: Int = 4) = HistoryRecovery(depth,1_000_000,30_000)
    @Test fun repeatedReviewBatchesDoNotExhaustCheckpointSlotsOnAStaticBoard() {
        val target=GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen
        val observations=(0..7).flatMap { n ->
            frames(target.replace("PPPP1PqP","PPPP1PPP"),n*4+1L,n*3000+1000L)+
                frames(target,n*4+3L,n*3000+2400L).map { it.copy(reviewBatch="b$n") }
        }
        val result=solver(6).recover(start,observations)
        assertEquals("UNIQUE",result.status)
        assertEquals(listOf("e4","d5","exd5","Qxd5","Nc3","Qxg2"),result.sans)
        assertTrue("Existence probes must stay within the previous search cost",result.nodes in 1..183377)
        assertEquals(listOf(31L,32L),result.frames)
        assertEquals(16,result.rejectedReferences.size)
    }
    @Test fun actualTwoLiteFramesRepairTheRecordedNanoColorError() {
        fun load(name: String, run: String, batch: String?=null): List<RecoveryFrame> =
            java.io.DataInputStream(java.util.zip.GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/recovery/$name.bin.gz")))).use { input ->
                List(input.readInt()) {
                    val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                    val bytes=ByteArray(input.readInt());input.readFully(bytes)
                    RecoveryFrame(seq,elapsed,stamp,dev.chessvision.app.journal.EvidenceCodec.decode(bytes),run,batch)
                }
            }
        val raw=load("hidden-six-g2-wrong-color","nano-run")
        val reviewed=load("hidden-six-g2-lite-review","review-run","measured-batch")
        assertEquals(2,reviewed.size)
        assertTrue(reviewed[1].imageTimestampNs>reviewed[0].imageTimestampNs)
        val result=solver(6).recover(start,raw+reviewed)
        assertEquals("UNIQUE",result.status)
        assertEquals(listOf("e4","d5","exd5","Qxd5","Nc3","Qxg2"),result.sans)
        assertTrue("Existence probes must stay within the previous search cost",result.nodes in 1..183377)
        assertEquals(listOf(EvidenceRef("review-run",3),EvidenceRef("review-run",4)),result.reviewedReferences)
        assertEquals(listOf(EvidenceRef("nano-run",371),EvidenceRef("nano-run",372)),result.rejectedReferences)
    }
    @Test fun reviewedEndpointQuarantinesOnlyProvenUnreachableColors() {
        val moves="e4 d5 exd5 Qxd5 Nc3 Qxg2"
        val target=GameHistory.replay(start,moves).fen
        val wrong=target.replace("PPPP1PqP","PPPP1PPP")
        val original=frames(wrong)
        val review=frames(target,3,2400).map { it.copy(reviewBatch="batch") }
        val raw=original.first().inputs.first().probabilities!!.copyOf()
        val result=solver(6).recover(start,original+review)
        assertEquals("UNIQUE",result.status);assertEquals(moves.split(" "),result.sans)
        assertTrue(result.historical)
        assertEquals(listOf(EvidenceRef("",1),EvidenceRef("",2)),result.rejectedReferences)
        assertEquals(listOf(EvidenceRef("",3),EvidenceRef("",4)),result.reviewedReferences)
        assertArrayEquals(raw,original.first().inputs.first().probabilities,0f)
        assertNotEquals("UNIQUE",solver(6).recover(start,original+review.map { it.copy(reviewBatch=null) }).status)
        val cutoff=HistoryRecovery(6,result.nodes-1,30000).recover(start,original+review)
        assertEquals("BUDGET_EXHAUSTED",cutoff.status);assertTrue(cutoff.sans.isEmpty())
    }
    @Test fun liteCannotEraseReachableEarlierPositionOrUseMixedBatches() {
        val target=GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen
        val review=frames(target,3,2400).map { it.copy(reviewBatch="batch") }
        val conflict=frames(GameHistory.replay(start,"a4 a5").fen)
        val result=solver(6).recover(start,conflict+review)
        assertNotEquals("UNIQUE",result.status);assertTrue(result.rejectedReferences.isEmpty())
        assertEquals("WAITING_FOR_EVIDENCE",solver(6).recover(start,review.mapIndexed { i,f -> f.copy(reviewBatch="b$i") }).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver(6).recover(start,review.map { it.copy(inputs=it.inputs.take(1)) }).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver(6).recover(start,review.mapIndexed { i,f -> f.copy(runId="r$i") }).status)
    }
    @Test fun aWrongObservedTypeIsNotProofThatColorsAreUnreachable() {
        val fen="7k/P7/8/8/8/8/8/7K w - - 0 1"
        val target=GameHistory.replay(fen,"a8=N").fen
        val bad=frames(target).map { f -> f.copy(inputs=f.inputs.map { x -> x.copy(probabilities=x.probabilities!!.copyOf().apply {
            for(t in 1..6) this[t]=1f/6
        }) }) }
        val review=frames(target,3,2400).map { it.copy(reviewBatch="batch") }
        val result=solver(1).recover(fen,bad+review)
        assertEquals("NO_PATH",result.status);assertTrue(result.rejectedReferences.isEmpty())
    }
    @Test fun sixHiddenPliesWithForcedCaptureOrder() {
        val moves="e4 d5 exd5 Qxd5 Nc3 Qxg2"
        val result=solver(6).recover(start,frames(GameHistory.replay(start,moves).fen))
        println("six ply nodes=${result.nodes} status=${result.status} paths=${result.paths}")
        assertEquals("UNIQUE",result.status);assertEquals(moves.split(" "),result.sans)
        assertEquals(6,result.horizon)
    }
    @Test fun sixPlyHorizonMustNotReuseAUniqueFourPlyProof() {
        val result=solver(6).recover(start,frames(GameHistory.replay(start,"e4 d5 exd5").fen))
        println("expanded three nodes=${result.nodes} status=${result.status} paths=${result.paths}")
        assertTrue(result.status in setOf("AMBIGUOUS","BUDGET_EXHAUSTED"));assertTrue(result.sans.isEmpty())
        assertEquals("UNIQUE",solver(4).recover(start,frames(GameHistory.replay(start,"e4 d5 exd5").fen)).status)
    }
    @Test fun longOcclusionDoesNotConsumeTheEvidenceWindowOrJoinNonconsecutiveFrames() {
        val target=GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen
        val visible=frames(target,7201,1801000)
        val hidden=(1L..7200L).asSequence().map { RecoveryFrame(it,it*250,it*250,emptyList()) }
        val result=solver(6).recover(start,hidden+visible.asSequence())
        assertEquals("UNIQUE",result.status);assertEquals(listOf(7201L,7202L),result.frames)
        val broken=visible.mapIndexed { i,f -> f.copy(sequence=if(i==0) 7201 else 7203) }
        assertEquals("WAITING_FOR_EVIDENCE",solver(6).recover(start,broken).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver(6).recover(start,visible+RecoveryFrame(7203,1802000,1802000,emptyList())).status)
    }
    @Test fun longReadCannotDiscardAnEarlierContradictoryCheckpoint() {
        val early=frames(GameHistory.replay(start,"a4 a5").fen)
        val hidden=(3L..7200L).asSequence().map { RecoveryFrame(it,it*250+2000,it*250+2000,emptyList()) }
        val late=frames(GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen,7201,1901000)
        val result=solver(6).recover(start,early.asSequence()+hidden+late.asSequence())
        assertNotEquals("UNIQUE",result.status);assertTrue(result.sans.isEmpty())
    }
    @Test fun readingHasItsOwnBudgetAndDoesNotFallBackToAnIncompleteWindow() {
        var clock=0L
        val source=frames(GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen)
        val result=HistoryRecovery(nanoTime={ clock.also { clock+=400_000_000 } }).recover(start,source)
        assertEquals("BUDGET_EXHAUSTED",result.status);assertTrue(result.sans.isEmpty())
        val tooLong=(1L..100001L).asSequence().map { RecoveryFrame(it,it*250,it*250,emptyList()) }+source.asSequence()
        assertEquals("WINDOW_LIMIT",HistoryRecovery(nanoTime={0L}).recover(start,tooLong).status)
    }
    @Test fun sixPlyProofRequiresCompletingTheWholeSearchEvenAfterFindingTheRightPath() {
        val source=frames(GameHistory.replay(start,"e4 d5 exd5 Qxd5 Nc3 Qxg2").fen)
        val complete=solver(6).recover(start,source)
        assertEquals("UNIQUE",complete.status)
        val stopped=HistoryRecovery(6,complete.nodes-1,30000).recover(start,source)
        assertEquals("BUDGET_EXHAUSTED",stopped.status);assertTrue(stopped.sans.isEmpty())
    }
    @Test fun actualWrongColorQueenAfterSixHiddenPliesCannotProduceAProtocol() {
        // Physical truth, confirmed by user on 2026-12-04: black queen g2 after
        // e4 d5 exd5 Qxd5 Nc3 Qxg2. Every recorded variant instead reads white on g2.
        val stream=requireNotNull(javaClass.getResourceAsStream("/recovery/hidden-six-g2-wrong-color.bin.gz"))
        val frames=java.io.DataInputStream(java.util.zip.GZIPInputStream(stream)).use { input ->
            List(input.readInt()) {
                val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val bytes=ByteArray(input.readInt());input.readFully(bytes)
                RecoveryFrame(seq,elapsed,stamp,dev.chessvision.app.journal.EvidenceCodec.decode(bytes))
            }
        }
        assertEquals(6,frames.size)
        frames.forEach { f -> f.inputs.forEach { measured ->
            val p=requireNotNull(measured.probabilities);val g2=54*13
            assertTrue((1..6).sumOf { p[g2+it].toDouble() } > (0..12).sumOf { p[g2+it].toDouble() }*.5)
        } }
        val result=solver(6).recover(start,frames)
        assertEquals("NO_PATH",result.status);assertTrue(result.sans.isEmpty())
    }
    @Test fun actualJournalWindowRecoversHiddenCaptureWithoutEditingAnyMeasuredVector() {
        val stream=requireNotNull(javaClass.getResourceAsStream("/recovery/hidden-capture.bin.gz"))
        val frames=java.io.DataInputStream(java.util.zip.GZIPInputStream(stream)).use { input ->
            List(input.readInt()) {
                val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val bytes=ByteArray(input.readInt());input.readFully(bytes)
                RecoveryFrame(seq,elapsed,stamp,dev.chessvision.app.journal.EvidenceCodec.decode(bytes))
            }
        }
        val result=solver().recover(start,frames)
        assertEquals("UNIQUE",result.status);assertEquals(listOf("e4","d5","exd5"),result.sans)
        assertEquals(listOf(372L,373L),result.frames)
        assertTrue(frames.any { it.inputs.none { p -> p.probabilities!=null } })
    }
    @Test fun recoversThreeMissingPliesWithCaptureAndKeepsMeasuredTypesIndependent() {
        val final = GameHistory.replay(start,"e4 d5 exd5").fen
        val observations = frames(final)
        // A stationary white bishop classified as a pawn must not decide this path.
        observations.forEach { f -> f.inputs.forEach { x -> x.probabilities!![61*13+3]=0f; x.probabilities[61*13+1]=1f } }
        val result=solver().recover(start,observations)
        println("three ply nodes=${result.nodes} status=${result.status}")
        assertEquals("UNIQUE",result.status);assertEquals(listOf("e4","d5","exd5"),result.sans)
    }
    @Test fun fourMissingPliesKeepCaptureOrder() {
        val final = GameHistory.replay(start,"e4 d5 exd5 Qxd5").fen
        val result=solver().recover(start,frames(final))
        assertEquals("UNIQUE",result.status)
        assertEquals(listOf("e4","d5","exd5","Qxd5"),result.sans)
    }
    @Test fun identicalFinalPositionDoesNotEraseDifferentMoveOrders() {
        val final = GameHistory.replay(start,"e4 e5 Nf3").fen
        val result=solver().recover(start,frames(final))
        assertEquals("AMBIGUOUS",result.status);assertTrue(result.paths>=2)
        val first = GameHistory.replay(start,"e4 e5").fen
        val resolved=solver().recover(start,frames(first)+frames(final,3,2400))
        assertEquals("UNIQUE",resolved.status);assertEquals(listOf("e4","e5","Nf3"),resolved.sans)
    }
    @Test fun returnToSameBoardCannotProveThatNoMovesOccurred() {
        val result=solver().recover(start,frames(start))
        assertEquals("AMBIGUOUS",result.status) // Includes Nf3 Nf6 Ng1 Ng8, among others.
    }
    @Test fun orderedCheckpointsStillPermitHiddenCyclesWithinSixPlies() {
        val sparse="7k/7p/8/8/8/8/P7/7K w - - 0 1"
        val observations=frames(GameHistory.replay(sparse,"a3").fen)+
            frames(GameHistory.replay(sparse,"a3 h6").fen,3,2400)
        val result=solver(6).recover(sparse,observations)
        assertEquals("AMBIGUOUS",result.status)
        assertTrue(result.paths>1); assertTrue(result.sans.isEmpty())
    }
    @Test fun laterPauseRequiresMoreEvidenceThanCastleAndBishopDevelopment() {
        val anchor=GameHistory.replay(start,"e4 e5 Nf3 Nc6 Bb5 a6 Bxc6").fen
        val moves=listOf("dxc6","O-O","Bg4","h3")
        val observations=moves.indices.map { i ->
            frames(GameHistory.replay(anchor,moves.take(i+1).joinToString(" ")).fen,i*2+1L,1000+i*2000L)
        }
        val ambiguous=solver(6).recover(anchor,observations.take(3).flatten())
        assertEquals("AMBIGUOUS",ambiguous.status); assertTrue(ambiguous.sans.isEmpty())
        val proof=solver(6).recover(anchor,observations.flatten())
        assertEquals("UNIQUE",proof.status); assertEquals(moves,proof.sans)
    }
    @Test fun differentRunsNeverSupplyHalfOfEachOthersWitnessPair() {
        val f=frames(GameHistory.replay(start,"e4 d5 exd5").fen)
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,listOf(f[0].copy(runId="old"),f[1].copy(runId="new"))).status)
        // The same sequence number and a reset elapsed clock are not a fresh endpoint.
        val old=f.map { it.copy(runId="old") }
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,old+f[0].copy(runId="new",elapsedMs=10,imageTimestampNs=10)).status)
    }
    @Test fun previousRunStillConstrainsOrderAndNewRunSuppliesItsOwnFreshPair() {
        val old=frames(GameHistory.replay(start,"e4 e5").fen).map { it.copy(runId="old") }
        val fresh=frames(GameHistory.replay(start,"e4 e5 Nf3").fen,time=10).map { it.copy(runId="new") }
        val result=solver().recover(start,old+fresh)
        assertEquals(listOf("e4","e5","Nf3"),result.sans);assertEquals("new",result.lastRunId)
        assertEquals(listOf(EvidenceRef("old",1),EvidenceRef("old",2),EvidenceRef("new",1),EvidenceRef("new",2)),result.references)
        assertEquals("AMBIGUOUS",solver().recover(start,fresh).status)
    }
    @Test fun fastConsecutiveFramesAccumulateSupportInsteadOfWaitingForeverForASlowFrame() {
        val base=frames(GameHistory.replay(start,"e4 d5 exd5").fen).first()
        val fast=(0..2).map { base.copy(sequence=it+1L,elapsedMs=1000L+it*350,imageTimestampNs=1000000L+it*350) }
        val result=solver().recover(start,fast)
        assertEquals("UNIQUE",result.status);assertEquals(listOf(1L,3L),result.frames)
    }
    @Test fun incompleteSearchCannotBecomeAProof() {
        val result=HistoryRecovery(4,2,30000).recover(start,frames(GameHistory.replay(start,"e4 d5 exd5").fen))
        assertEquals("BUDGET_EXHAUSTED",result.status);assertTrue(result.sans.isEmpty())
    }
    @Test fun needsTwoInputsOnEachOfTwoDistinctFramesWithGoodGeometry() {
        val f=frames(GameHistory.replay(start,"e4 d5 exd5").fen)
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,f.map { it.copy(inputs=it.inputs.take(1)) }).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,f.map { it.copy(imageTimestampNs=1) }).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,f.map { it.copy(inputs=it.inputs.map { p -> p.copy(sigma=1.0) }) }).status)
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,f+RecoveryFrame(3,2500,2500000,emptyList())).status)
        // Two callbacks for one physical input do not corroborate each other.
        assertEquals("WAITING_FOR_EVIDENCE",solver().recover(start,f.map { it.copy(inputs=listOf(it.inputs[0],it.inputs[0])) }).status)
    }
    @Test fun promotionNeedsObservedTypeAndEnPassantUsesLegalRemoval() {
        val fen="7k/P7/8/8/8/8/8/7K w - - 0 1"
        val promoted=GameHistory.replay(fen,"a8=N").fen
        val result=solver(1).recover(fen,frames(promoted))
        assertEquals(listOf("a8=N"),result.sans)
        val uncertain=frames(promoted).map { f -> f.copy(inputs=f.inputs.map { x ->
            x.copy(probabilities=x.probabilities!!.copyOf().apply { for(t in 1..6) this[t]=1f/6 }) }) }
        assertNotEquals("UNIQUE",solver(1).recover(fen,uncertain).status)
        val ep=GameHistory.replay(start,"e4 a6 e5 d5").fen
        assertEquals(listOf("exd6"),solver(1).recover(ep,frames(GameHistory.replay(ep,"exd6").fen)).sans)
        val castle="r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1"
        assertEquals(listOf("O-O"),solver(1).recover(castle,frames(GameHistory.replay(castle,"O-O").fen)).sans)
    }
}
