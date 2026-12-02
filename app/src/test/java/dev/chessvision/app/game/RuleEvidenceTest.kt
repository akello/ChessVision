package dev.chessvision.app.game

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class RuleEvidenceTest {
    private fun probabilities(fen: String): FloatArray {
        val p=FloatArray(832) { .001f/12 }
        var square=0
        for(c in fen.substringBefore(' ')) when {
            c=='/' -> Unit
            c.isDigit() -> repeat(c.digitToInt()) { p[square++*13]=.999f }
            else -> p[square++*13+".PNBRQKpnbrqk".indexOf(c)]=.999f
        }
        return p
    }

    @Test fun groupLikelihoodDoesNotGuessPromotionAndAcceptsEachObservedType() {
        val before="4k3/P7/8/8/8/8/8/4K3 w - - 0 1"
        val ambiguous=probabilities("P3k3/8/8/8/8/8/8/4K3")
        val unknown=BayesianMoveTracker(before,requireOccupancyEvidence=true)
        repeat(20) { i ->
            val result=unknown.update(ambiguous,i*600L)
            assertEquals(before,result.fen)
            assertNull(result.provisionalSan)
        }
        for(san in listOf("a8=Q+","a8=R+","a8=B","a8=N")) {
            val board=Board().apply { loadFromFen(before) }
            check(board.doMove(MoveList(before).apply { loadFromSan(san) }.single()))
            val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
            repeat(20) { tracker.update(probabilities(board.fen),it*600L) }
            assertEquals(before,tracker.snapshot().fen)
            assertEquals(san,tracker.snapshot().provisionalSan)
        }
    }

    @Test fun captureRecoveryRequiresWholeBoardAndFreshConsecutiveFrames() {
        val before="6k1/p4rp1/2p1p2p/2PnB3/8/6Q1/P4PPP/R5K1 w - - 4 27"
        val rows=GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/after-be5-live.tsv.gz")))
            .bufferedReader().use { it.readLines() }.filter { it.startsWith("Rxg7\t") }
        for(missingRook in listOf(true,false)) {
            val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
            val filter=ProvisionalMoveFilter()
            rows.forEachIndexed { index,line ->
                val p=line.substringAfterLast('\t').split(',').map(String::toFloat).toFloatArray()
                if(missingRook) repeat(13) { p[56*13+it]=if(it==0) 1f else 0f }
                val time=index*(if(missingRook) 850L else 3500L)
                val result=filter.apply(tracker.update(p,time),p,time)
                assertEquals(before,result.fen)
                assertNull(result.provisionalSan)
            }
        }
    }

    @Test fun wholeBoardRecoveryCanReopenAPathAfterACompetingProvisionalDominated() {
        val before="6k1/p4rp1/2p1p2p/2PnB3/8/6Q1/P4PPP/R5K1 w - - 4 27"
        val tracker=BayesianMoveTracker(before,requireOccupancyEvidence=true)
        val competing=probabilities("6k1/p4rp1/2p1p2p/2Pn4/5B2/6Q1/P4PPP/R5K1")
        repeat(400) { tracker.update(competing,it*850L) }
        assertEquals(before,tracker.snapshot().fen)
        assertEquals("Bf4",tracker.snapshot().provisionalSan)
        val rows=GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/after-be5-live.tsv.gz")))
            .bufferedReader().use { it.readLines() }.filter { it.startsWith("Rxg7\t") }
        rows.forEach { line ->
            val (_,time,values)=line.split('\t')
            tracker.update(values.split(',').map(String::toFloat).toFloatArray(),time.toLong())
        }
        assertEquals("6k1/p4rB1/2p1p2p/2Pn4/8/6Q1/P4PPP/R5K1 b - - 0 27",tracker.snapshot().fen)
        assertEquals("Rxg7",tracker.snapshot().provisionalSan)
    }
}
