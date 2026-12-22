package dev.chessvision.app.recovery

import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.data.PrefixMedia
import dev.chessvision.app.data.recheck
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.session.GameHistory
import org.junit.Assert.*
import org.junit.Test

class ObservedPrefixTest {
    private val start=BayesianMoveTracker.START_FEN
    private fun frame(n:Int,vararg lines:String)=from(start,n,*lines)
    private fun from(fen:String,n:Int,vararg lines:String):RecoveryFrame {
        val inputs=lines.mapIndexed { i,line ->
            val labels=HistoryRecovery.labels(GameHistory.replay(fen,line).fen)
            val p=FloatArray(832) { if(".PNBRQKpnbrqk"[it%13]==labels[it/13]) 1f else 0f }
            MeasuredInput("primary","crop-$i","optical-flow",.1,64,400,400,0,
                doubleArrayOf(0.0,0.0,400.0,400.0,20.0,20.0,380.0,20.0,380.0,380.0,20.0,380.0),p)
        }
        return RecoveryFrame(n.toLong(),n*1000L,n*1000000000L,inputs,"one")
    }
    private fun verify(vararg f:RecoveryFrame)=ObservedPrefix.checkWindow(start,f.asSequence(),1)

    private fun paired(n:Int,line:String,fen:String=start):RecoveryFrame {
        val f=from(fen,n,line,line)
        return f.copy(runId="media",inputs=f.inputs.mapIndexed { i,input ->
            input.copy(source="archive-lite",pieceInput=if(i==0) "lite-full" else "lite-crop")
        })
    }

    @Test fun fleetingMoveRequiresUniqueReplyAndOriginalJournalAgreement() {
        val rows=(1..5).map { frame(it) }
        val images=listOf(paired(1,""),paired(2,"e4"),paired(3,"e4 e5"),paired(4,"e4 e5"))
        fun check(list:List<RecoveryFrame>,journal:List<RecoveryFrame> = rows)=
            ObservedPrefix.extend(start,null,list,journal,1,5000)
        val proof=requireNotNull(check(images))
        assertEquals("e4",proof.moves.single().san)
        assertTrue(proof.moves.single().shortGap)
        assertEquals(2000000L to 2000000L,proof.moves.single().mediaUs)
        assertEquals("e5",proof.reply?.san)
        assertNull(check(images,rows.map { if(it.sequence==3L) frame(3,"e4 c5") else it }))
        assertNull(check(images.dropLast(1)))
        assertNull(check(images.map { if(it.sequence==2L) paired(2,"d4") else it }))
        assertNull(check(images.map { if(it.sequence==2L) it.copy(inputs=it.inputs.take(1)) else it }))
        assertNull(check(images.map { if(it.sequence==2L) withSquare(paired(2,"e4"),"e4",'.') else it }))
        assertNull(check(images.map { if(it.sequence==2L) it.copy(inputs=emptyList()) else it }))
        assertNull(check(images.take(3)+paired(4,"")+paired(5,"e4 e5")))
        assertNull(check(images.take(3)+paired(4,"e4 c5")+paired(5,"e4 e5")))
        assertNull(check(images.take(3)+images.last().copy(elapsedMs=3100,imageTimestampNs=3100000000L)))
        assertNull(ObservedPrefix.checkWindow(start,images.asSequence(),1))
    }

    @Test fun fastCheckWithComplementaryNoiseAndKingReply() {
        val fen="4Q3/8/p6p/2k5/8/8/PP3PPP/3R2K1 w - - 2 31"
        val mid=paired(2,"Qc8+",fen)
        withSquare(mid.copy(inputs=mid.inputs.take(1)),"h2",'.')
        withSquare(mid.copy(inputs=mid.inputs.take(1)),"f2",'p')
        withSquare(mid,"b2",'.')
        val rows=listOf(paired(1,"",fen),mid,paired(3,"Qc8+ Kb4",fen),paired(4,"Qc8+ Kb4",fen))
        fun proof()=ObservedPrefix.checkWindow(fen,rows.asSequence(),1,mediaCount=4)
        assertEquals("Qc8+",proof()?.moves?.single()?.san)
        assertEquals("Kb4",proof()?.reply?.san)
        withSquare(mid,"h2",'.')
        assertNull(proof())
    }

    @Test fun cameraCheckpointCanConfirmOnlyChangesSeenTwiceInOrder() {
        val line="e4 e5 Nf3 Nc6"
        fun noisy(n:Int,san:String):RecoveryFrame {
            val f=paired(n,san)
            withSquare(f.copy(inputs=f.inputs.take(1)),"a2",'.')
            return withSquare(f,"h2",'.')
        }
        val samples=(1..16).map { n ->
            when(n) {
                1,2 -> paired(n,"e4")
                3,4 -> paired(n,"e4 e5")
                5,6 -> noisy(n,"e4 e5 Nf3")
                else -> noisy(n,line)
            }
        }
        val journal=(1..16).map { n ->
            when(n) {
                4 -> frame(n,"e4 e5")
                9 -> frame(n,line)
                else -> frame(n)
            }
        }
        fun extend(media:List<RecoveryFrame> = samples,raw:List<RecoveryFrame> = journal)=
            requireNotNull(ObservedPrefix.extend(start,null,media,raw,1,16000))
        val proof=extend()
        assertEquals(listOf("e4","e5","Nf3"),proof.moves.map { it.san })
        assertEquals("Nc6",proof.reply?.san)
        assertEquals(9L,proof.moves.last().checkpoint)
        assertEquals(5000000L to 6000000L,proof.moves.last().mediaUs)
        for(bad in listOf(frame(9),frame(9,line,"e4 e5 Nf3 d6"),frame(9,"e4 e5 Nf3 d6"),
            frame(6,"e4 e5 Bc4"),frame(7,"e4 e5 Nf3 d6"))) {
            assertEquals(1,extend(raw=journal.map { if(it.sequence==bad.sequence) bad else it }).moves.size)
        }
        for(bad in listOf(noisy(6,"e4 e5"),paired(6,"e4 e5 Bc4"),
            withSquare(noisy(5,"e4 e5 Nf3"),"f3",'.'),
            samples[5].copy(inputs=emptyList()),samples[5].copy(inputs=samples[5].inputs.take(1)))) {
            assertEquals(1,extend(samples.map { if(it.sequence==bad.sequence) bad else it }).moves.size)
        }
    }

