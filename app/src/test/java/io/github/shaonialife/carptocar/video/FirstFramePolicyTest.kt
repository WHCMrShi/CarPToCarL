package io.github.shaonialife.carptocar.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstFramePolicyTest {
    private fun replay(enabled: Boolean = true, idr: Boolean = true, sameSource: Boolean = true,
        latestAge: Long = 34, gopAge: Long = 529) =
        FirstFramePolicy.shouldReplay(enabled, idr, sameSource, latestAge, gopAge)

    @Test fun replayRequiresCurrentSourceAndConfiguredIdr() {
        assertTrue(replay())
        assertFalse(replay(idr = false))
        assertFalse(replay(sameSource = false))
        assertFalse(replay(enabled = false))
    }

    @Test
    fun `默认值是可以立即起播的`() {
        // 默认必须是「立即起播」，否则 CL3D 上又会空等 5 秒
        assertTrue(FirstFramePolicy.DEFAULT_USE_CACHED_GOP)
    }

    @Test fun freshnessBelongsToTheLatestPictureNotTheIdr() {
        assertTrue(replay(latestAge = 250, gopAge = 3_000))
        assertFalse(replay(latestAge = 251))
        assertFalse(replay(latestAge = -1))
        assertFalse(replay(gopAge = 3_001))
        assertFalse(replay(gopAge = 33))
    }

}
