package dev.chessvision.app.camera

import org.junit.Assert.*
import org.junit.Test

class ArchiveRetentionTest {
    @Test fun ninetyMinuteGameRetainsBeginningRecentEndAndBoundedTimeline() {
        var entries=emptyList<ArchiveRetention.Entry>()
        val budget=100_000L
        repeat(21_600) { i -> // four frames/sec, enough to fill the budget repeatedly
            entries=entries+ArchiveRetention.Entry(i.toLong(),i*250L,100)
            if(entries.sumOf { it.bytes }>budget) {
                val deleted=ArchiveRetention.evictions(entries,budget*85/100).map { it.sequence }.toSet()
                entries=entries.filterNot { it.sequence in deleted }
            }
            assertTrue(entries.sumOf { it.bytes }<=budget)
        }
        assertEquals(0L,entries.first().elapsedMs)
        assertEquals(5_399_750L,entries.last().elapsedMs)
        // Continuous whole-game coverage, not just a ring containing its ending.
        assertTrue(entries.zipWithNext().maxOf { (a,b)->b.elapsedMs-a.elapsedMs }<120_000)
        val oldDensity=entries.count { it.elapsedMs<5_300_000 }.toDouble()/5300
        val recentDensity=entries.count { it.elapsedMs>=5_310_000 }.toDouble()/90
        assertTrue(recentDensity>oldDensity)
    }
    @Test fun denseRecentWindowCannotEraseThreeMinutesOfEarlierRealTimestamps() {
        // Recorded archive: ~8.5 fps, ~400 KiB JPEG; 90 dense seconds alone
        // exceeds 256 MiB. The previous oldest-first policy left a 200 s gap.
        val source=requireNotNull(javaClass.getResourceAsStream("/rollback/latest-archive-index.tsv"))
            .bufferedReader().use { it.readLines().drop(1) }.mapNotNull { line ->
                val p=line.split('\t')
                if(p.size!=7) null else ArchiveRetention.Entry(p[0].toLong(),p[1].toLong(),p[6].toLong())
            }
        for(mib in listOf(64,256)) {
            val limit=mib*1024L*1024;var kept=emptyList<ArchiveRetention.Entry>()
            for(entry in source) {
                if(kept.sumOf { it.bytes }+entry.bytes>limit) {
                    val remove=ArchiveRetention.evictions(kept+entry,limit*85/100).map { it.sequence }.toSet()
                    kept=kept.filterNot { it.sequence in remove }
                }
                kept=kept+entry
                assertTrue(kept.sumOf { it.bytes }<=limit)
            }
            assertEquals(source.first(),kept.first());assertEquals(source.last(),kept.last())
            assertTrue("${mib}MiB lost temporal coverage",kept.zipWithNext().maxOf { (a,b)->b.elapsedMs-a.elapsedMs }<16_500)
        }
    }
    @Test fun noDeletionUnderBudgetAndNoMutationOfInput() {
        val entries=List(10) { ArchiveRetention.Entry(it.toLong(),it*1000L,100) }
        assertTrue(ArchiveRetention.evictions(entries,1000).isEmpty())
        assertEquals(10,entries.size)
    }

    @Test fun measuredMoveSurvivesThinningBeforeRecentUnmarkedImages() {
        val frames=List(200){i-> ArchiveRetention.Entry(i.toLong(),i*101L,100L,1000L+i) }
        val target=5000L
        val victim=ArchiveRetention.evictions(frames,target).first()
        val evicted=ArchiveRetention.evictions(frames,target,setOf(victim.timestampNs))
        assertFalse(victim in evicted)
        assertTrue((frames-evicted.toSet()).sumOf { it.bytes }<=target)
    }
}