    @Test fun journalMateRequiresFullIndependentCheckpointAndPersistentTail() {
        val before="f3 e5 g4"
        val end="$before Qh4#"
        val fen=GameHistory.replay(start,before).fen
        val images=(2..8).map { paired(it,end) }
        val rows=(1..8).map { n -> if(n==1) frame(n,before) else if(n<4) frame(n) else frame(n,end,end) }
        fun proof(media:List<RecoveryFrame> = images,raw:List<RecoveryFrame> = rows)=
            JournalGap.recover(fen,1000,media,raw,{true},setOf(HistoricalMoveGraph.colors(fen)))
        val result=requireNotNull(proof())
        assertEquals("Qh4#",result.steps.single().san)
        assertEquals("0-1",result.result)
        assertNull(proof(images.dropLast(1))?.result)
        assertNull(proof(images.dropLast(1)+paired(8,before))?.result)
        assertNull(proof(raw=rows.dropLast(1)+frame(8,before))?.result)
        assertNull(proof(raw=rows.map { if(it.sequence==4L) frame(4,end) else it })?.result)
        assertNull(proof(raw=rows.map { if(it.sequence==4L) frame(4,end,end,before) else it })?.result)
        assertNull(proof(raw=rows.map { if(it.sequence==1L) frame(1) else it }))
        assertNull(proof(images.map { if(it.sequence==3L) paired(3,before) else it })?.result)
    }

    private val pawn="7k/P7/8/8/8/8/8/7K w - - 0 1"

    @Test fun legalPromotionNeedsObservedTypeTwiceAndAnObservedLegalReply() {
        val cases=listOf(
            Triple(pawn,"a8=Q+","Kg7"),Triple(pawn,"a8=R+","Kg7"),
            Triple(pawn,"a8=B","Kg7"),Triple(pawn,"a8=N","Kg7"),
            Triple("1r5k/P7/8/8/8/8/8/7K w - - 0 1","axb8=Q+","Kg7"),
            Triple("7k/8/8/8/8/8/p7/7K b - - 0 1","a1=R+","Kg2"))
        for((fen,move,answer) in cases) {
            val rows=(1..4).map { n -> from(fen,n,if(n<=2) move else "$move $answer") }
            fun check(samples:List<RecoveryFrame>)=ObservedPrefix.checkWindow(fen,samples.asSequence(),1)
            assertNull(check(rows.dropLast(1)))
            val proof=requireNotNull(check(rows))
            assertEquals(move,proof.moves.single().san)
            assertEquals(answer,proof.reply?.san)
        }
    }

    @Test fun impossibleKingDoesNotVoteOrEraseQueenButAnotherLegalTypeBlocks() {
        val q="a8=Q+"
        val r="a8=R+"
        val reply=(3..4).map { from(pawn,it,"$q Kg7") }
        fun check(a:RecoveryFrame,b:RecoveryFrame)=ObservedPrefix.checkWindow(pawn,
            (listOf(a,b)+reply).asSequence(),1)
        fun king(i:Int)=withSquare(from(pawn,i,q,q),"a8",'K')
        assertEquals(q,check(king(1),king(2))?.moves?.single()?.san)
        assertNull(check(king(1),withSquare(from(pawn,2,q),"a8",'K')))
        assertNull(check(from(pawn,1,r,q),from(pawn,2,r,q)))
        assertNull(check(from(pawn,1,r),from(pawn,2,q)))
        assertNull(check(from(pawn,1,q,q),from(pawn,2)))
        val illegal=(3..4).map { from(pawn,it,"a8=N Kg8") }
        assertNull(ObservedPrefix.checkWindow(pawn,(listOf(king(1),king(2))+illegal).asSequence(),1))
        val changed=(3..4).map { from(pawn,it,"$r Kg7") }
        assertNull(ObservedPrefix.checkWindow(pawn,(listOf(king(1),king(2))+changed).asSequence(),1))
    }

    @Test fun cameraCanVetoACompetingPromotionOfIdenticalColor() {
        val q="a8=Q+"
        val images=(1..4).map { n ->
            val f=from(pawn,n,if(n<=2) q else "$q Kg7")
            f.copy(runId="media",inputs=f.inputs.map { it.copy(source="archive-lite") })
        }
        fun check(move:String)=ObservedPrefix.extend(pawn,null,images,
            (1..4).map { if(it==2) from(pawn,it,move) else frame(it) },1,4000)
        assertEquals(q,check(q)?.moves?.single()?.san)
        assertNull(check("a8=R+"))
    }

