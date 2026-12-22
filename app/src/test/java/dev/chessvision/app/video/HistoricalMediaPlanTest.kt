package dev.chessvision.app.video

import org.junit.Assert.*
import org.junit.Test

class HistoricalMediaPlanTest {
    private val cache=HistoricalMediaPlan.Source.CACHE
    private val jpeg=HistoricalMediaPlan.Source.JPEG
    private val video=HistoricalMediaPlan.Source.VIDEO
    private fun r(s:HistoricalMediaPlan.Source,a:Long,b:Long)=HistoricalMediaPlan.Range(s,a,b)

    @Test fun cacheThenPhotosThenOnlyMissingVideoWithBoundedEnd() {
        assertEquals(listOf(r(cache,1000,4000),r(jpeg,4001,7000),r(video,7001,9000)),
            HistoricalMediaPlan.plan(listOf(0,2000,4000),listOf(4001,5000,7000,11000),12000,1000,9000))
    }
    @Test fun resumingInsideCachedCoverageDoesNotDecodeItsPrefixAgain() {
        assertEquals(listOf(r(cache,1500,2500)),
            HistoricalMediaPlan.plan(listOf(1000,3000),emptyList(),10000,1500,2500))
    }
    @Test fun sparsePhotosDoNotHideMissingIntervalsAndCacheWinsAtSameTime() {
        assertEquals(listOf(r(jpeg,0,0),r(video,1,9999),r(cache,10000,10000),r(video,10001,11999),r(jpeg,12000,12000)),
            HistoricalMediaPlan.plan(listOf(10000),listOf(0,10000,12000),12000))
    }
    @Test fun absentImagesAndExpiredCacheHaveExplicitVideoFallback() {
        assertEquals(listOf(r(video,5000,8000)),HistoricalMediaPlan.plan(listOf(0),emptyList(),10000,5000,8000))
        assertTrue(HistoricalMediaPlan.plan(emptyList(),emptyList(),1000,2000).isEmpty())
    }
    @Test fun everyMillisecondBelongsToExactlyOneSourceWithinRequestedWindow() {
        val plan=HistoricalMediaPlan.plan(listOf(0,1000,10000,11000),listOf(2000,3000,7000,8000,12000),13000,500,12500)
        assertEquals(500L,plan.first().fromMs);assertEquals(12500L,plan.last().throughMs)
        assertTrue(plan.zipWithNext().all { (a,b)->a.throughMs+1==b.fromMs })
        assertTrue(plan.all { it.fromMs<=it.throughMs })
    }
    @Test fun shortQueueDropFallsBackOnlyBetweenItsNeighboringPhotographs() {
        assertEquals(listOf(r(jpeg,0,900),r(video,901,1399),r(jpeg,1400,4000)),
            HistoricalMediaPlan.plan(emptyList(),listOf(0,900,1400,2000,3000,4000),4000,
                unavailableJpeg=listOf(901L..1399)))
        assertEquals(listOf(r(cache,0,4000)),HistoricalMediaPlan.plan(listOf(0,4000),listOf(0,4000),4000,
            unavailableJpeg=listOf(901L..1399)))
    }
    @Test fun actual75PlyArchiveEarlyDropDoesNotDisableItsFiveMinuteTail() {
        val lines=requireNotNull(javaClass.getResourceAsStream("/rollback/latest-archive-index.tsv"))
            .bufferedReader().use { it.readLines() }
        val rows=lines.map { it.split('\t') }.filter { it.size==7 && it[0].toLongOrNull()!=null }
            .map { it[0].toLong() to it[1].toLong() }
        val drops=lines.filter { it.startsWith("DROP\t") }.map { line ->
            val fields=line.split('\t');fields[1].toLong()..fields[2].toLong()
        }
        val gaps=dev.chessvision.app.camera.ArchiveDropIntervals.map(rows,drops)
        assertEquals(listOf(848L..1317),gaps)
        assertEquals(listOf(r(jpeg,292090,298231),r(video,298232,306231)),
            HistoricalMediaPlan.plan(emptyList(),rows.map { it.second },2091200,292090,306231,gaps))
    }

    @Test fun refinementUsesPhotosInsideVideoCacheWithoutDecodingVideoAgain() {
        val cacheTimes=listOf(0L,2000L,4000L,6000L)
        val photos=listOf(1000L,2000L,3000L)
        assertEquals(listOf(r(cache,0,999),r(jpeg,1000,3000),r(cache,3001,6000)),
            HistoricalMediaPlan.plan(cacheTimes,photos,6000,refineJpegTimes=emptyList()))
        assertFalse(HistoricalMediaPlan.plan(cacheTimes,photos,6000,refineJpegTimes=photos)
            .any { it.source!=cache })
    }
}
