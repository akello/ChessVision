package dev.chessvision.app.video

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.GameHistory
import java.io.DataInputStream
import java.io.EOFException
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

class RecordedVideoHistoryTest {
    @Test fun denseFinalTailKeepsTheLastStableLiteCheckpoint() {
        val frames=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/video-final-dense-tail.bin.gz")))).use { input ->
            val run=input.readUTF()
            buildList {
                while(true) {
                    val sequence=try { input.readLong() } catch(_:EOFException) { break }
                    val timestamp=input.readLong();val bytes=ByteArray(input.readInt()).also(input::readFully)
                    add(RecoveryFrame(sequence,timestamp/1_000_000,timestamp,emptyList(),run,encodedInputs=bytes))
                }
            }
        }
        val prefix="e4 e5 Bc4 Nc6 Qh5 g6 Qf3 f5 exf5 Nd4 Qg3 Qf6 Na3 Nxf5 Qb3 Nge7 Nf3"
        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,prefix).fen
        val result=HistoryRecovery(minStableMs=600).recover(fen,frames)
        assertEquals("UNIQUE",result.status)
        assertEquals(listOf("d5","Bd3","d4"),result.sans)
        assertEquals(309L,result.references.last().sequence)
    }
    @Test fun originalReachableContradictionCannotBeDiscardedForADesiredCompleteProtocol() {
        val frames=DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-original-reachable-conflict.bin.gz")))).use { input ->
            val run=input.readUTF()
            List(input.readInt()) {
                val sequence=input.readLong();val elapsed=input.readLong();val timestamp=input.readLong()
                val bytes=ByteArray(input.readInt()).also(input::readFully)
                RecoveryFrame(sequence,elapsed,timestamp,emptyList(),run,encodedInputs=bytes)
            }
        }
        val expected=requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-expected.san")).bufferedReader().use { it.readText().trim().split(Regex("\\s+")) }
        // Oracle is an audit input only; it does not produce or select any video history.
        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,expected.take(34).joinToString(" ")).fen
        val probe=HistoryRecovery().colorReachability(fen,frames)
        assertEquals("COLOR_REACHABLE",probe.status)
        assertTrue(probe.sans.isEmpty())
        val audit=OriginalVideoAudit.audit(fen,expected.drop(34),frames.asSequence())
        assertFalse(audit.accepted)
        assertTrue(audit.rejected.isEmpty())
    }
    @Test fun denseMeasuredOpeningRecoversBeyondTheFourPlyRealtimeFailure() {
        val proofs=mutableListOf<List<String>>()
        val history=VideoHistory(BayesianMoveTracker.START_FEN) { sans,_ -> proofs+=sans }
        var count=0;var last=-1L
        DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-dense-video-opening.bin.gz")))).use { input ->
            val run=input.readUTF()
            while(true) {
                val sequence=try { input.readLong() } catch(end:EOFException) { break }
                val timestamp=input.readLong();val bytes=ByteArray(input.readInt()).also(input::readFully)
                assertTrue(timestamp>last);last=timestamp;count++
                history.accept(RecoveryFrame(sequence,timestamp/1_000_000,timestamp,emptyList(),run,encodedInputs=bytes))
            }
        }
        history.finish()
        val expected="e4 e5 Nf3 Nc6 Bc4 Bc5 Nc3 Nf6 d3 d6 Bg5 Be6 Bxe6".split(' ')
        assertEquals(413,count)
        assertTrue("Measured video must recover at least Be6: ${history.status} ${history.sans}",history.sans.size>=12)
        assertEquals(expected.take(history.sans.size),history.sans)
        assertTrue(proofs.all { it==expected.take(it.size) })
    }
}
