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

    @Test fun sustainedBackwardJumpNeedsReviewEvenWhenLastPositionFits() {
        val start=dev.chessvision.app.game.BayesianMoveTracker.START_FEN
        val line=listOf("e4","e5","Nf3")
        val good=listOf(position(0,""),position(2000,"e4 e5"),position(4000,"e4 e5"))
        val back=listOf(position(6000,"e4"),position(8000,"e4"),position(10000,"e4"))
        val last=position(12000,"e4 e5 Nf3")
        assertEquals(6000L,TranscriptCheck.firstConflict(start,line,good+back+last))
        assertNull(TranscriptCheck.firstConflict(start,line,good+back.first()+last))
        assertNull(TranscriptCheck.firstConflict(start,line,good.take(2)+back+last))
        val repeated=listOf(position(0,"Nf3"),position(2000,"Nf3"),position(4000,""),position(6000,""),position(8000,""))
        assertNull(TranscriptCheck.firstConflict(start,listOf("Nf3","Nf6","Ng1","Ng8"),repeated))
    }

    @Test fun independentReplayAndSingleHintDoNotApproveTheRestOfAnOldLine() {
        val old=SavedGame("test",0,0,moves=listOf(SavedMove("d4",1),SavedMove("d5",2)))
        val hint=WorkingHint(HistoryBasis.of(old),3,emptyList(),"e4",old.startFen)
        hint.validate(old,3)
        assertThrows(IllegalArgumentException::class.java) { hint.validate(old,4) }
        val frames=listOf(position(0,""),position(2000,"e4"),position(4000,"e4 e5"),position(6000,"e4 e5 Nf3"))
        val choice=VideoLineSearch.solve(old.startFen,frames,{}) {}
        assertEquals(listOf("e4","e5","Nf3"),choice.sans)
        assertEquals(old.startFen,choice.fen)
        val other=VideoLineSearch.starts(old.startFen)[1]
        val candidate=WorkingPgnCandidate(hint.line,"deep-video",0,0,6000,other)
        val pgn=GameExport.workingBundle(old,listOf(candidate)).text
        assertTrue(pgn.contains(other))
        assertTrue(pgn.contains("ChessVisionVerifiedPlies \"0\""))
        assertTrue(pgn.contains("1. e4"))
        assertFalse(pgn.contains("1. d4"))
        assertEquals("d4",old.moves.first().san)
    }

    @Test fun multiMoveCorrectionUsesFinalBoardAndOneRevision() {
        val game=SavedGame("test",0,0,moves=listOf(SavedMove("d4",1)))
        val hint=WorkingHint(HistoryBasis.of(game),4,emptyList(),"e4",game.startFen,listOf("e5","Nf3"))
        hint.validate(game,4)
        val frames=listOf(position(0,""),position(2000,"e4 e5 Nf3"),position(4000,"e4 e5 Nf3 Nc6"),
            position(6000,"e4 e5 Nf3 Nc6 Bb5"))
        val since=hint.locate(frames) {}
        assertEquals(2000L,since)
        val choice=VideoLineSearch.solve(game.startFen,frames.filter { it.elapsedMs>=since },{},hint.line) {}
        assertEquals(listOf("e4","e5","Nf3","Nc6","Bb5"),choice.sans)
        assertThrows(IllegalArgumentException::class.java) { hint.copy(following=listOf("Nf3")).validate(game,4) }
        assertThrows(IllegalArgumentException::class.java) { hint.validate(game,5) }
    }

    @Test fun widerSearchCanBridgeTwoHalfMovesBetweenSamples() {
        val fen=dev.chessvision.app.game.BayesianMoveTracker.START_FEN
        val frames=listOf(position(0,""),position(2000,"e4 e5"),position(4000,"e4 e5 Nf3"))
        val choice=VideoLineSearch.solve(fen,frames,{},width=64,bridge=true) {}
        assertEquals(listOf("e4","e5","Nf3"),choice.sans)
    }

    @Test fun newestIndependentVideoLineWinsOverLongerOldLine() {
        val fen=SavedGame("test",0,0).startFen
        val latest=WorkingPgnCandidate(listOf("e4"),"deep-correction-1-1",0,0,3000,fen)
        val older=latest.copy(sans=listOf("d4","d5"),source="deep-video")
        val bundle=GameExport.workingBundle(SavedGame("test",0,0),listOf(latest,older))
        assertTrue(bundle.text.indexOf("1. e4") in 0 until bundle.text.indexOf("1. d4"))
        assertEquals(listOf("e4"),VideoLineSearch.solve(fen,listOf(position(0,"e4")),{},latest.sans) {}.sans)
    }

    @Test fun matchingStartColorsDoNotLockInTheWrongKnightAndBishop() {
        val start=SavedGame("test",0,0).startFen
        val swapped=start.replace("RNBQ","RBNQ")
        val line=listOf("d4","d5","c4","e6","Nb3","Nf6","Bf5")
        // c1-b3 is a knight move, b1-f5 is the opened bishop diagonal.
        val frames=(0..line.size).flatMap { i ->
            val board=GameHistory.replay(swapped,line.take(i).joinToString(" ")).fen
            val labels=HistoryRecovery.labels(board)
            List(6) { j ->
                val sample=frame((6*i+j)*2000L,true)
                sample.copy(inputs=sample.inputs.map { it.copy(probabilities=FloatArray(832) { k ->
                    if(".PNBRQKpnbrqk"[k%13]==labels[k/13]) 1f else 0f
                }) })
            }
        }
        val choice=VideoLineSearch.solve(start,frames,{}) {}
        assertEquals(swapped,choice.fen)
        assertNull(VideoLineSearch.setupWarning(start,start))
        val warning=requireNotNull(VideoLineSearch.setupWarning(start,choice.fen))
        assertTrue("b1" in warning && "c1" in warning)
        assertNull(VideoLineSearch.setupWarning(swapped,start))
        assertEquals(line,choice.sans)
    }

    @Test fun movePhotoLinksAreOrderedAndNeverFillUnseenPlies() {
        val start=SavedGame("test",0,0).startFen
        fun read(line:String)=position(0,line).inputs.single().probabilities!!
        val index=MovePhotoIndex<String>(start,listOf("e4","e5","Nf3","Nc6"))
        index.offer(1,"start",read(""),false)
        index.offer(200,"e4",read("e4"),false)
        index.offer(200,"same frame",read("e4 e5"),false)
        index.offer(220,"better e4",read("e4"),true)
        index.offer(500,"Nc6",read("e4 e5 Nf3 Nc6"),true)
        index.offer(600,"too late",read("e4 e5"),false)
        assertEquals(mapOf(0 to "start",1 to "better e4",4 to "Nc6"),index.resolve())
        val repeat=MovePhotoIndex<String>(start,listOf("Nf3","Nf6","Ng1","Ng8"))
        repeat.offer(0,"original",read(""),true)
        repeat.offer(1,"still original",read(""),false)
        assertEquals(mapOf(0 to "original"),repeat.resolve())
        repeat.offer(5,"knight",read("Nf3"),true)
        repeat.offer(9,"return",read(""),true)
        assertEquals(mapOf(0 to "original",1 to "knight",4 to "return"),repeat.resolve())
    }

    @Test fun unsupportedRepetitionNeedsDistinctOrderedPicturesAndRespectsUserInput() {
        val start=SavedGame("cycles",0,0).startFen
        val line=listOf("Nf3","Nf6","Ng1","Ng8","e4")
        val samples=line.indices.map { i -> position(1000L*i,line.take(i+1).joinToString(" ")) }
        fun audit(frames:List<WorkingHistoryReplay.Frame>,locked:Int=0)=
            WorkingLineAudit.withoutUnseenCycles(start,line,locked,frames)
        assertEquals(line,audit(samples))
        assertEquals(listOf("e4"),audit(samples.drop(1)))
        assertEquals(listOf("e4"),audit(samples.map { it.copy(elapsedMs=100) }))
        assertEquals(line,audit(emptyList(),2))
    }

    @Test fun independentSearchUsesCropAndRejectsRepeatedSameColourSubstitutions() {
        val start=SavedGame("views",0,0).startFen
        val right=position(0,"e4").inputs.single().copy(pieceInput="lite-crop")
        val wrong=position(0,"d4").inputs.single().copy(pieceInput="lite-full")
        val frames=(1L..5L).map { n ->
            val bad=if(n%2L==1L) wrong else position(0,"Nf3").inputs.single().copy(pieceInput="lite-full")
            WorkingHistoryReplay.Frame(1000*n,listOf(bad,right))
        }
        assertEquals(listOf("e4"),VideoLineSearch.solve(start,frames,{}) {}.sans)
        val swapped=start.replace("RNB","RBN")
        val initial=listOf(position(100,""),position(900,""))
        assertNull(WorkingLineAudit.typeConflict(swapped,initial.take(1)))
        assertEquals(100L,WorkingLineAudit.typeConflict(swapped,initial))
        assertNull(WorkingLineAudit.typeConflict(start,initial))
        val score=WorkingLineAudit.Cost(listOf(requireNotNull(initial.first().inputs.single().probabilities)))
        assertTrue(score.cost(swapped)>score.cost(start))
    }
}
