package dev.chessvision.app.video

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class VideoSeekDeviceTest {
    @Test fun lateRangeStartsAtRequestedMediaTimeWithoutReadingOpening() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val file=File(context.filesDir,"recordings/chessvision-0cd7e886-52c9-4a28-99f3-dba97552bd0c.mp4")
        assumeTrue(file.isFile)
        val started=SystemClock.elapsedRealtime()
        val times=mutableListOf<Long>()
        VideoFrames(file).read(startUs=1_480_000_000,endUs=1_485_000_000,stepUs=1_000_000,
            cancelled={SystemClock.elapsedRealtime()-started>30_000}) { sample ->
            times+=sample.ptsUs
            assertTrue(sample.bitmap.width>0 && sample.bitmap.height>0)
        }
        assertTrue(times.size in 4..6)
        assertTrue(times.first() in 1_480_000_000..1_480_100_000)
        assertTrue(times.last()<=1_485_000_000)
        assertTrue(times.zipWithNext().all { (a,b)->b>a })
        android.util.Log.i("ChessVision","VIDEO_SEEK_TEST samples=${times.size} elapsedMs=${SystemClock.elapsedRealtime()-started}")
    }
}
