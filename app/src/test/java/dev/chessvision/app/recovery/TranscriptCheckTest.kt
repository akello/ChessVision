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
}
