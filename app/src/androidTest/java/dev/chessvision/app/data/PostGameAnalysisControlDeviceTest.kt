package dev.chessvision.app.data

import android.app.Application
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.session.SessionController
import dev.chessvision.app.session.SessionState
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class PostGameAnalysisControlDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun waitFor(check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            Thread.sleep(20)
        }
        fail("Timed out waiting for session state")
    }

    @Test fun stoppedAnalysisStaysStoppedAcrossGameSwitchAndControllerRestart() {
        val name = "analysis-control-${UUID.randomUUID()}.db"
        fun open() = Room.databaseBuilder(context, GameDatabase::class.java, name).build()
        var db = open()
        var controller = SessionController(context.applicationContext as Application) { db }
        val state = AtomicReference<SessionState>()
        fun attach(): () -> Unit {
            lateinit var unsubscribe: () -> Unit
            instrumentation.runOnMainSync { unsubscribe = controller.subscribe { state.set(it) } }
            return unsubscribe
        }
        var unsubscribe = attach()
        var firstId: String? = null
        try {
            waitFor { state.get()?.loaded == true }
            controller.create()
            waitFor { state.get()?.current != null }
            firstId = requireNotNull(state.get().current).id
            controller.stopPostGameAnalysis()
            waitFor { state.get()?.postGameAnalysis == "STOPPED_BY_USER" }
            controller.create()
            waitFor { state.get()?.current?.id != firstId }
            assertNotNull(RoomGameRepository(db).get(requireNotNull(firstId)))
            instrumentation.runOnMainSync { unsubscribe() }
            controller.close()

            db = open()
            controller = SessionController(context.applicationContext as Application) { db }
            unsubscribe = attach()
            waitFor { state.get()?.loaded == true }
            controller.open(requireNotNull(firstId))
            waitFor { state.get()?.current?.id == firstId && state.get()?.postGameAnalysis == "STOPPED_BY_USER" }
            controller.resumePostGameAnalysis()
            waitFor { state.get()?.postGameAnalysis != "STOPPED_BY_USER" }
        } finally {
            runCatching { instrumentation.runOnMainSync { unsubscribe() } }
            runCatching { controller.close() }
            firstId?.let { context.getSharedPreferences("postgame-analysis-control", 0).edit().remove(it).commit() }
            context.deleteDatabase(name)
        }
    }
}
