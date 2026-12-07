package dev.chessvision.app.video

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.recovery.RecoveryFrame
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Test

/** Immutable saved Lite outputs; expected SAN is used for evaluation only. */
class RecordedVideoReviewTest {
    private fun replay(resource:String,expected:String,complete:Boolean) {
        val sans=expected.split(' ')
        val history=VideoHistory(BayesianMoveTracker.START_FEN,minStableMs=VideoHistory.POSTGAME_STABLE_MS) { moves,_ ->
            assertEquals("Incorrect intermediate proof",sans.take(moves.size),moves)
        }
        DataInputStream(GZIPInputStream(requireNotNull(javaClass.getResourceAsStream(resource)))).use { input ->
            repeat(input.readInt()) {
                val seq=input.readLong();val pts=input.readLong();val bytes=ByteArray(input.readInt());input.readFully(bytes)
                history.accept(RecoveryFrame(seq,pts/1000,pts*1000,emptyList(),"saved-lite",encodedInputs=bytes))
            }
            assertEquals(-1,input.read())
        }
        history.finish()
        assertEquals(sans,history.sans)
        if(complete) assertEquals("UNIQUE",history.status)
        else assertEquals("AMBIGUOUS",history.status) // Keep the useful prefix, never claim a completed proof.
    }
    @Test fun kingCaptureIntermediateEmptySquareDoesNotFreezeRemainingGame() = replay("/review-1833-lite.bin.gz",
        "e4 e5 Bc4 Nc6 Nf3 Nf6 Ng5 d5 exd5 Nxd5 Nxf7 Kxf7 Qf3+ Kg8 Bxd5+ Qxd5 Qxd5+ Be6 Qxe6#",true)
    @Test fun rookCaptureTransientDisappearanceRetainsAllFoundMovesDespiteAmbiguousTail() = replay("/review-1703-lite.bin.gz",
        "d4 d5 e4 dxe4 d5 Nf6 Bc4 e6 dxe6 Bxe6 Qxd8+ Kxd8 Bxe6 fxe6 Be3 Nc6 Nc3 Bb4 O-O-O+ Kc8 Nb5 a6 Nd4 Nxd4 Bxd4 Rd8 a3 Ba5 b4 Bb6 Bxb6 cxb6 Rxd8+ Kxd8 Ne2 b5 Nd4 Ke7 f3 exf3 Nxf3 h5",false)
}