    @Test fun lostPromotedPieceNeedsSameTypeOnReplyAndContinuationAgainstRival() {
        val fen="8/3kP3/p2N3p/8/8/8/PP3PPP/4R1K1 w - - 2 29"
        val move="e8=Q+"
        val response="$move Kxd6"
        val line="$response Rd1+"
        fun views(n:Int,san:String,squareA:String,typeA:Char,squareB:String,typeB:Char):RecoveryFrame {
            val f=from(fen,n,san,san)
            withSquare(f.copy(inputs=f.inputs.take(1)),squareA,typeA)
            withSquare(f,squareB,typeB)
            return f.copy(inputs=f.inputs.mapIndexed { i,m ->
                m.copy(source="archive-lite",pieceInput=if(i==0) "lite-full" else "lite-crop")
            })
        }
        fun loss(n:Int)=views(n,move,"e8",'.',"e8",'.')
        val rows=listOf(from(fen,1,move),from(fen,2,move),loss(3),loss(4),
            withSquare(from(fen,5,"$move Kc7"),"e8",'B'),
            from(fen,6,response),from(fen,7,response),from(fen,8,line),from(fen,9,line))
        fun run(samples:List<RecoveryFrame>)=ObservedPrefix.checkWindow(fen,samples.asSequence(),1,
            mediaCount=samples.size)
        assertEquals(listOf(move,"Kxd6"),run(rows)?.moves?.map { it.san })
        assertNull(run(rows.dropLast(1)))
        for(bad in listOf(from(fen,7),withSquare(from(fen,7,response),"e8",'K'),
                from(fen,7,"$move Kc7"),from(fen,7,""))) {
            assertNull(run(rows.map { if(it.sequence==7L) bad else it }))
        }
        assertNull(ObservedPrefix.checkWindow(fen,rows.asSequence(),1))
        val lead=rows.take(7)
        fun partial(n:Int)=views(n,line,"h2",'.',"e8",'.')
        val proof=run(lead+listOf(views(8,line,"h2",'.',"e3",'p'),partial(9)))
        assertEquals(listOf(move,"Kxd6"),proof?.moves?.map { it.san })
        assertEquals("Rd1+",proof?.reply?.san)
        for(bad in listOf(views(9,line,"h2",'.',"h2",'.'),views(9,line,"h2",'.',"d1",'.'),
            views(9,line,"h2",'.',"e1",'R'),views(9,line,"h2",'.',"e8",'r'),
            withSquare(partial(9),"d1",'Q'),partial(9).copy(inputs=partial(9).inputs.take(1)))) {
            assertNull(run(lead+listOf(partial(8),bad)))
        }
    }

    @Test fun repeatedSingleCropAndReplyConfirmOnlyFirstMove() {
        val steps=verify(frame(1,"e4"),frame(2,"e4"),frame(3),frame(4,"e4 e5"),frame(5,"e4 e5"))
        assertEquals(listOf("e4"),steps?.moves?.map { it.san })
        assertNull(steps?.result)
    }

    @Test fun noSingleImageVoteOrCompetingMoveOrBridge() {
        val reply=arrayOf(frame(3,"e4 e5"),frame(4,"e4 e5"))
        assertNull(verify(frame(1,"e4","e4"),frame(2),*reply))
        assertNull(verify(frame(1,"e4","d4"),frame(2,"e4"),*reply))
        assertNull(verify(frame(1,"e4"),frame(2,"e4"),frame(3,"e4 e5 Nf3"),frame(4,"e4 e5 Nf3")))
        assertNull(verify(frame(1,"e4"),frame(2,"e4"),frame(3,"d4","d4"),frame(4,"d4","d4"),
            frame(5,"e4 e5"),frame(6,"e4 e5")))
    }

    @Test fun keepBothKingAndUnchangedBoardUntilTheReplyIsSeen() {
        val line="d4 d5 c4 dxc4 Nc3 Nf6 Bf4 e6 e3 Bd6 Bxd6 Qxd6 Bxc4 Bd7 Nf3 Bc6 O-O Nbd7 Re1 Nf8 e4"
        val fen=GameHistory.replay(start,line).fen
        val e5="$line e5"
        val common=listOf(frame(1,e5),frame(2,e5),frame(3,"$e5 Kh1",e5))
        for((move,answer) in listOf("dxe5" to "Qxd1","Kh1" to "Qe7")) {
            val next="$e5 $move"
            val rows=common+listOf(frame(4),frame(5,next),frame(6,next,next),
                frame(7,"$next $answer"),frame(8,"$next $answer"))
            // The ambiguous frame is not a vote, even if the king did move.
            assertNull(ObservedPrefix.checkWindow(fen,rows.dropLast(1).asSequence(),1))
            val result=requireNotNull(ObservedPrefix.checkWindow(fen,rows.asSequence(),1))
            assertEquals(listOf("e5",move),result.moves.map { it.san })
            assertEquals(3000L,result.moves.last().deferredAtMs)
            assertEquals(5L,result.moves.last().first)
            assertEquals(6L,result.moves.last().second)
            assertEquals(answer,result.reply?.san)
        }
    }

    @Test fun twoCompetingMovesRequireOneOfThoseMovesAndAnIndependentReply() {
        val fork=frame(1,"d4","e4")
        for(move in listOf("e4","d4")) {
            val answer="$move e5"
            val result=verify(fork,frame(2,move),frame(3,move),frame(4,answer),frame(5,answer))
            assertEquals(move,result?.moves?.single()?.san)
            assertEquals("e5",result?.reply?.san)
        }
        assertNull(verify(fork,frame(2,"c4"),frame(3,"c4"),frame(4,"c4 e5"),frame(5,"c4 e5")))
        assertNull(verify(fork,frame(2,"e4"),frame(3,"d4"),frame(4,"d4 e5"),frame(5,"d4 e5")))
        assertNull(verify(fork,frame(2,"d4 d5"),frame(3,"d4 d5"),frame(4,"d4 d5 c4"),frame(5,"d4 d5 c4")))
    }

