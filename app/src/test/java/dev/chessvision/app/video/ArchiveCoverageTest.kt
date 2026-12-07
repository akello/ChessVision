package dev.chessvision.app.video

import org.junit.Assert.*
import org.junit.Test

class ArchiveCoverageTest {
    @Test fun fullArchiveLimitKeepsUsefulPrefixAndReadsOnlyMissingTail() {
        val plan=ArchiveCoverage.plan((0L..298_000L step 1000).toList(),2_091_000)
        assertEquals(listOf(ArchiveCoverage.Range(ArchiveCoverage.Source.JPEG,0,298_000),
            ArchiveCoverage.Range(ArchiveCoverage.Source.VIDEO,298_001,2_091_000)),plan)
    }
    @Test fun resumeSkipsSavedPrefixAndGapsRemainExplicit() {
        val plan=ArchiveCoverage.plan(listOf(0,1000,2000,8000,9000),12_000,1500)
        assertEquals(listOf(ArchiveCoverage.Range(ArchiveCoverage.Source.VIDEO,1500,1999),
            ArchiveCoverage.Range(ArchiveCoverage.Source.JPEG,2000,2000),
            ArchiveCoverage.Range(ArchiveCoverage.Source.VIDEO,2001,7999),
            ArchiveCoverage.Range(ArchiveCoverage.Source.JPEG,8000,9000),
            ArchiveCoverage.Range(ArchiveCoverage.Source.VIDEO,9001,12000)),plan)
    }
    @Test fun noArchiveUsesVideoAndCompletedRangeDoesNoWork() {
        assertEquals(listOf(ArchiveCoverage.Range(ArchiveCoverage.Source.VIDEO,500,1000)),
            ArchiveCoverage.plan(emptyList(),1000,500))
        assertTrue(ArchiveCoverage.plan(listOf(0,1000),1000,1001).isEmpty())
    }
}
