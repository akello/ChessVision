package dev.chessvision.app.recovery

import org.junit.Assert.*
import org.junit.Test

class LiveRecoverySourcesTest {
    @Test fun freshWindowIsNotStarvedByContinuousDelayedReviewsAndLiteStillGetsAttempts() {
        val schedule=LiveRecoverySources()
        assertNull(schedule.next("run","issue",1,569))
        assertEquals(582L,schedule.next("run","issue",1,582))
        assertNull(schedule.next("run","issue",1,595))
        assertEquals(608L,schedule.next("run","issue",1,608))
    }
    @Test fun newBasisStartsWithRawAndMissingReviewCannotSelectAnOldEndpoint() {
        val schedule=LiveRecoverySources()
        assertNull(schedule.next("run","first",1,569))
        assertNull(schedule.next("run","next",1,582))
        assertNull(schedule.next("run","next",2,595))
        assertNull(schedule.next("new-run","next",2,608))
        assertNull(schedule.next("new-run","next",2,null))
        assertNull(schedule.next("new-run","next",2,621))
        assertEquals(621L,schedule.next("new-run","next",2,621))
    }
}
