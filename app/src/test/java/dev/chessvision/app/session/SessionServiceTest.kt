package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import org.junit.Assert.*
import org.junit.Test

class SessionServiceTest {
    internal class Memory : GameRepository {
        val data=linkedMapOf<String,SavedGame>()
        var selected: String?=null
        var fail=false
        override fun all()=data.values.toList()
        override fun get(id:String)=data[id]
        override fun save(game:SavedGame) { check(!fail){"disk full"}; data[game.id]=game }
        override fun selectedId()=selected
        override fun select(id:String) { selected=id }
        override fun recoverInterrupted() {
            data.replaceAll { _,g -> g.copy(status=if(g.status==SessionStatus.ACTIVE) SessionStatus.PAUSED else g.status,
                videos=g.videos.map { if(it.status==VideoStatus.RECORDING) it.copy(status=VideoStatus.INTERRUPTED) else it }) }
        }
    }
    private var tick=1000L
    private var id=0
    private fun service(repo:Memory)=SessionService(repo,{tick++},{"id-${id++}"}).also { it.load() }
    private fun observation(san:String,candidate:String?=null)=GameHistory.replay(BayesianMoveTracker.START_FEN,san).copy(provisionalSan=candidate)

    @Test fun parsedSanCannotMoveAPawnThreeSquares() {
        for (san in listOf("e5","e4 e6 e6","Qh5")) {
            try { observation(san);fail("Accepted $san") } catch(_:Exception) { }
        }
    }

    @Test fun processRestartRetainsCandidateWithoutPromotingItAndMarksInterruptedVideo() {
        val repo=Memory();val first=service(repo);first.create();first.resume()
        first.observe(first.runToken!!,observation("e4 e5","Nf3"))
        first.video(first.current!!.id,SavedVideo("one.mp4",100,VideoStatus.RECORDING))
        val restored=service(repo)
        assertNull(restored.runToken)
        assertEquals(SessionStatus.PAUSED,restored.current!!.status)
        assertEquals(listOf("e4","e5"),restored.current!!.moves.map { it.san })
        assertEquals("Nf3",restored.current!!.provisionalSan)
        assertEquals(observation("e4 e5").fen,restored.current!!.snapshot().fen)
        assertEquals(VideoStatus.INTERRUPTED,restored.current!!.videos.single().status)
    }
    @Test fun lateFramesCannotOverwritePausedNewlyOpenedOrResumedGames() {
        val s=service(Memory());s.create();s.resume();val old=s.runToken!!;val first=s.current!!.id
        s.observe(old,observation("e4"));s.pause();s.observe(old,observation("d4"))
        assertEquals("e4",s.current!!.moves.single().san)
        s.resume();val next=s.runToken!!;s.pause(old);assertEquals(next,s.runToken)
        s.observe(old,observation("d4"));assertEquals("e4",s.current!!.moves.single().san)
        s.create();s.observe(next,observation("e4 e5"));assertTrue(s.current!!.moves.isEmpty())
        s.open(first);assertEquals("e4",s.current!!.moves.single().san)
        assertNull(s.runToken)
    }
    @Test fun correctionsPreserveCommonPrefixTimesAndRecomputePositionAtomically() {
        val s=service(Memory());s.create();s.resume();s.observe(s.runToken!!,observation("e4 e5 Nf3"))
        val old=s.current!!
        s.correct("e4 e5 Nc3")
        assertEquals(old.moves.take(2),s.current!!.moves.take(2))
        assertTrue(s.current!!.moves.last().observedAtMs>old.moves.last().observedAtMs)
        assertEquals(observation("e4 e5 Nc3").fen,s.current!!.snapshot().fen)
        val saved=s.current
        try { s.correct("e4 e5 e5");fail() } catch(_:Exception) { }
        assertEquals(saved,s.current)
        s.correct("e4");assertEquals(observation("e4").fen,s.current!!.snapshot().fen)
    }
    @Test fun finishedGameExplicitlyRejectsHintAndCannotResume() {
        val s=service(Memory());s.create();s.resume();s.observe(s.runToken!!,observation("e4","e5"))
        s.finish("1-0",CandidateDecision.REJECT)
        assertEquals(SessionStatus.FINISHED,s.current!!.status)
        assertNull(s.current!!.provisionalSan)
        assertEquals(listOf("e4"),s.current!!.moves.map { it.san })
        assertNull(s.runToken)
        try { s.resume();fail() } catch(_:IllegalArgumentException) { }
        assertEquals("1-0",s.current!!.result)
    }
    @Test fun videoFinalizationBelongsToOriginalGameEvenAfterSwitch() {
        val s=service(Memory());s.create();val first=s.current!!.id
        val clip=SavedVideo("one.mp4",10,VideoStatus.RECORDING);s.video(first,clip);s.create();val second=s.current!!.id
        s.video(first,clip.copy(status=VideoStatus.READY));s.video(first,clip)
        assertEquals(second,s.current!!.id);assertTrue(s.current!!.videos.isEmpty())
        s.open(first);assertEquals(VideoStatus.READY,s.current!!.videos.single().status)
        s.pause();s.video(first,SavedVideo("fragment.mp4",20,VideoStatus.INTERRUPTED,"source inactive"))
        s.open(second);s.open(first)
        assertEquals(VideoStatus.INTERRUPTED,s.current!!.videos.last().status)
        assertEquals("source inactive",s.current!!.videos.last().error)
    }
    @Test fun failedWriteDoesNotPublishAnUnsavedMoveAndFenMismatchIsRejected() {
        val repo=Memory();val s=service(repo);s.create();s.resume();val previous=s.current
        repo.fail=true
        try { s.observe(s.runToken!!,observation("e4"));fail() } catch(_:IllegalStateException) { }
        assertEquals(previous,s.current)
        repo.fail=false
        try { s.observe(s.runToken!!,observation("e4").copy(fen=BayesianMoveTracker.START_FEN));fail() } catch(_:IllegalArgumentException) { }
        assertEquals(previous,s.current)
    }
}
