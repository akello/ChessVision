package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.GameHistory
import java.io.DataInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Test
import org.junit.Assert.*

class Legacy117WorkingReplayTest {
    @Test fun fullMeasuredReplayPreserves105PliesButDoesNotConfirmTheUncertainTail() {
        val measured=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/rollback/legacy117-lite.bin.gz")))).use { d ->
            check(d.readInt()==1)
            val out=mutableListOf<WorkingHistoryReplay.Frame>()
            while(true) {
                try { d.readLong() } catch(e:java.io.EOFException) { break }
                val pts=d.readLong();d.readLong();val bytes=ByteArray(d.readInt());d.readFully(bytes)
                out+=WorkingHistoryReplay.Frame(pts,EvidenceCodec.decode(bytes))
            }
            out
        }
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        val trace=mutableListOf<String>()
        WorkingHistoryReplay.ordered(frames()+measured).forEach { frame ->
            replay.accept(frame)
            trace+="${frame.elapsedMs}\t${replay.best().size}\t${replay.lastFit}\t${replay.repairFromMs}\t${replay.rollbacks}\t${replay.repairDiagnostic}\t${replay.best().joinToString(" ")}"
        }
        File("build/reports/legacy117-measured-trace.tsv").apply { parentFile?.mkdirs();writeText(trace.joinToString("\n")) }
        println("LEGACY117_MEASURED pts=${measured.last().elapsedMs} plies=${replay.best().size} fit=${replay.lastFit} SAN=${replay.best().joinToString(" ")}")
        val reference=requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-expected.san"))
            .bufferedReader().use { it.readText().trim().split(" ") }
        assertEquals(552,measured.size)
        assertEquals(reference.take(105),replay.best().take(105))
        assertTrue(replay.anchorMoves.isEmpty())
        assertTrue(replay.needsAdditionalEvidence)
    }
    private fun frames()=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/rollback/legacy117-live.bin.gz")))).use { d ->
        List(d.readInt()) {
            d.readLong();d.readLong();val pts=d.readLong();val selected=d.readInt()
            val bytes=ByteArray(d.readInt());d.readFully(bytes)
            WorkingHistoryReplay.Frame(pts,EvidenceCodec.decode(bytes),selected,GameHistory.sans(d.readUTF()))
        }
    }
    @Test fun originalJournalDoesNotInventMovesDuringTheTwelveMinuteObservationGap() {
        val source=WorkingHistoryReplay.ordered(frames())
        val lastObserved=source.last { it.inputs.any(WorkingHistoryReplay::valid) }.elapsedMs
        val replay=WorkingHistoryReplay(BayesianMoveTracker.START_FEN)
        val trace=mutableListOf<String>()
        var beforeGap=emptyList<String>()
        for(frame in source) {
            replay.accept(frame)
            if(frame.elapsedMs==lastObserved) beforeGap=replay.best()
            trace+="${frame.elapsedMs}\t${replay.best().size}\t${replay.lastFit}\t${replay.repairFromMs}\t${replay.rollbacks}\t${replay.repairDiagnostic}\t${replay.best().joinToString(" ")}"
        }
        File("build/reports/legacy117-trace.tsv").apply { parentFile?.mkdirs();writeText(trace.joinToString("\n")) }
        println("LEGACY117 plies=${replay.best().size} rollbacks=${replay.rollbacks} from=${replay.repairFromMs} fit=${replay.lastFit} SAN=${replay.best().joinToString(" ")}")
        assertTrue(source.last().elapsedMs-lastObserved>700_000)
        assertEquals(beforeGap,replay.best())
        assertTrue(replay.needsAdditionalEvidence)
        assertTrue(requireNotNull(replay.additionalEvidenceFromMs)<=lastObserved)
    }
}