    @Test fun conflictingOrLateWitnessesCannotResolveTheFork() {
        val fork=frame(1,"","e4")
        val reply=arrayOf(frame(5,"d4 d5"),frame(6,"d4 d5"))
        for(bad in listOf(frame(3,""),frame(3,"e4"),frame(3,"e4 e5"),frame(3,"d4","e4"),
                frame(3,"d4").copy(runId="other"),frame(3,"d4").copy(imageTimestampNs=2000000000L))) {
            assertNull(verify(fork,frame(2,"d4"),bad,frame(4,"d4"),*reply))
        }
        assertNull(verify(fork,frame(2,"d4"),frame(3,"d4"),frame(4,"e4 e5"),*reply))
        assertNull(verify(fork,frame(2,"d4"),frame(3,"d4"),frame(4,""),*reply))
        val timeout=listOf(fork)+(2..7).map { frame(it) }+listOf(frame(8,"d4"),frame(9,"d4"),
            frame(10,"d4 d5"),frame(11,"d4 d5"))
        assertNull(ObservedPrefix.checkWindow(start,timeout.asSequence(),1))
    }

    @Test fun journalVetoOfReplyAlsoWithholdsItsDependentMove() {
        val rows=(1..9).map { frame(it) }.toMutableList()
        val samples=listOf(lite(1,"e4"),lite(2,"e4"),lite(3,"e4 e5"),lite(4,"e4 e5"),
            frame(5,"e4 e5","e4 e5 Bc4").let { f ->
                f.copy(runId="media",inputs=f.inputs.map { it.copy(source="archive-lite") })
            },lite(6,"e4 e5 Nf3"),lite(7,"e4 e5 Nf3"),lite(8,"e4 e5 Nf3 Nc6"),lite(9,"e4 e5 Nf3 Nc6"))
        fun result()=requireNotNull(ObservedPrefix.extend(start,null,samples,rows,1,9000))
        assertEquals(listOf("e4","e5","Nf3"),result().moves.map { it.san })
        rows[7]=frame(8,"e4 e5 Nf3 d6")
        assertEquals(listOf("e4"),result().moves.map { it.san })
        assertEquals("e5",result().reply?.san)
    }

    @Test fun brokenSourceAndReturnCannotProveAPrefix() {
        val first=frame(1,"e4")
        val second=frame(2,"e4")
        val reply=arrayOf(frame(3,"e4 e5"),frame(4,"e4 e5"))
        for(bad in listOf(second.copy(sequence=1),second.copy(runId="two"),second.copy(reviewBatch="old"),
            second.copy(imageTimestampNs=first.imageTimestampNs),second.copy(elapsedMs=1100))) {
            assertNull(verify(first,bad,*reply))
        }
        assertNull(verify(first,second,frame(3,"",""),frame(4,"",""),frame(5,"e4 e5"),frame(6,"e4 e5")))
    }

    @Test fun mateMustPersistThroughTheEnd() {
        val lines=listOf("f3","f3 e5","f3 e5 g4","f3 e5 g4 Qh4#")
        val steps=lines.flatMapIndexed { i,line -> listOf(frame(2*i+1,line),frame(2*i+2,line)) }
        val end=steps+frame(9,lines.last())
        assertEquals("0-1",verify(*end.toTypedArray())?.result)
        assertNull(verify(*steps.toTypedArray())?.result)
        assertNull(verify(*end.toTypedArray(),frame(10))?.result)
        assertNull(ObservedPrefix.checkWindow(start,end.asSequence(),10))
    }

    private fun jpegFrames():List<RecoveryFrame> = (0..2).map { i ->
        val sample=frame(1,"e4","e4")
        val time=1000L+i*500
        sample.copy(sequence=100L+i,elapsedMs=time,imageTimestampNs=time*1_000_000,runId="game.mp4",
            inputs=sample.inputs.mapIndexed { j,input ->
                input.copy(source="archive-lite",pieceInput=if(j==0) "lite-full" else "lite-crop")
            })
    }

    // The pawn leaves e2 but two crops fail to see its arrival on e4.
    private fun missedArrival(n:Int,withCorrect:Boolean):RecoveryFrame {
        val f=frame(n,"e4","e4","e4")
        val e4=36*13
        f.inputs.take(2).forEach {
            val p=requireNotNull(it.probabilities)
            p[e4]=1f
            p[e4+1]=0f
        }
        return if(withCorrect) f else f.copy(inputs=f.inputs.take(2))
    }

    private fun withArchive(images:List<RecoveryFrame>,second:RecoveryFrame=missedArrival(2,false),
        after:Long=0):ObservedPrefix.Proof? {
        val frames=sequenceOf(missedArrival(1,true),second,frame(3,"e4 e5"),frame(4,"e4 e5"))
        return ObservedPrefix.checkWindow(start,frames,1,ObservedPrefix.Review { _,_ -> images },after)
    }

    @Test fun twoEndpointsAndAnIndependentJpegRepairOneMissingSquare() {
        assertNull(withArchive(emptyList()))
        val proof=requireNotNull(withArchive(jpegFrames()))
        assertEquals(listOf(ObservedPrefix.Step("e4",1,2,listOf(100L,101L,102L))),proof.moves)
        assertEquals("e5",proof.reply?.san)
        assertNull(withArchive(jpegFrames(),after=1))
    }

    @Test fun archiveDoesNotOverruleOtherLegalMovesOrAStableReturn() {
        assertNull(withArchive(jpegFrames(),frame(2,"d4")))
        assertNull(withArchive(jpegFrames(),frame(2,"","")))
        assertNull(withArchive(jpegFrames(),frame(2,"e4 e5","e4 e5")))
        val frames=sequenceOf(missedArrival(1,true),missedArrival(2,false))
        assertNull(ObservedPrefix.checkWindow(start,frames,1,ObservedPrefix.Review { _,_ -> jpegFrames() }))
    }

