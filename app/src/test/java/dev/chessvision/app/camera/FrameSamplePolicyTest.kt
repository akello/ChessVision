package dev.chessvision.app.camera

import org.junit.Assert.*
import org.junit.Test

class FrameSamplePolicyTest {
    @Test fun keepsBaselineAndDenseMovementWithoutRepeatingIdleFrames() {
        val policy=FrameSamplePolicy()
        val still=IntArray(256) { 40 }
        assertTrue(policy.accept(0,still))
        assertTrue(policy.accept(100,still)) // first image starts the dense interval
        assertTrue(policy.accept(500,still))
        assertTrue(policy.accept(1_600,still))
        assertFalse(policy.accept(1_700,still))
        val changed=IntArray(256) { 80 }
        assertTrue(policy.accept(1_800,changed))
        assertTrue(policy.accept(1_900,still))
        assertTrue(policy.accept(3_400,still))
        assertFalse(policy.accept(3_500,still))
    }
}
