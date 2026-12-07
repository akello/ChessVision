package dev.chessvision.app.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveFrameSelectorTest {
    @Test fun sparseChangingPositionsRemainAvailableWithoutPretendingTheyAreSettled() {
        val times=LongArray(150) { it*2000L }
        val changes=DoubleArray(150) { 3.0 }
        assertArrayEquals(intArrayOf(149),ArchiveFrameSelector.choose(times,changes))
        assertArrayEquals(IntArray(150) { it },ArchiveFrameSelector.choose(times,changes,includeSparseFrames=true))
    }
    @Test fun postgamePairsSpanLongerTemporalCheckAndKeepBriefPositionEvidence() {
        val times=LongArray(31) { it*100L }
        val selected=ArchiveFrameSelector.choose(times,DoubleArray(31),minPairMs=1500)
        assertTrue(times[selected.last()]-times[selected.first()]>=1500)
        assertArrayEquals(intArrayOf(0,1),ArchiveFrameSelector.choose(longArrayOf(0,700),doubleArrayOf(0.0,0.0),minPairMs=1500))
    }
    @Test fun keepsSettledPairsAndFinalDisturbance() {
        val times=longArrayOf(0,700,1400,1500,1800,2500,3200,3300)
        val changes=doubleArrayOf(0.0,.2,.2,12.0,.3,.3,.3,9.0)
        val selected=ArchiveFrameSelector.choose(times,changes)
        assertArrayEquals(intArrayOf(1,2,5,6,7),selected)
        assertTrue(times[selected[1]]-times[selected[0]] in 600..3000)
    }

    @Test fun longQuietIntervalGetsIntermediateEvidence() {
        val times=LongArray(31) { it*1000L }
        val changes=DoubleArray(31) { if(it==0) 0.0 else .2 }
        val selected=ArchiveFrameSelector.choose(times,changes)
        assertTrue(selected.size>=6)
        assertTrue(selected.any { times[it] in 10_000..12_000 })
        assertTrue(selected.any { times[it] in 20_000..22_000 })
    }
}
