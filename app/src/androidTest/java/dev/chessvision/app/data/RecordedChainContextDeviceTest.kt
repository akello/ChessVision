package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.session.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream

class RecordedChainContextDeviceTest {
    @Test fun recordedSourceAndEntireDisputeSurviveRoomAndRecoverOnlyAtFreshEndpoint() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val db=Room.inMemoryDatabaseBuilder(instrumentation.targetContext,GameDatabase::class.java).build()
        try {
            DataInputStream(instrumentation.context.assets.open("recovery/full-game-chain-context.bin")).use { input ->
                val run=input.readUTF();val anchorFen=input.readUTF();val anchorMoves=input.readUTF()
                val contextSequence=input.readLong();val issueSequence=input.readLong()
                val repository=RoomGameRepository(db)
                val service=SessionService(repository);service.load();service.create(anchorMoves);service.resume()
                val game=service.current!!;val basis=game.snapshot()
                assertEquals(anchorFen,basis.fen)
                val frames=List(input.readInt()) {
                    val seq=input.readLong();val elapsed=input.readLong();val wall=input.readLong();val stamp=input.readLong()
                    val kind=input.readUTF();val selected=input.readInt()
                    val bytes=ByteArray(input.readInt()).also(input::readFully)
                    FrameEvidence(seq,elapsed,wall,stamp,kind,basis,basis,EvidenceCodec.decode(bytes),selected)
                }
                assertEquals(-1,input.read())
                val source=frames.single { it.sequence==contextSequence }
                val journal=RoomEvidenceJournal(db)
                journal.start(run,game,source.elapsedMs-1,source.wallMs-1)
                journal.append(run,frames.map { if(it.sequence==issueSequence) it.copy(chainContextElapsedMs=source.elapsedMs) else it })
                val issue=db.journal().pendingIssues(game.id).single()
                assertEquals(contextSequence,issue.startSequence)
                val window=RecoveryWindows(db).evidence(issue,run)!!.toList()
                assertEquals(frames.map { it.sequence },window.map { it.sequence })
                window.zip(frames).forEach { (saved,original) ->
                    assertArrayEquals(EvidenceCodec.encode(original.inputs),saved.encodedInputs)
                }
                val result=HistoryRecovery().recover(issue.anchorFen,window)
                assertEquals("UNIQUE",result.status)
                // Evaluation only: the actual saved basis and measured inputs drove the search.
                assertEquals(listOf("Be6","Bxe6","fxe6","O-O","h6"),result.sans)
                // Context may precede the actual error. An older endpoint cannot resolve it.
                assertNull(RecoveryWindows(db).load(issue,run,contextSequence))
                val futureRoot=issue.copy(id="$run:${frames.last().sequence+1}")
                db.journal().issues(listOf(issue.copy(state="RESOLVED"),futureRoot))
                val revision=db.journal().revisionCount(game.id)
                assertFalse(repository.applyRecovery(db,HistoryBasis.of(game),revision,futureRoot,result,
                    frames.last().wallMs,run,frames.last().elapsedMs))
                db.journal().issues(listOf(issue,futureRoot.copy(state="RESOLVED")))
                val nestedMoves=anchorMoves+" Be6 Bxe6"
                val nested=issue.copy(id="$run:140",startSequence=135,
                    anchorMoves=nestedMoves,anchorFen=GameHistory.replay(game.startFen,nestedMoves).fen)
                val future=issue.copy(id="$run:${frames.last().sequence+2}",startSequence=135)
                // A legal but different SAN prefix must not be covered by the proof.
                val wrongMoves=anchorMoves+" O-O"
                val wrong=issue.copy(id="$run:141",startSequence=135,
                    anchorMoves=wrongMoves,anchorFen=GameHistory.replay(game.startFen,wrongMoves).fen)
                db.journal().issues(listOf(nested,future,wrong))
                assertFalse(repository.applyRecovery(db,HistoryBasis.of(game),revision,issue,result,
                    frames.last().wallMs+3001,run,frames.last().elapsedMs+3001))
                assertEquals(11,repository.get(game.id)!!.moves.size)
                assertTrue(repository.applyRecovery(db,HistoryBasis.of(game),revision,issue,result,
                    frames.last().wallMs,run,frames.last().elapsedMs))
                assertEquals(16,repository.get(game.id)!!.moves.size)
                val issues=db.journal().issues(game.id).associateBy { it.id }
                assertEquals("RESOLVED",issues.getValue(issue.id).state)
                assertEquals("RESOLVED",issues.getValue(nested.id).state)
                assertNotEquals("RESOLVED",issues.getValue(future.id).state)
                assertNotEquals("RESOLVED",issues.getValue(wrong.id).state)
                assertTrue(GameExport.verifiedPrefixCount(repository.get(game.id)!!)<16)
            }
        } finally { db.close() }
    }
}
