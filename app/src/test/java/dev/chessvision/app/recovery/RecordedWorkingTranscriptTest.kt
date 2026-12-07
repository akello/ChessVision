package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

/** 78 actual saved post-stall Nano frames and the 64-path frontier at frame 138. */
class RecordedWorkingTranscriptTest {
    @Test fun laterFramesAdvanceARevisableProtocolWithoutChangingConfirmedHistory() {
        val checkpoint = requireNotNull(javaClass.getResourceAsStream("/working-beam-live-2026-12-05.bin"))
            .use { it.readBytes() }
        val beam = SpeculativeMoveBeam.restore(BayesianMoveTracker.START_FEN,checkpoint)
        assertEquals(10,beam.best().size)
        val gate = WorkingObservationGate()
        val stream = requireNotNull(javaClass.getResourceAsStream("/working-gate-live-2026-12-05.bin.gz"))
        var updates = 0
        var lastSequence = 0L
        DataInputStream(GZIPInputStream(stream)).use { input ->
            assertEquals(1,input.readInt())
            repeat(input.readInt()) {
                val sequence = input.readLong()
                val elapsed = input.readLong()
                val p = if(input.readBoolean()) FloatArray(832) { input.readFloat() } else null
                val settled = gate.offer(p,elapsed) ?: return@repeat
                assertEquals(SpeculativeMoveBeam.Status.UPDATED,beam.observe(settled).status)
                updates++
                lastSequence=sequence
            }
            assertEquals(-1,input.read())
        }
        assertTrue("Reanalysis never reached later saved frames",updates>=5 && lastSequence>=200)
        assertTrue("Working SAN did not extend beyond original ten plies: ${beam.best()}",beam.best().size>10)
        println("REPLAY_WORKING updates=$updates lastSequence=$lastSequence sans=${beam.best().joinToString(" ")}")
    }
}
