package dev.chessvision.app.camera

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.Point
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class FrameArchiveDeviceTest {
    @Test fun rollingArchiveKeepsNewFramesAfterBudgetAndIndexRemainsReadable() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString();val clip="chessvision-${UUID.randomUUID()}.mp4"
        val bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
        val random=java.util.Random(42)
        bitmap.setPixels(IntArray(4096) { 0xff000000.toInt() or random.nextInt(0xffffff) },0,64,0,0,64,64)
        val encoded=java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG,92,it) }.size()
        val budget=encoded*12L
        val archive=FrameArchive(context,game,clip,budget)
        val folder=File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}")
        try {
            repeat(60) { n -> archive.offer(bitmap,n*1000L,n+1L,0);Thread.sleep(25) }
            archive.close();assertTrue(FrameArchive.awaitForGame(game))
            val scan=FrameArchive.scan(context,game,clip)
            assertEquals(0,scan.malformedRows)
            assertEquals(0L,scan.rows.first().elapsedMs)
            assertEquals(59_000L,scan.rows.last().elapsedMs)
            assertTrue(scan.rows.sumOf { it.file.length() }<=budget)
            assertTrue(File(folder,"frames.tsv").readText().contains("EVICT"))
            assertTrue(scan.evictedFrames>0)
        } finally { archive.close();archive.awaitClosed(5000);bitmap.recycle();folder.parentFile!!.deleteRecursively() }
    }

    @Test fun verifiedAnchorPersistsAtArchiveResolution() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val archive=FrameArchive(context,game,clip)
        val bitmap=Bitmap.createBitmap(1600,1200,Bitmap.Config.ARGB_8888)
        val fit=BoardFit(listOf(Point(100.0,100.0),Point(500.0,100.0),
            Point(500.0,500.0),Point(100.0,500.0)),64,0.2)
        try {
            archive.offerAnchor(bitmap,0,fit)
            archive.close()
            assertTrue(archive.awaitClosed(5_000))
            val anchor=FrameArchive.anchor(context,game,clip)
            assertNotNull(anchor)
            assertEquals(80.0,requireNotNull(anchor).fit.corners[0].x,0.001)
            assertEquals(400.0,anchor.fit.corners[2].y,0.001)
            val image=android.graphics.BitmapFactory.decodeFile(anchor.image.absolutePath)
            assertEquals(1280,image.width);assertEquals(960,image.height)
            image.recycle()
        } finally {
            bitmap.recycle();archive.close()
            File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}").deleteRecursively()
        }
    }
    @Test fun saturatedWriterRecordsDroppedCaptureSequence() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val archive=FrameArchive(context,game,clip)
        val bitmap=Bitmap.createBitmap(1280,960,Bitmap.Config.ARGB_8888)
        val folder=File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}")
        try {
            repeat(40) { n -> archive.offer(bitmap,n*100L,n+1L,0) }
            archive.close()
            val deadline=SystemClock.elapsedRealtime()+5_000
            var scan=FrameArchive.scan(context,game,clip)
            while(scan.droppedByQueue==0L && SystemClock.elapsedRealtime()<deadline) {
                Thread.sleep(50);scan=FrameArchive.scan(context,game,clip)
            }
            assertTrue("Queue overflow was not recorded",scan.droppedByQueue>0)
            assertEquals(0,scan.malformedRows)
        } finally { bitmap.recycle();archive.close();folder.deleteRecursively() }
    }
    @Test fun sizeLimitIsRecordedWithoutCreatingPartialImage() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val archive=FrameArchive(context,game,clip,1)
        val bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
        val folder=File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}")
        try {
            archive.offer(bitmap,0,1,0)
            archive.close()
            val index=File(folder,"frames.tsv")
            val deadline=SystemClock.elapsedRealtime()+5_000
            while(!index.readText().contains("LIMIT") && SystemClock.elapsedRealtime()<deadline) Thread.sleep(50)
            assertTrue(index.readText().contains("LIMIT\t1\t0"))
            val scan=FrameArchive.scan(context,game,clip)
            assertTrue(scan.limited)
            assertTrue(scan.rows.isEmpty())
            assertEquals(0,scan.malformedRows)
            assertTrue(folder.listFiles()!!.none { it.extension=="jpg" || it.extension=="tmp" })
        } finally { bitmap.recycle();archive.close();folder.deleteRecursively() }
    }
    @Test fun copiedImagesHaveRecoverableTimestampsAndCompleteJpegs() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val archive=FrameArchive(context,game,clip)
        val bitmap=Bitmap.createBitmap(320,240,Bitmap.Config.ARGB_8888)
        val base=SystemClock.elapsedRealtimeNanos()
        try {
            repeat(8) { n ->
                bitmap.eraseColor(if(n<3) 0xff242424.toInt() else 0xffbbbbbb.toInt())
                archive.offer(bitmap,n*150L,base+n*150_000_000L,90)
                Thread.sleep(70)
            }
            archive.close()
            val deadline=SystemClock.elapsedRealtime()+5_000
            while(archive.rows().size<4 && SystemClock.elapsedRealtime()<deadline) Thread.sleep(50)
            val rows=archive.rows()
            assertTrue("No archived images",rows.size>=4)
            assertTrue(rows.zipWithNext().all { (a,b) -> b.sequence>a.sequence && b.elapsedMs>a.elapsedMs && b.timestampNs>a.timestampNs })
            assertTrue(rows.all { it.rotation==90 && it.file.length()>100 })
            assertTrue(rows.all { row -> BitmapFactoryDecode.isImage(row.file) })
            val reopened=FrameArchive.scan(context,game,clip)
            assertEquals(rows.map { it.sequence },reopened.rows.map { it.sequence })
            assertFalse(reopened.limited)
            assertEquals(0,reopened.malformedRows)
        } finally {
            bitmap.recycle();archive.close()
            File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}").deleteRecursively()
        }
    }
    @Test fun largeCameraFrameIsArchivedAtHigherResolution() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val game=UUID.randomUUID().toString()
        val clip="chessvision-${UUID.randomUUID()}.mp4"
        val archive=FrameArchive(context,game,clip)
        val bitmap=Bitmap.createBitmap(1920,1080,Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff808080.toInt())
            archive.offer(bitmap,0,SystemClock.elapsedRealtimeNanos(),0)
            archive.close()
            assertTrue(archive.awaitClosed(5_000))
            val row=archive.rows().single()
            val saved=android.graphics.BitmapFactory.decodeFile(row.file.absolutePath)
            assertEquals(1280,saved.width)
            assertEquals(720,saved.height)
            saved.recycle()
        } finally {
            bitmap.recycle();archive.close()
            File(context.filesDir,"frame-archives/$game/${clip.removeSuffix(".mp4")}").deleteRecursively()
        }
    }
    private object BitmapFactoryDecode {
        fun isImage(file: File)=android.graphics.BitmapFactory.decodeFile(file.absolutePath)?.let { image ->
            val valid=image.width==320 && image.height==240
            image.recycle();valid
        } ?: false
    }
}