    @Test fun refuseReusedOrMismatchedJpegsAndPartialGeometry() {
        val (a,m,b)=jpegFrames()
        val badReads=listOf(m.copy(inputs=emptyList()),m.copy(inputs=m.inputs.take(1)),m.copy(runId="other"),
            m.copy(imageTimestampNs=a.imageTimestampNs),m.copy(sequence=b.sequence),m.copy(elapsedMs=a.elapsedMs+499),
            m.copy(inputs=m.inputs.map { it.copy(geometry=doubleArrayOf()) }),
            m.copy(inputs=listOf(m.inputs[0],m.inputs[1].copy(probabilities=frame(2,"d4").inputs.single().probabilities))))
        for(bad in badReads) assertNull(withArchive(listOf(a,bad,b)))
        assertNull(withArchive(listOf(a,m,b.copy(imageTimestampNs=b.imageTimestampNs+1))))
        assertNull(withArchive(listOf(a,m,b.copy(elapsedMs=b.elapsedMs+1))))
    }

    private fun lite(n:Int,line:String,video:Boolean=false):RecoveryFrame {
        val f=frame(n,line)
        return f.copy(runId="media",inputs=f.inputs.map {
            it.copy(source=if(video) "video-lite" else "archive-lite",pieceInput="lite-full")
        })
    }

    @Test fun missingFirstWitnessUsesIndependentMediaAndThenResumesJournal() {
        val samples=listOf(lite(1,"e4"),lite(2,"e4"),lite(3,"e4 e5",true),lite(4,"e4 e5",true))
        val rows=listOf(frame(1),frame(2),frame(3),frame(4),frame(5,"e4 e5 Nf3"),frame(6,"e4 e5 Nf3"))
        val result=requireNotNull(ObservedPrefix.extend(start,null,samples,rows,3,4000))
        assertEquals(listOf("e4","e5"),result.moves.map { it.san })
        assertEquals(1000000L to 2000000L,result.moves.first().mediaUs)
        assertEquals("Nf3",result.reply?.san)
        assertNull(ObservedPrefix.extend(start,null,samples,rows,7,4000))
        assertNull(ObservedPrefix.extend(start,null,samples,rows.drop(1),3,4000))
        assertNull(ObservedPrefix.extend(start,null,samples,rows.filter { it.sequence!=2L },3,4000))
        assertNull(ObservedPrefix.extend(start,null,samples.drop(1),rows,3,4000))
        assertNull(ObservedPrefix.extend(start,null,samples.take(3)+samples.last().copy(runId="other"),rows,3,4000))
    }

    @Test fun delayedFirstMediaWindowCannotHideAnEarlierMoveOrGap() {
        val samples=(6..9).map { n ->
            lite(n,if(n<=7) "e4 e5" else "e4 e5 Nf3").copy(sequence=n-5L)
        }
        val journal=(1..9).map { n -> if(n<=5) frame(n,"e4") else frame(n) }
        fun extend(rows:List<RecoveryFrame>)=ObservedPrefix.extend(start,null,samples,rows,1,9000,
            listOf(6000L..9000L))
        assertEquals(listOf("e4","e5"),extend(journal)?.moves?.map { it.san })
        assertNull(extend(journal.dropLast(5)+journal.takeLast(4)))
        val other=(1..5).map { frame(it,"d4") }+journal.drop(5)
        assertNull(extend(other))
    }

    @Test fun earlyMediaMayWarmGeometryButCannotProveTheNextMove() {
        val base=ObservedPrefix.Proof(listOf(ObservedPrefix.Step("e4",1,2)),
            reply=ObservedPrefix.Step("e5",3,4))
        val rows=(1..6).map { frame(it) }
        val early=listOf(lite(1,"e4 e5"),lite(2,"e4 e5"))
        val response=listOf(lite(5,"e4 e5 Nf3"),lite(6,"e4 e5 Nf3"))
        val stale=early+listOf(lite(3,"e4"),lite(4,"e4"))+response
        assertEquals(base,ObservedPrefix.extend(start,base,stale,rows,4,6000))
        val fresh=early+listOf(lite(3,"e4 e5"),lite(4,"e4 e5"))+response
        val extended=requireNotNull(ObservedPrefix.extend(start,base,fresh,rows,4,6000))
        assertEquals(listOf("e4","e5"),extended.moves.map { it.san })
        assertEquals(3000000L to 4000000L,extended.moves.last().mediaUs)
    }

    @Test fun conflictLimitsOnlyLaterStepsAndCannotBeOverruledByMedia() {
        val samples=listOf(lite(1,"e4"),lite(2,"e4"),lite(3,"e4 e5"),lite(4,"e4 e5"),
            lite(5,"e4 e5 Nf3"),lite(6,"e4 e5 Nf3"))
        val journal=listOf(frame(1),frame(2),frame(3),frame(4),frame(5,"e4 e5 Bc4"),frame(6))
        val result=requireNotNull(ObservedPrefix.extend(start,null,samples,journal,3,6000))
        assertEquals(listOf("e4"),result.moves.map { it.san })
        assertNull(ObservedPrefix.extend(start,null,samples,listOf(frame(1,"d4"))+journal.drop(1),3,6000))
        val wrongTime=samples.toMutableList()
        wrongTime[1]=wrongTime[1].copy(imageTimestampNs=wrongTime[0].imageTimestampNs)
        assertNull(ObservedPrefix.extend(start,null,wrongTime,journal,3,6000))
    }

