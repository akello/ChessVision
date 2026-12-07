package dev.chessvision.app.video

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoReviewPlanTest {
    @Test fun postgameUsesOneLitePass() {
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel(null))
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel("INTERRUPTED"))
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel("RUNNING"))
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel("NO_PATH"))
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel("ORIGINAL_CONFLICT"))
        assertEquals(VideoRecovery.Model.LITE, VideoRecovery.nextModel("LITE_NO_PATH"))
        assertEquals(null, VideoRecovery.nextModel("LITE_V2_NO_PATH"))
        assertEquals(null, VideoRecovery.nextModel("LITE_V2_AMBIGUOUS"))
        assertEquals(null, VideoRecovery.nextModel("READY"))
        assertEquals(null, VideoRecovery.nextModel("APPLIED"))
    }
}
