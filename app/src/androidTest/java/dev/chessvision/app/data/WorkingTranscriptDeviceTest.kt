package dev.chessvision.app.data

import android.app.Application
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.journal.FrameEvidence
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.HistoricalMoveGraph
import dev.chessvision.app.recovery.SpeculativeMoveBeam
import dev.chessvision.app.recovery.WorkingObservationGate
import dev.chessvision.app.session.GameHistory
import dev.chessvision.app.session.SessionController
import dev.chessvision.app.session.SessionState
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class WorkingTranscriptDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun waitFor(check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            Thread.sleep(20)
        }
        fail("Timed out waiting for session worker")
    }
    private fun probability(sans: String): FloatArray {
        val fen=GameHistory.replay(BayesianMoveTracker.START_FEN,sans).fen
        val colors=HistoricalMoveGraph.colors(fen)
        return FloatArray(832).also { p ->
            for (square in colors.indices) {
                val base=square*13
                for (i in 0..12) p[base+i]=.02f/13
                p[base+when(colors[square]) { '.' -> 0; 'W' -> 1; else -> 7 }]+=.98f
            }
        }
    }
    private fun sample(sequence: Long,elapsed: Long,p: FloatArray,
        selected: Int = 0, kind: String = "CONSISTENT"): FrameEvidence {
        val start=GameHistory.replay(BayesianMoveTracker.START_FEN,"")
        val input=MeasuredInput("primary","full","optical-flow",.2,64,1920,1080,0,
            doubleArrayOf(0.0,0.0,1920.0,1080.0,200.0,100.0,1700.0,100.0,
                1700.0,1000.0,200.0,1000.0),p)
        return FrameEvidence(sequence,elapsed,System.currentTimeMillis(),elapsed*1_000_000,
            kind,start,null,listOf(input),selected)
    }
    private fun attach(controller: SessionController, state: AtomicReference<SessionState>): () -> Unit {
        lateinit var unsubscribe: () -> Unit
        instrumentation.runOnMainSync { unsubscribe=controller.subscribe { state.set(it) } }
        return unsubscribe
    }
    @Test fun workingDatabaseMigrationKeepsRecordedParty() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyWorkingDatabaseMigration")=="true")
        val db=GameDatabase.open(context)
        try {
            assertEquals(7,db.openHelper.writableDatabase.version)
            val saved=RoomGameRepository(db).get("a010cab3-3680-4a6c-935f-f4885afb65c2")
            assertNotNull(saved)
            assertTrue(requireNotNull(saved).moves.size>=11)
            assertTrue(saved.videos.isNotEmpty())
        } finally { db.close() }
    }
    @Test fun recordedPhoneCadenceAdvancesWorkingCheckpoint() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyRecordedWorkingCadence")=="true")
        val gameId="fd573fa9-7296-429d-915f-f99d57f5a482"
        val db=GameDatabase.open(context)
        try {
            val row=requireNotNull(db.working().get(gameId))
            val beam=SpeculativeMoveBeam.restore(row.anchorFen,row.frontier)
            val gate=WorkingObservationGate()
            val frames=db.journal().recoveryFrames(row.runId,row.sequence+1,200)
            var settled=0
            var updated=0
            for (frame in frames) {
                val inputs=frame.evidence?.let(EvidenceCodec::decode).orEmpty()
                fun valid(input: MeasuredInput): Boolean {
                    val g=input.geometry
                    return input.probabilities!=null && g.size==12 && g.all(Double::isFinite) &&
                        BoardGeometry.inFrame(BoardFit((0..3).map { Point(g[4+2*it],g[5+2*it]) },
                            input.inliers,input.sigma),input.width,input.height)
                }
                val input=inputs.getOrNull(frame.selectedInput)?.takeIf(::valid)
                    ?: inputs.firstOrNull { it.source=="primary" && valid(it) }
                    ?: inputs.firstOrNull(::valid)
                val p=gate.offer(input?.probabilities,frame.elapsedMs) ?: continue
                settled++
                if(beam.observe(p).status==SpeculativeMoveBeam.Status.UPDATED) updated++
            }
            assertTrue("No repeated observation after saved checkpoint",settled>=2)
            assertEquals("Working beam stalled on a settled saved frame",settled,updated)
        } finally { db.close() }
    }
    @Test fun draftSurvivesRestartAndCorrectsWithoutChangingConfirmedPgn() {
        val name="working-${UUID.randomUUID()}.db"
        fun open()=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        var db=open()
        var controller=SessionController(context.applicationContext as Application) { db }
        val state=AtomicReference<SessionState>()
        var unsubscribe=attach(controller,state)
        try {
            waitFor { state.get()?.loaded==true }
            controller.create()
            waitFor { state.get()?.current!=null }
            val id=requireNotNull(state.get().current).id
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            var token=requireNotNull(state.get().runToken)
            val start=SystemClock.elapsedRealtime()
            for (i in 0..2) controller.evidence(token,sample(i+1L,start+i*350L,probability("e4")))
            waitFor { db.working().get(id)?.bestSans=="e4" }
            assertTrue(RoomGameRepository(db).get(id)!!.moves.isEmpty())
            controller.pause(token)
            waitFor { state.get()?.runToken==null }
            instrumentation.runOnMainSync { unsubscribe() }
            controller.close()

            db=open()
            assertEquals("e4",db.working().get(id)!!.bestSans)
            controller=SessionController(context.applicationContext as Application) { db }
            unsubscribe=attach(controller,state)
            waitFor { state.get()?.loaded==true && state.get()?.current?.id==id }
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            token=requireNotNull(state.get().runToken)
            val later=SystemClock.elapsedRealtime()+1000
            for (i in 0..19) controller.evidence(token,sample(i+1L,later+i*350L,probability("d4 d5")))
            waitFor { db.working().get(id)?.bestSans=="d4 d5" }
            assertTrue(RoomGameRepository(db).get(id)!!.moves.isEmpty())
            waitFor { state.get().workingTranscript=="d4 d5" }
            assertEquals("d4 d5",state.get().workingTranscript)
        } finally {
            runCatching { instrumentation.runOnMainSync { unsubscribe() } }
            runCatching { controller.close() }
            context.deleteDatabase(name)
        }
    }
    @Test fun manualRevisionRebasesWorkingFrontier() {
        val name="working-edit-${UUID.randomUUID()}.db"
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        val controller=SessionController(context.applicationContext as Application) { db }
        val state=AtomicReference<SessionState>()
        val unsubscribe=attach(controller,state)
        try {
            waitFor { state.get()?.loaded==true }
            controller.create()
            waitFor { state.get()?.current!=null }
            val id=requireNotNull(state.get().current).id
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            val token=requireNotNull(state.get().runToken)
            val time=SystemClock.elapsedRealtime()
            for (i in 0..2) controller.evidence(token,sample(i+1L,time+i*350L,probability("e4")))
            waitFor { db.working().get(id)?.bestSans=="e4" }
            controller.pause(token)
            waitFor { state.get()?.runToken==null }
            controller.correct("d4")
            waitFor { state.get()?.current?.moves?.map { it.san }==listOf("d4") }
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            assertNull(db.working().get(id))
            val next=requireNotNull(state.get().runToken)
            val later=SystemClock.elapsedRealtime()+1000
            for (i in 0..2) controller.evidence(next,sample(i+1L,later+i*350L,probability("d4 d5")))
            waitFor { db.working().get(id)?.bestSans=="d4 d5" }
            assertEquals(listOf("d4"),RoomGameRepository(db).get(id)!!.moves.map { it.san })
        } finally {
            instrumentation.runOnMainSync { unsubscribe() }
            controller.close()
            context.deleteDatabase(name)
        }
    }
    @Test fun rejectedLiveSelectionStillAdvancesWorkingDraftFromMeasuredFrame() {
        val name="working-conflict-${UUID.randomUUID()}.db"
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        val controller=SessionController(context.applicationContext as Application) { db }
        val state=AtomicReference<SessionState>()
        val unsubscribe=attach(controller,state)
        try {
            waitFor { state.get()?.loaded==true }
            controller.create()
            waitFor { state.get()?.current!=null }
            val id=requireNotNull(state.get().current).id
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            val token=requireNotNull(state.get().runToken)
            val time=SystemClock.elapsedRealtime()
            for (i in 0..2) controller.evidence(token,sample(i+1L,time+i*350L,
                probability("e4"),selected=-1,kind="CONFLICT"))
            waitFor { db.working().get(id)?.bestSans=="e4" }
            assertTrue(RoomGameRepository(db).get(id)!!.moves.isEmpty())
        } finally {
            instrumentation.runOnMainSync { unsubscribe() }
            controller.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun confirmedTrackerMovePrunesOldWorkingOpening() {
        val name="working-confirm-${UUID.randomUUID()}.db"
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        val controller=SessionController(context.applicationContext as Application) { db }
        val state=AtomicReference<SessionState>()
        val unsubscribe=attach(controller,state)
        try {
            waitFor { state.get()?.loaded==true }
            controller.create()
            waitFor { state.get()?.current!=null }
            val id=requireNotNull(state.get().current).id
            controller.resume()
            waitFor { state.get()?.runToken!=null }
            val token=requireNotNull(state.get().runToken)
            val time=SystemClock.elapsedRealtime()
            for(i in 0..2) controller.evidence(token,sample(i+1L,time+i*350L,probability("e4")))
            waitFor { db.working().get(id)?.bestSans=="e4" }
            val confirmed=GameHistory.replay(BayesianMoveTracker.START_FEN,"e4")
            controller.evidence(token,sample(4,time+1500,probability("e4")).copy(after=confirmed))
            waitFor { state.get()?.current?.moves?.map { it.san }==listOf("e4") }
            controller.evidence(token,sample(5,time+1850,probability("e4")))
            waitFor { db.working().get(id)?.anchorMoves?.let(GameHistory::sans)==listOf("e4") }
            for(i in 0..2) controller.evidence(token,sample(i+6L,time+2200+i*350L,probability("e4 e5")))
            waitFor { db.working().get(id)?.bestSans=="e4 e5" }
            assertEquals(listOf("e4"),RoomGameRepository(db).get(id)!!.moves.map { it.san })
        } finally {
            instrumentation.runOnMainSync { unsubscribe() }
            controller.close()
            context.deleteDatabase(name)
        }
    }
}
