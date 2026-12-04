package dev.chessvision.app.journal

import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import dev.chessvision.app.session.*

class InitialRecordingBoundaryTest {
    private fun actual(): List<InitialRecordingBoundary.Sample> = DataInputStream(GZIPInputStream(
        requireNotNull(javaClass.getResourceAsStream("/recovery/initial-acquisition.bin.gz")))).use { input ->
        List(input.readInt()) {
            val sequence=input.readLong();val elapsed=input.readLong();val wall=input.readLong();val timestamp=input.readLong()
            val kind=input.readUTF();val fen=input.readUTF();val moves=input.readUTF()
            val after=if(input.readBoolean()) input.readUTF() else null
            val provisional=if(input.readBoolean()) input.readUTF() else null
            val selected=input.readInt();val dropped=input.readInt();val bytes=ByteArray(input.readInt());input.readFully(bytes)
            InitialRecordingBoundary.Sample(sequence,elapsed,wall,timestamp,kind,fen,moves,after,provisional,
                EvidenceCodec.decode(bytes).getOrNull(selected),true,dropped)
        }
    }
    @Test fun actualStartupFindsOnlyTheFirstAcceptedInitialBoard() {
        val samples=actual();val boundary=InitialRecordingBoundary.find(samples)!!
        assertEquals(10L,boundary.sequence);assertEquals(listOf(8L,9L,10L),boundary.witnesses)
        assertNull(InitialRecordingBoundary.find(samples.dropLast(1)))
        // Later returns, even after a hidden knight cycle, never move the start boundary forward.
        assertEquals(boundary,InitialRecordingBoundary.find(samples+samples.last().copy(sequence=100,elapsedMs=999999999)))
    }
    @Test fun lossOfSourceContinuityOrStorageCannotBecomePreparation() {
        val s=actual()
        assertNull(InitialRecordingBoundary.find(s.filter { it.sequence!=2L }))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==3L) it.copy(dropped=1) else it }))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==2L) it.copy(payloadPresent=false) else it }))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==9L) it.copy(imageTimestampNs=s[7].imageTimestampNs) else it }))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==9L) it.copy(elapsedMs=s[7].elapsedMs+4000) else it }))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==2L) it.copy(kind="STALE_HISTORY") else it }))
    }
    @Test fun firstAcceptedMoveCandidateWrongBoardOrMissingSelectionCannotBeSkipped() {
        val s=actual();val end=s.last()
        for(bad in listOf(end.copy(afterMoves="e4"),end.copy(provisional="e4"),end.copy(selected=null),
            end.copy(afterMoves=null),end.copy(kind="UNALIGNED"),end.copy(selected=end.selected!!.copy(sigma=1.0)))) {
            assertNull(InitialRecordingBoundary.find(s.dropLast(1)+bad))
        }
        val wrong=end.selected!!.probabilities!!.copyOf().apply { for(t in 0..12) this[52*13+t]=0f;this[52*13]=1f }
        assertNull(InitialRecordingBoundary.find(s.dropLast(1)+end.copy(selected=end.selected.copy(probabilities=wrong))))
        assertNull(InitialRecordingBoundary.find(s.map { if(it.sequence==2L) it.copy(kind="CONFLICT") else it }))
    }
    @Test fun preStartDoesNotExportCandidateAndLaterDisputesStillLimitPgn() {
        val base=SavedGame("id",0,0)
        val state=GameHistory.replay(base.startFen,"e4 e5 Nf3").copy(provisionalSan="Nc6")
        val issue=ProtocolIssue("prep",1,2,"NO_OBSERVATION","",base.startFen,"PRE_START",2)
        val game=GameHistory.withObservation(base,state,1).copy(uncertainties=listOf(issue))
        val pgn=GameExport.create(game,ExportFormat.PGN).text
        assertTrue(pgn.contains("1. e4 e5 2. Nf3 *"));assertFalse(pgn.contains("Nc6"))
        assertEquals(3,GameExport.verifiedPrefixCount(game))
        for(reason in listOf("NO_OBSERVATION","CAPTURE_PAUSED","PROCESS_INTERRUPTED","CONFLICT","FRAME_GAP")) {
            val later=issue.copy(id="later",reason=reason,state="UNRESOLVED",anchorMoves="e4")
            assertEquals(1,GameExport.verifiedPrefixCount(game.copy(uncertainties=listOf(issue,later))))
        }
        assertTrue(blocksProtocol("UNKNOWN_FUTURE_STATE"))
    }
}