    @Test fun mediaHandoffNeedsTwoDifferentTimesAndAnObservedReply() {
        val samples=listOf(lite(1,"e4"),lite(2,"e4"),lite(3,"e4 e5"),lite(4,"e4 e5"),lite(5,"e4 e5 Nf3"))
        val rows=(1..5).map { frame(it) }+frame(6,"e4 e5 Nf3")
        val result=requireNotNull(ObservedPrefix.extend(start,null,samples,rows,4,5000))
        assertEquals(2,result.moves.size)
        val near=rows.dropLast(1)+rows.last().copy(elapsedMs=5510)
        assertEquals(1,ObservedPrefix.extend(start,null,samples,near,4,5000)?.moves?.size)
    }

    @Test fun slidingIntermediateSquareNeedsOneLiftedViewAndNewDestinationPair() {
        val line="e4 e5"
        val transit=frame(5,"$line Qe2","$line Qe2")
        val lifted=requireNotNull(transit.inputs.last().probabilities)
        val offset=52*13 // e2, after the pawn moved
        lifted[offset+5]=0f
        lifted[offset]=1f
        fun verifyTransit(move:String,via:RecoveryFrame=transit):ObservedPrefix.Proof? {
            val frames=listOf(frame(1,"e4"),frame(2,"e4"),frame(3,line),frame(4,line),via,
                frame(6,"$line $move","$line $move"),frame(7,"$line $move","$line $move"),
                frame(8,"$line $move Nc6"),frame(9,"$line $move Nc6"))
            return ObservedPrefix.checkWindow(start,frames.asSequence(),1,mediaCount=frames.size)
        }
        assertEquals(listOf("e4","e5","Qf3"),verifyTransit("Qf3")?.moves?.map { it.san })
        assertEquals(listOf("e4"),verifyTransit("Nf3")?.moves?.map { it.san })
        assertEquals(listOf("e4"),verifyTransit("Qf3",frame(5,"$line Qe2","$line Qe2"))?.moves?.map { it.san })
    }

    private fun withSquare(read:RecoveryFrame,square:String,label:Char):RecoveryFrame {
        val p=requireNotNull(read.inputs.last().probabilities)
        val i=((8-square.last().digitToInt())*8+(square.first()-'a'))*13
        p.fill(0f,i,i+13)
        p[i+".PNBRQKpnbrqk".indexOf(label)]=1f
        return read
    }

    @Test fun queenTransitDuringForkRequiresSameRayAndNewWitnesses() {
        val line="d4 d5 c4 dxc4 Nc3 Nf6 Bf4 e6 e3 Bd6 Bxd6 Qxd6 Bxc4 Bd7 Nf3 Bc6 O-O Nbd7 Re1 Nf8 e4 e5"
        val fen=GameHistory.replay(start,line).fen
        val capture="$line dxe5"
        val via="$capture Qd5"
        val rows=listOf(frame(1,"$line Kh1",line),frame(2,capture),frame(3,capture))
        fun result(reply:String,sample:RecoveryFrame,first:Int=9) : ObservedPrefix.Proof? {
            val end="$capture $reply"
            val frames=rows+sample+(5 until first).map { frame(it) }+
                listOf(frame(first,end,end),frame(first+1,end,end))
            return ObservedPrefix.checkWindow(fen,frames.asSequence(),1,mediaCount=frames.size)
        }
        val noisy=withSquare(frame(4,via,via),"e7",'p')
        val proof=requireNotNull(result("Qxd1",noisy))
        assertEquals("dxe5",proof.moves.single().san)
        assertEquals(9L,proof.reply?.first)
        assertEquals("Qxd1",proof.reply?.san)
        assertNull(result("Qe7",noisy))
        assertNull(result("Qxd1",noisy,11))
        assertNull(result("Qxd1",frame(4,via,via)))
        assertNull(result("Qxd1",withSquare(frame(4,via,via),"e5",'p')))
    }

    @Test fun liftedRookCannotOutvoteCaptureOrBeExcusedWithoutAReply() {
        val line="d4 d5 c4 dxc4 Nc3 Nf6 Bf4 e6 e3 Bd6 Bxd6 Qxd6 Bxc4 Bd7 Nf3 Bc6 O-O Nbd7 Re1 Nf8 e4 e5 dxe5 Qxd1"
        val fen=GameHistory.replay(start,line).fen
        val quiet="$line Rf1"
        val taken="$line Raxd1"
        val lifted=withSquare(frame(1,quiet,quiet),"f1",'.')
        fun result(first:RecoveryFrame=lifted,second:RecoveryFrame=frame(3,taken,taken),media:Int=3,
            answer:String="$taken Ng6"):ObservedPrefix.Proof? {
            val rows=listOf(first,frame(2,taken,taken),second,frame(4,answer),frame(5,answer))
            return ObservedPrefix.checkWindow(fen,rows.asSequence(),1,mediaCount=media)
        }
        val proof=requireNotNull(result())
        assertEquals("Raxd1",proof.moves.single().san)
        assertEquals(1000L,proof.moves.single().deferredAtMs)
        assertEquals("Ng6",proof.reply?.san)
        assertNull(result(first=frame(1,quiet,quiet)))
        assertNull(result(second=frame(3,taken)))
        assertNull(result(media=2))
        assertNull(result(answer=taken))
        assertNull(result(answer="$quiet Ng6"))
        assertNull(result(first=withSquare(frame(1,quiet,quiet),"f1",'r')))
    }

