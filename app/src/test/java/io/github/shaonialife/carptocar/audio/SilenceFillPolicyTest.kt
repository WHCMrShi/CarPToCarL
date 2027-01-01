package io.github.shaonialife.carptocar.audio

import org.junit.Assert.*
import org.junit.Test

class SilenceFillPolicyTest {
    @Test fun onlyActivePcmFillUsesTheShorterTickAndBoundsCatchUp() {
        val policy = SilenceFillPolicy()
        assertEquals(100L, policy.tickMs(fillingPcm = false))
        assertEquals(40L, policy.tickMs(fillingPcm = true))
        // 10 包为 73.33 ms，第 11 包会超过 80 ms。
        assertEquals(10, policy.maxPcmFrames(48_000))
        assertEquals(100L, policy.tickMs(fillingPcm = false))
    }

    @Test fun stopUsesNextTickButRealInputOrStartRestoresNormalThreshold() {
        val policy = SilenceFillPolicy()
        assertEquals(300L, policy.thresholdMs())
        repeat(2) { policy.engineStopped() }
        assertEquals(50L, policy.thresholdMs())
        policy.resumed()
        assertEquals(300L, policy.thresholdMs())
        policy.engineStopped(); policy.resumed(); policy.resumed()
        assertEquals(300L, policy.thresholdMs())
        assertEquals(300L, SilenceFillPolicy().thresholdMs())
    }
}
