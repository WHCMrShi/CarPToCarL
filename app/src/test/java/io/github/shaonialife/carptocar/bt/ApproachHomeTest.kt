package io.github.shaonialife.carptocar.bt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApproachHomeTest {
    @Test fun onlyFirstFrameOfAutomaticConnectionMayOpenHome() {
        val home = ApproachHome(4)
        assertTrue(home.claim(true, 4, visible = false, unlocked = true))
        assertFalse(home.claim(true, 4, visible = false, unlocked = true))
    }

    @Test fun alreadyVisibleOrVisitedWhileConnectingDoesNotReopen() {
        assertFalse(ApproachHome(4).claim(true, 4, visible = true, unlocked = true))
        assertFalse(ApproachHome(4).claim(true, 5, visible = false, unlocked = true))
    }

    @Test fun lockedOrDisabledDoesNotLaunchOnLaterRetry() {
        for (enabled in listOf(true, false)) {
            val home = ApproachHome(4)
            assertFalse(home.claim(enabled, 4, visible = false, unlocked = !enabled))
            assertFalse(home.claim(true, 4, visible = false, unlocked = true))
        }
    }
}
