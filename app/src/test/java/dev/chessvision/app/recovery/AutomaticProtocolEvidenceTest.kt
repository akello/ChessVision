package dev.chessvision.app.recovery

import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

/** Actual Room payloads from the real-time full-game acceptance run. No synthetic tensors. */
class AutomaticProtocolEvidenceTest {
    @Test fun realTimeOpeningCannotChooseBetweenRemainingLegalHistories() {
        val source = requireNotNull(javaClass.getResourceAsStream("/recovery/full-game-realtime-opening.bin.gz"))
        DataInputStream(GZIPInputStream(source)).use { input ->
            val anchorFen = input.readUTF()
            val frames = List(input.readInt()) {
                val sequence = input.readLong()
                val elapsed = input.readLong()
                val timestamp = input.readLong()
                val bytes = ByteArray(input.readInt()).also(input::readFully)
                RecoveryFrame(sequence, elapsed, timestamp, emptyList(),
                    "e2db0d10-cd9b-4611-a5cf-f455460e265e", encodedInputs = bytes)
            }
            assertEquals(-1, input.read())
            assertEquals(14, frames.size)
            // The live chain expires correctly after the intervening contradictory image.
            assertEquals(3038L, frames.single { it.sequence == 97L }.elapsedMs -
                frames.single { it.sequence == 95L }.elapsedMs)
            val ordinary = HistoryRecovery().recover(anchorFen, frames.filter { it.sequence >= 96 })
            assertEquals("AMBIGUOUS", ordinary.status)
            assertEquals(4, ordinary.paths)
            assertTrue(ordinary.sans.isEmpty())
            // Adding old context helps, but is NOT sufficient proof of a unique sequence.
            val context = HistoryRecovery().recover(anchorFen, frames)
            assertEquals("AMBIGUOUS", context.status)
            assertEquals(2, context.paths)
            assertTrue(context.sans.isEmpty())
        }
    }
    @Test fun transferredSingleStepContextDoesNotInventAnOrderWithoutRepeatedCheckpoints() {
        DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream(
            "/recovery/full-game-single-step-context.bin.gz")))).use { input ->
            val anchor=input.readUTF()
            val frames=List(input.readInt()) {
                val seq=input.readLong();val elapsed=input.readLong();val stamp=input.readLong()
                val bytes=ByteArray(input.readInt()).also(input::readFully)
                RecoveryFrame(seq,elapsed,stamp,emptyList(),"4e26adb6-ea5e-41ae-b2a2-d2e8e0043e8d",encodedInputs=bytes)
            }
            assertEquals(-1,input.read())
            assertEquals((89L..101L).toList(),frames.map { it.sequence })
            val result=HistoryRecovery().recover(anchor,frames)
            assertEquals("AMBIGUOUS",result.status)
            assertEquals(4,result.paths)
            assertTrue(result.sans.isEmpty())
        }
    }
}
