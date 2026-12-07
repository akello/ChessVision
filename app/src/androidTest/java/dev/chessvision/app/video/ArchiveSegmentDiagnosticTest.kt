package dev.chessvision.app.video

import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.recovery.HistoryRecovery
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** One-off diagnostic on the archived 149–215 s real-game window; remove after result. */
class ArchiveSegmentDiagnosticTest {
    @Test fun reviewRealIssueWindow() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val out=File(context.filesDir,"diagnostic/segment-result.txt")
        val prefix="e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6".split(' ')
        val fen="r1bqkb1r/ppp2ppp/3P1n2/4p1N1/2Bn4/8/PPPP1PPP/RNBQK2R b KQkq - 0 6"
        var processed=0;var total=0;var status="START";var sans=prefix
        var eligible=0
        val history=VideoHistory(fen)
        out.writeText("")
        ArchiveObservations(context,"diagnostic","segment.mp4").use { observations ->
            repeat(1000) { step ->
                val progress=observations.process { frame ->
                    if(HistoryRecovery().endpointKey(frame)!=null) eligible++
                    history.accept(frame)
                }
                if(progress.processed>0 && progress.state=="READY") history.finish()
                processed=progress.processed;total=progress.total;status=progress.state;sans=prefix+history.sans
                if(step%5==0 || processed==total)
                    out.appendText("step=$step processed=$processed/$total state=$status history=${history.status} endpoints=$eligible sans=${sans.joinToString(" ")}\n")
                if(processed==total || status in setOf("MALFORMED_ARCHIVE","NO_ANCHOR","ARCHIVE_CHANGED")) return@use
            }
        }
        assertEquals("$status, ${sans.joinToString(" ")}",total,processed)
    }
}
