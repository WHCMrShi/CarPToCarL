package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import io.github.shaonialife.carptocar.video.VideoSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchPressStateTest {
    @Test fun heldTipStaysOneGestureUntilActualRelease() {
        val state = TouchPressState()
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
        // 报告可在任意长停顿后到达；状态机没有 elapsed-time 猜测或计时器。
        repeat(100) { assertEquals(TouchPressState.Change.MOVE, state.accept(true)) }
        assertTrue(state.pressed)
        assertEquals(TouchPressState.Change.UP, state.accept(false))
        assertEquals(TouchPressState.Change.IDLE, state.accept(false))
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
    }

    @Test fun explicitSessionResetStartsFreshGesture() {
        val state = TouchPressState()
        state.accept(true)
        state.reset()
        assertFalse(state.pressed)
        assertEquals(TouchPressState.Change.IDLE, state.accept(false))
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
    }

    @Test fun retiringInputRejectsOldReaderTokenAndNewInputStartsReleased() {
        val state = TouchPressState()
        val old = state.newSession()
        state.accept(true)
        val fresh = state.newSession()
        assertFalse(state.isCurrent(old))
        assertTrue(state.isCurrent(fresh))
        assertFalse(state.pressed)
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
    }

    @Test fun retiredHoldEndsAtRealReleaseOrReaderReplacement() {
        val state = TouchPressState()
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
        state.retireGesture()
        state.retireGesture()
        assertEquals(TouchPressState.Change.IDLE, state.accept(true))
        state.newSession()
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
        assertEquals(TouchPressState.Change.UP, state.accept(false))
        state.retireGesture()
        assertEquals(TouchPressState.Change.DOWN, state.accept(true))
    }

    @Test fun screenReplacementReleasesGestureButRetainsEventReaderUntilControlEnds() {
        fun screen() = VideoSender("127.0.0.1", 5000, StreamFrameCipher.ChaCha(ByteArray(32)), 1412, 654, log = {})
        val state = CarLifeHijack::class.java.getDeclaredField("touchState")
            .apply { isAccessible = true }.get(CarLifeHijack) as TouchPressState
        val old = screen()
        val next = screen()
        val reader = CarLifeHijack.beginTouchInput()
        try {
            CarLifeHijack.bindProjection(old)
            assertEquals(TouchPressState.Change.DOWN, state.accept(true))
            CarLifeHijack.detach(old, retainingControl = true)
            assertFalse(state.pressed)
            CarLifeHijack.bindProjection(next)
            assertTrue(state.isCurrent(reader))
            repeat(3) { assertEquals(TouchPressState.Change.IDLE, state.accept(true)) }
            assertEquals(TouchPressState.Change.IDLE, state.accept(false))
            assertEquals(TouchPressState.Change.DOWN, state.accept(true))
            CarLifeHijack.detach(old, retainingControl = true)
            assertTrue(state.pressed)
            // Control can close before a failed screen is replaced.
            CarLifeHijack.detach(next, retainingControl = true)
            assertTrue(state.isCurrent(reader))
            CarLifeHijack.detach(next)
            assertFalse(state.isCurrent(reader))
        } finally {
            CarLifeHijack.detach(null)
        }
    }
}