    @Test fun oneViewEchoOfQuietMoveRequiresNewIndependentCaptureAndReply() {
        val line="d4 d5 c4 dxc4 Nc3 Nf6 Bf4 e6 e3 Bd6 Bxd6 Qxd6 Bxc4 Bd7 Nf3 Bc6 O-O Nbd7 Re1 Nf8 e4 e5 dxe5 Qxd1 Raxd1 Ng6 exf6"
        val fen=GameHistory.replay(start,line).fen
        val quiet="$line Rg8"
        val taken="$line gxf6"
        val answer="$taken Bb5"
        val knight="$taken Nd4"
        fun split(i:Int)=withSquare(frame(i,quiet,quiet),"g8",'.')
        val noisy=withSquare(withSquare(frame(9,knight,knight),"g1",'.'),"f3",'N')
        val samples=listOf(split(1),split(2),frame(3,quiet,line),frame(4),
            frame(5,taken,taken),frame(6,taken,taken),frame(7,taken,taken),frame(8,taken,taken),
            noisy,frame(10,answer,answer),frame(11,answer,answer))
            .map { f -> f.copy(runId="media",inputs=f.inputs.mapIndexed { i,input ->
                input.copy(source="archive-lite",pieceInput=if(i==0) "lite-full" else "lite-crop")
            }) }
        val raw=(1..11).map { i ->
            when(i) {
                3 -> frame(i,quiet)
                7,8,9 -> frame(i,taken)
                else -> frame(i)
            }
        }
        fun checkRows(rows:List<RecoveryFrame> = raw,images:List<RecoveryFrame> = samples)=
            ObservedPrefix.extend(fen,null,images,rows,1,11000)
        val result=requireNotNull(checkRows())
        assertEquals("gxf6",result.moves.single().san)
        assertEquals("Rg8",result.moves.single().splitCandidate)
        assertEquals("Bb5",result.reply?.san)
        for(bad in listOf(frame(3,quiet,quiet),frame(2,quiet),frame(7),frame(8),frame(8,line),
                frame(9,quiet),frame(9,"$quiet Bb5"))) {
            assertNull(checkRows(raw.map { if(it.sequence==bad.sequence) bad else it }))
        }
        assertNull(checkRows(images=samples.dropLast(1)))
        assertNull(checkRows(images=samples.map { if(it.sequence==6L) it.copy(inputs=it.inputs.take(1)) else it }))
        assertNull(checkRows(images=samples.map { if(it.sequence==11L) it.copy(inputs=it.inputs.take(1)) else it }))
    }

    @Test fun transientSingleSquareNeedsTwoCleanViewsTwiceBeforeAnotherMove() {
        val startPair=listOf(frame(1,"e4"),frame(2,"e4"))
        val occlusion=listOf(missedArrival(3,false),missedArrival(4,false))
        val tail=listOf(frame(7,"e4 e5"),frame(8,"e4 e5"))
        val clean=listOf(frame(5,"e4","e4"),frame(6,"e4","e4"))
        fun run(rows:List<RecoveryFrame>)=ObservedPrefix.checkWindow(start,rows.asSequence(),1,mediaCount=8)
        assertEquals("e4",run(startPair+occlusion+clean+tail)?.moves?.single()?.san)
        assertNull(run(startPair+occlusion+listOf(frame(5),clean.last())+tail))
        assertNull(run(startPair+listOf(frame(3,"",""),frame(4,"",""))+clean+tail))
        assertNull(verify(*(startPair+occlusion+clean+tail).toTypedArray()))
    }

    private fun sampleRange(window:PrefixMedia,position:(Int)->String):List<RecoveryFrame> =
        (1..65).filter { it*1000L in window.fromMs..window.throughMs }.mapIndexed { index,n ->
            lite(n,position(n)).copy(runId="prefix-clip",sequence=index+1L)
        }

    private val probe=PrefixMedia("game","clip",1000,4000)
    private fun journal()=(1..65).map { if(it in 5..20) frame(it,"e4 e5") else frame(it) }
    private fun movesAt(n:Int)=when {
        n<=2 -> "e4"
        n<=20 -> "e4 e5"
        n<=22 -> "e4 e5 Nf3"
        n<=41 -> "e4 e5 Nf3 Nc6"
        n<=43 -> "e4 e5 Nf3 Nc6 Bc4"
        else -> "e4 e5 Nf3 Nc6 Bc4 Bc5"
    }

    @Test fun repeatedWindowsFollowRealStallsWithNoDuplicateVotes() {
        val windows=mutableListOf<PrefixMedia>()
        val counts=mutableListOf<Int>()
        val answer=requireNotNull(probe.recheck(start,null,journal(),3,{false},{ w ->
            windows+=w
            sampleRange(w,::movesAt)
        },{ _,_,n -> counts+=n }))
        assertEquals(listOf(1,3,5,5),counts)
        assertEquals(listOf(1000L,13000L,41001L,62001L),windows.map { it.fromMs })
        assertEquals(listOf("e4","e5","Nf3","Nc6","Bc4"),answer.moves.map { it.san })
        assertEquals("Bc5",answer.reply?.san)
        assertEquals(42000000L to 43000000L,answer.moves.last().mediaUs)
    }

    private val beforeFork=ObservedPrefix.Proof(listOf(ObservedPrefix.Step("e4",1,2)),
        reply=ObservedPrefix.Step("e5",3,4))

    private fun nearEdge(range:PrefixMedia,answerAt:Int=18):List<RecoveryFrame> {
        val line="e4 e5"
        return sampleRange(range) { n ->
            when {
                n<=2 -> "e4"
                n<=5 -> line
                n<answerAt -> "$line Nf3"
                else -> "$line Nf3 Nc6"
            }
        }.map { f ->
            if(f.elapsedMs!=5000L) f else f.copy(inputs=f.inputs+
                lite(5,"$line Bc4").inputs.single().copy(pieceInput="lite-crop"))
        }
    }

