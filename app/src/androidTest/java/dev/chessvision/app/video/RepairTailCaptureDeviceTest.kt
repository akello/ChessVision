package dev.chessvision.app.video

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.journal.EvidenceCodec
import java.io.File
import java.io.DataOutputStream
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Explicit diagnostic: real measured tensors only; does not edit any game. */
class RepairTailCaptureDeviceTest {
    @Test fun measureAdditionalHistoricalFrames() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("measureRepairTail")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val gameId="041e3a23-40fb-4e6a-ac5c-44401334009c"
        val clip="chessvision-0cd7e886-52c9-4a28-99f3-dba97552bd0c.mp4"
        val source=File(context.filesDir,"recordings/$clip")
        val file=File(context.filesDir,"repair-tail-lite.bin")
        val started=SystemClock.elapsedRealtime()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeInt(1)
            VideoLiteObservations(context).read(source,"repair-tail",startUs=1_580_000_000,
                sampleStepUs=3_000_000,anchor=FrameArchive.anchor(context,gameId,clip),
                cancelled={SystemClock.elapsedRealtime()-started>15*60_000}) { f ->
                out.writeLong(f.sequence);out.writeLong(f.elapsedMs);out.writeLong(f.imageTimestampNs)
                val bytes=EvidenceCodec.encode(f.inputs);out.writeInt(bytes.size);out.write(bytes);out.flush()
                android.util.Log.i("ChessVision","REPAIR_TAIL seq=${f.sequence} pts=${f.elapsedMs} elapsed=${SystemClock.elapsedRealtime()-started}")
            }
        }
    }
}
