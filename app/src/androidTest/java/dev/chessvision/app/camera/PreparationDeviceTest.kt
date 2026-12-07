package dev.chessvision.app.camera

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.session.VideoStatus
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PreparationDeviceTest {
    private fun await(timeoutMs:Long=20_000,predicate:()->Boolean) {
        val end=SystemClock.elapsedRealtime()+timeoutMs
        while(!predicate() && SystemClock.elapsedRealtime()<end) Thread.sleep(100)
        assertTrue("Timed out waiting for preparation state",predicate())
    }
    @Test fun testedCameraContinuesIntoVideoWithoutPreviewEvidenceOrViewReparentCrash() {
        val i=InstrumentationRegistry.getInstrumentation()
        val activity=i.startActivitySync(Intent(i.targetContext,SetupHarnessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SetupHarnessActivity
        try {
            await { activity.checkState.stage==BoardSetupCheck.Stage.AWAIT_OCCLUSION }
            assertTrue("CameraX did not provide a larger analysis frame: ${activity.frameWidth}x${activity.frameHeight}",
                maxOf(activity.frameWidth,activity.frameHeight)>=1280)
            assertTrue(activity.evidence.isEmpty());assertTrue(activity.clips.isEmpty())
            i.runOnMainSync { activity.camera.checkPreparedOcclusion() }
            await { activity.checkState.stage==BoardSetupCheck.Stage.COVER }
            activity.covered=true
            await { activity.checkState.stage==BoardSetupCheck.Stage.UNCOVER }
            activity.covered=false
            await { activity.checkState.stage==BoardSetupCheck.Stage.READY }
            val preview=activity.preview
            i.runOnMainSync { activity.activate() }
            await { activity.activation==true && activity.evidence.size>=3 && activity.clips.any { it.status==VideoStatus.RECORDING } }
            assertEquals(1,activity.readyCalls);assertEquals(0,activity.classifierCloses)
            assertSame(preview,activity.preview);assertEquals(1L,activity.evidence.first().sequence)
            // The emulator may report VideoRecordEvent.Start before its encoder emits
            // the first sample; stopping at the third fast synthetic inference can
            // otherwise finalize a zero-byte file (CameraX error 8).
            Thread.sleep(2_500)
            i.runOnMainSync { assertNotNull(preview.parent);activity.camera.stopRecording() }
            await { activity.clips.any { it.status==VideoStatus.READY } }
            assertEquals(1,activity.clips.filter { it.status==VideoStatus.READY }.size)
        } finally {
            i.runOnMainSync { activity.finish() }
            await { activity.classifierCloses==1 }
            activity.clips.map { it.fileName }.distinct().forEach { File(i.targetContext.filesDir,"recordings/$it").delete() }
        }
    }
    @Test fun activationBeforeSuccessfulCheckDoesNotStartEvidenceOrVideo() {
        val i=InstrumentationRegistry.getInstrumentation()
        val activity=i.startActivitySync(Intent(i.targetContext,SetupHarnessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SetupHarnessActivity
        try {
            i.runOnMainSync { activity.activate() }
            await { activity.activation==false }
            assertTrue(activity.evidence.isEmpty());assertTrue(activity.clips.isEmpty())
        } finally {
            i.runOnMainSync { activity.finish() };await { activity.classifierCloses==1 }
        }
    }

    @Test fun videoArchiveSamplesCameraWhileInferenceIsSlow() {
        val i=InstrumentationRegistry.getInstrumentation()
        val activity=i.startActivitySync(Intent(i.targetContext,SetupHarnessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SetupHarnessActivity
        try {
            await { activity.checkState.stage==BoardSetupCheck.Stage.AWAIT_OCCLUSION }
            i.runOnMainSync { activity.camera.checkPreparedOcclusion() }
            await { activity.checkState.stage==BoardSetupCheck.Stage.COVER }
            activity.covered=true
            await { activity.checkState.stage==BoardSetupCheck.Stage.UNCOVER }
            activity.covered=false
            await { activity.checkState.stage==BoardSetupCheck.Stage.READY }
            activity.inferenceDelayMs=1_600
            i.runOnMainSync { activity.activate() }
            await { activity.activation==true && activity.clips.any { it.status==VideoStatus.RECORDING } }
            Thread.sleep(7_000)
            i.runOnMainSync { activity.camera.stopRecording() }
            await { activity.clips.any { it.status==VideoStatus.READY } }
            val clip=activity.clips.last { it.status==VideoStatus.READY }
            val folder=File(i.targetContext.filesDir,"frame-archives/setup-harness/${clip.fileName.removeSuffix(".mp4")}")
            await { File(folder,"frames.tsv").isFile && File(folder,"frames.tsv").readLines().size>=5 }
            val lines=File(folder,"frames.tsv").readLines().drop(1).filter { it.split('\t').size==7 }
            val last=lines.last().split('\t')[0].toLong()
            assertTrue("Archive should see camera frames while inference is busy: $last vs ${activity.evidence.size}",last>activity.evidence.size*2)
            assertTrue(lines.all { row -> val fields=row.split('\t');File(folder,fields[5]).length()==fields[6].toLong() })
        } finally {
            i.runOnMainSync { activity.finish() }
            await { activity.classifierCloses==1 }
            activity.clips.map { it.fileName }.distinct().forEach { name ->
                File(i.targetContext.filesDir,"recordings/$name").delete()
                File(i.targetContext.filesDir,"frame-archives/setup-harness/${name.removeSuffix(".mp4")}").deleteRecursively()
            }
        }
    }
}
