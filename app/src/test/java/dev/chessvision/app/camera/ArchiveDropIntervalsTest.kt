package dev.chessvision.app.camera

import org.junit.Assert.*
import org.junit.Test

class ArchiveDropIntervalsTest {
    @Test fun threeMissingEarlyFramesDoNotDiscardAllLaterPhotos() {
        assertEquals(listOf(901L..1399),ArchiveDropIntervals.map(listOf(8L to 900L,12L to 1400L,200L to 298000L),listOf(9L..11)))
    }
    @Test fun missingHeadAndTailRemainUnboundedUntilANeighborExists() {
        assertEquals(listOf(0L..99,201L..Long.MAX_VALUE),ArchiveDropIntervals.map(listOf(3L to 100L,4L to 200L),listOf(1L..2,5L..8)))
        assertEquals(listOf(0L..Long.MAX_VALUE),ArchiveDropIntervals.map(emptyList(),listOf(1L..3)))
    }
}
