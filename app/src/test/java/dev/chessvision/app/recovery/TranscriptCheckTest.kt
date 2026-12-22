package dev.chessvision.app.recovery

import dev.chessvision.app.video.ReplayOutcome
import org.junit.Assert.*
import org.junit.Test

class TranscriptCheckTest {
    @Test fun duplicatesAndOcclusionDoNotVote() {
        val guard=TranscriptCheck()
        guard.observe(0,false)
        guard.observe(2000,false)
        guard.observe(2000,false)
        guard.observe(3000,null)
        guard.observe(4000,false)
        guard.observe(6000,false)
        assertNull(guard.divergenceMs)
        guard.observe(8000,false)
        assertEquals(4000L,guard.divergenceMs)
        guard.observe(9000,true)
        assertNotNull(guard.divergenceMs)
        guard.observe(10000,true)
        assertNull(guard.divergenceMs)
    }

    @Test fun finalMatchCannotClearMiddleConflict() {
        val end=ReplayOutcome.assess(listOf("e4"),listOf("e4"),0,10000L,10000L,false,true)
        assertEquals(ReplayOutcome.End.HISTORY_CONFLICT,end.end)
        assertEquals(end,ReplayOutcome.parse(end.state))
    }

    @Test fun transientExchangeClearsOnlyAfterTwoTimelyMatches() {
        fun exchange()=TranscriptCheck.HistoricalGuard().apply {
            for(ms in listOf(0L,3991L,7245L,10867L,13995L))
                assertNull(accept(ms,false,setOf("occlusion-$ms")))
        }
        val check=exchange()
        assertNull(check.accept(17242,true,emptySet()))
        assertEquals(0L,check.finish())
        assertNull(check.accept(20993,true,emptySet()))
        assertNull(check.finish())
        assertEquals(0L,exchange().accept(25000,true,emptySet()))
        val stable=TranscriptCheck.HistoricalGuard()
        assertNull(stable.accept(10,false,setOf("other")))
        assertNull(stable.accept(2010,false,setOf("other")))
        assertEquals(10L,stable.accept(4010,false,setOf("other")))
    }
}