    @Test fun edgePairGetsOnlyNewFramesAndNeedsARealAnswer() {
        val windows=mutableListOf<PrefixMedia>()
        val extra=mutableListOf<PrefixMedia>()
        val first=probe.copy(throughMs=7000)
        val answer=requireNotNull(first.recheck(start,beforeFork,(1..24).map { frame(it) },3,{false},
            read={ w -> windows+=w; nearEdge(w) },onExpand={ extra+=it }))
        val tail=first.copy(fromMs=7001,throughMs=24000)
        assertEquals(listOf(first,tail),windows)
        assertEquals(listOf(tail),extra)
        assertEquals(listOf("e4","e5","Nf3"),answer.moves.map { it.san })
        assertEquals(6000000L to 7000000L,answer.moves.last().mediaUs)
        assertEquals("Nc6",answer.reply?.san)
        assertEquals(18000000L to 19000000L,answer.reply?.mediaUs)
    }

    @Test fun noReplyOrFailedExpansionNeverReplacesTheProvenLine() {
        val first=probe.copy(throughMs=7000)
        for(mode in listOf("timeout","one","broken","error","veto")) {
            val windows=mutableListOf<PrefixMedia>()
            val journal=(1..65).map { if(mode=="veto" && it==18) frame(it,"e4 e5 Nf3 d6") else frame(it) }
            val answer=first.recheck(start,beforeFork,journal,3,{false},read={ w ->
                windows+=w
                if(w==first) nearEdge(w) else when(mode) {
                    "timeout" -> nearEdge(w,90)
                    "one" -> nearEdge(w,27)
                    "broken" -> nearEdge(w).drop(1)
                    "error" -> error("No archive")
                    else -> nearEdge(w)
                }
            })
            assertEquals(mode,beforeFork,answer)
            assertEquals(mode,listOf(first,first.copy(fromMs=7001,throughMs=27000)),windows)
        }
    }

    @Test fun noExtensionForOneWitnessOrForOldOrContradictedFork() {
        for(end in listOf(6,9,17)) {
            val windows=mutableListOf<PrefixMedia>()
            val first=probe.copy(throughMs=end*1000L)
            val answer=first.recheck(start,beforeFork,(1..65).map { frame(it) },3,{false},read={ w ->
                windows+=w
                nearEdge(w,90).map { f -> if(end==9 && f.elapsedMs==8000L)
                    f.copy(inputs=lite(8,"e4 e5").inputs) else f }
            })
            assertEquals(beforeFork,answer)
            assertEquals(listOf(first),windows)
        }
    }

    @Test fun cancellationDuringAdaptiveReadInvalidatesWholeProof() {
        var count=0
        assertThrows(IllegalStateException::class.java) {
            probe.copy(throughMs=7000).recheck(start,beforeFork,(1..30).map { frame(it) },3,
                { count==2 },read={ count++;nearEdge(it) })
        }
    }

    @Test fun noProgressOrBrokenSourcePreservesPrefixAndEndsRetry() {
        for(mode in listOf("exception","stalled","other","empty","duplicate")) {
            var n=0
            val result=probe.recheck(start,null,journal(),3,{false},{ w ->
                val data=sampleRange(w,::movesAt)
                if(++n==1) data else when(mode) {
                    "exception" -> error("Read failed")
                    "stalled" -> sampleRange(w) { "e4 e5" }
                    "other" -> data.map { it.copy(runId="other") }
                    "empty" -> emptyList()
                    else -> data+data.last()
                }
            })
            assertEquals(mode,2,n)
            assertEquals(mode,listOf("e4"),result?.moves?.map { it.san })
        }
    }

    @Test fun cancellationInvalidatesEarlierProgress() {
        var count=0
        assertThrows(IllegalStateException::class.java) {
            probe.recheck(start,null,journal(),3,{count==2},{ w ->
                count++
                sampleRange(w,::movesAt)
            })
        }
        assertEquals(2,count)
    }

    @Test fun laterMediaCannotSkipDisagreementBetweenWindows() {
        val rows=journal().toMutableList()
        rows[8]=frame(9,"e4 e5 Bc4")
        rows[9]=frame(10,"e4 e5 Bc4")
        val result=probe.recheck(start,null,rows,3,{false},{ sampleRange(it,::movesAt) })
        assertTrue(result?.moves?.none { it.san=="Nf3" }==true)
    }

    @Test fun originalPhantomRequiresBothViewsOfAlreadyObservedBoardAroundIt() {
        val rows=(1..10).map { frame(it) }
        val media=(1..10).map { n ->
            val line=when(n) { in 1..6 -> "e4"; in 7..8 -> "e4 e5"; else -> "e4 e5 Nf3" }
            val f=lite(n,line)
            f.copy(inputs=f.inputs+f.inputs.single().copy(pieceInput="lite-crop"))
        }
        fun test(extra:Int,square:Int,reads:List<RecoveryFrame> = media):List<String>? {
            fun bad(n:Int)=frame(n,"e4","e4").also { f ->
                for(input in f.inputs) {
                    val p=requireNotNull(input.probabilities)
                    p.fill(0f,square*13,(square+1)*13)
                    p[square*13+extra]=1f
                }
            }
            val noisy=rows.mapIndexed { i,f -> if(i in 3..4) bad(i+1) else f }
            return ObservedPrefix.extend(start,null,reads,noisy,1,10000)?.moves?.map { it.san }
        }
        assertEquals(listOf("e4","e5"),test(1,40))
        assertNull(test(0,36)) // removing the pawn on e4
        assertNull(test(7,36)) // changing its colour
        assertNull(test(1,40,media.map { it.copy(inputs=it.inputs.take(1)) }))
        assertNull(test(1,40,media.mapIndexed { i,f -> if(i in 2..5) f.copy(inputs=emptyList()) else f }))
        val competing=rows.toMutableList().also { it[4]=frame(5,"e4 c5") }
        assertNull(ObservedPrefix.extend(start,null,media,competing,1,10000))
    }
}
