package dev.chessvision.app.video

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.vision.*
import java.io.*
import java.util.zip.GZIPInputStream
import org.junit.Test
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Same decoded PTS and previously verified geometry, no reference SAN input. */
class LiteSavedVariantsTest {
    @Test fun measureAlternativeInputsOfSavedFrames() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("savedVariants")=="true")
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val wanted=args.getString("pts","1551066,1602066,1683166").split(",").map(String::toLong).toSet()
        val rows=mutableListOf<Triple<Long,Long,List<MeasuredInput>>>()
        // AAPT expands .gz assets and exposes their uncompressed .bin name.
        DataInputStream(instrumentation.context.assets.open("rollback/legacy117-lite.bin")).use { d ->
            assertEquals(1,d.readInt())
            while(true) {
                try { d.readLong() } catch(e:EOFException) { break }
                val pts=d.readLong();val timestamp=d.readLong();val bytes=ByteArray(d.readInt());d.readFully(bytes)
                if(pts in wanted) rows+=Triple(pts,timestamp,EvidenceCodec.decode(bytes))
            }
        }
        assertEquals(wanted.size,rows.size)
        val file=File(context.filesDir,"recordings/chessvision-34b1f73d-ab94-4c51-a487-d431b814666b.mp4")
        val root=File(context.filesDir,"legacy117-variants").apply { mkdirs() }
        DataOutputStream(File(root,"measurements.bin").outputStream().buffered()).use { out ->
            out.writeInt(1)
            LiteReviewEngine(context,LiteReviewEngine.postGameThreads).use { lite ->
                for((pts,timestamp,inputs) in rows) {
                    val measured=inputs.first()
                    VideoFrames(file).read(startUs=timestamp/1000,endUs=timestamp/1000,
                        denseTerminal=false) { sample ->
                        assertEquals(timestamp,sample.ptsUs*1000)
                        assertEquals(measured.width,sample.bitmap.width);assertEquals(measured.height,sample.bitmap.height)
                        val g=measured.geometry
                        val fit=BoardFit((0..3).map { Point(g[4+it*2],g[5+it*2]) },measured.inliers,measured.sigma)
                        val alternatives=mutableListOf<MeasuredInput>()
                        for(padding in listOf<Double?>(null,.05,.15)) {
                            val base=if(padding==null) sample.bitmap else requireNotNull(PieceCrop.create(sample.bitmap,fit,padding))
                            try {
                                for(rotation in listOf(0,90,180,270)) {
                                    if(rotation==0 && padding!=.05) continue // already measured
                                    val image=if(rotation==0) base else Bitmap.createBitmap(base,0,0,base.width,base.height,
                                        Matrix().apply { postRotate(rotation.toFloat()) },true)
                                    try {
                                        val name="lite-${padding ?: "full"}-r$rotation"
                                        alternatives+=measured.copy(pieceInput=name,probabilities=lite.classify(image))
                                    } finally { if(image!==base) image.recycle() }
                                }
                            } finally { if(base!==sample.bitmap) base.recycle() }
                        }
                        val bytes=EvidenceCodec.encode(alternatives)
                        out.writeLong(rows.indexOfFirst { it.first==pts }.toLong()+1);out.writeLong(pts);out.writeLong(timestamp)
                        out.writeInt(bytes.size);out.write(bytes);out.flush()
                    }
                }
            }
        }
    }
}
