package dev.chessvision.app.recovery

import dev.chessvision.app.journal.MeasuredInput
import org.junit.Test
import dev.chessvision.app.session.*
import org.junit.Assert.*

class WorkingReplayCoverageTest {
    @Test fun hintAcceptsSeenMoveOrObservedReplyButRejectsMissingAndStale() {
        val game=SavedGame("test",0,0)
        val hint=WorkingHint(HistoryBasis.of(game),1,emptyList(),"e4")
        hint.validate(game,1)
        assertEquals(200L,hint.locate(listOf(position(100,""),position(200,"e4"),position(500,"e4 e5"))) {})
        assertEquals(500L,hint.locate(listOf(position(100,""),position(500,"e4 e5"))) {})
        assertThrows(IllegalArgumentException::class.java) { hint.locate(listOf(position(100,""),position(500,"d4 d5"))) {} }
        assertThrows(IllegalArgumentException::class.java) { hint.validate(game,2) }
        assertThrows(IllegalArgumentException::class.java) { hint.copy(move="e5").validate(game,1) }
        val changed=game.copy(moves=listOf(SavedMove("d4",1)))
        assertThrows(IllegalArgumentException::class.java) { hint.copy(basis=HistoryBasis.of(changed)).validate(changed,1) }
    }

    @Test fun unrelatedPhantomAllowedButChangedSquaresMustBeVisibleTogether() {
        val game=SavedGame("test",0,0)
        val hint=WorkingHint(HistoryBasis.of(game),0,emptyList(),"e4")
        val f=position(100,"e4")
        fun phantom(square:Int):MeasuredInput {
            val input=f.inputs.single()
            val p=requireNotNull(input.probabilities).copyOf()
            p.fill(0f,square*13,square*13+13)
            p[square*13+7]=1f
            return input.copy(probabilities=p)
        }
        assertEquals(100L,hint.locate(listOf(f.copy(inputs=listOf(phantom(38))))) {})
        assertThrows(IllegalArgumentException::class.java) {
            hint.locate(listOf(f.copy(inputs=listOf(phantom(52),phantom(36))))) {}
        }
    }

    private fun position(ms:Long,sans:String):WorkingHistoryReplay.Frame {
        val fen=dev.chessvision.app.session.GameHistory.replay(dev.chessvision.app.game.BayesianMoveTracker.START_FEN,sans).fen
        val labels=HistoryRecovery.labels(fen)
        return frame(ms,true).let { f -> f.copy(inputs=f.inputs.map { input -> input.copy(
            probabilities=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) .999f else .001f/12 }) }) }
    }
    private fun frame(ms:Long,lite:Boolean=false,confirmed:List<String>?=null)=WorkingHistoryReplay.Frame(ms,
        listOf(MeasuredInput(if(lite) "video-lite" else "nano","full","optical-flow",.1,64,400,400,0,
            doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),
            FloatArray(832) { if(it%13==0) 1f else 0f })),confirmed=confirmed)
    @Test fun coveragePreferencePreservesGapsAndConfirmedBasisWithoutLookingAtMoves() {
        val frames=listOf(frame(0),frame(1000,true),frame(2000,confirmed=listOf("e4")),frame(4000,true),
            frame(6000),frame(16000,true))
        val original=frames[2].inputs.single().probabilities!!.copyOf()
        val selected=WorkingHistoryReplay.ordered(frames)
        assertEquals(listOf(0L,1000L,4000L,6000L,16000L),selected.map { it.elapsedMs })
        assertEquals(listOf("e4"),selected[2].confirmed)
        assertArrayEquals(original,frames[2].inputs.single().probabilities,0f)
    }
    @Test fun unlocalizedSupplementDoesNotHideOriginalObservations() {
        val bad=frame(4000,true).let { f -> f.copy(inputs=f.inputs.map { it.copy(geometry=doubleArrayOf()) }) }
        val frames=listOf(frame(1000,true),frame(2000),bad)
        assertEquals(3,WorkingHistoryReplay.ordered(frames).size)
    }
    @Test fun missingTailDoesNotReuseAnOldGoodFitAsEvidenceOfTheFinalPosition() {
        val start=dev.chessvision.app.game.BayesianMoveTracker.START_FEN
        val labels=HistoryRecovery.labels(start)
        val good=frame(1000).let { f -> f.copy(inputs=f.inputs.map { input -> input.copy(
            probabilities=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }) }) }
        val replay=WorkingHistoryReplay(start)
        replay.accept(good)
        assertFalse(replay.needsAdditionalEvidence)
        replay.accept(WorkingHistoryReplay.Frame(5000,emptyList()))
        assertEquals(0.0,replay.lastFit,0.0)
        assertTrue(replay.needsAdditionalEvidence)
        assertEquals(1000L,replay.additionalEvidenceFromMs)
        replay.accept(good.copy(elapsedMs=6000))
        assertFalse(replay.needsAdditionalEvidence)
    }
    @Test fun entirelyMissingObservationsRequireReadingFromTheBeginning() {
        val replay=WorkingHistoryReplay(dev.chessvision.app.game.BayesianMoveTracker.START_FEN)
        replay.accept(WorkingHistoryReplay.Frame(5000,emptyList()))
        assertTrue(replay.needsAdditionalEvidence)
        assertEquals(0L,replay.additionalEvidenceFromMs)
    }
    @Test fun unusablePositionWithoutAnAnchorDoesNotRequestOnlyTheLastBadFrame() {
        val replay=WorkingHistoryReplay(dev.chessvision.app.game.BayesianMoveTracker.START_FEN)
        // The model sees a completely empty board, so no legal initial path fits.
        replay.accept(frame(1000));replay.accept(frame(5000))
        assertTrue(replay.needsAdditionalEvidence)
        assertEquals(0L,replay.additionalEvidenceFromMs)
    }
    @Test fun historicalIntermediateFrameKeepsTheOrderWhenTwoRepliesArriveBetweenSamples() {
        val replay=WorkingHistoryReplay(dev.chessvision.app.game.BayesianMoveTracker.START_FEN)
        listOf(position(0,""),position(3000,"e4"),position(6000,"e4 e5 Nf3"),
            position(9000,"e4 e5 Nf3 Nc6")).forEach(replay::accept)
        assertEquals(listOf("e4","e5","Nf3","Nc6"),replay.best())
        assertTrue(replay.anchorMoves.isEmpty())
    }
    @Test fun oneErroneousHistoricalFrameDoesNotMakeAnIrreversiblePawnMovePermanent() {
        val replay=WorkingHistoryReplay(dev.chessvision.app.game.BayesianMoveTracker.START_FEN)
        listOf(position(0,""),position(3000,"e4"),position(6000,""),
            position(9000,""),position(12000,"")).forEach(replay::accept)
        assertTrue(replay.best().isEmpty())
        assertTrue(replay.anchorMoves.isEmpty())
    }
}
