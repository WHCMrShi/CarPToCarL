package io.github.shaonialife.carptocar.bt

import org.junit.Assert.*
import org.junit.Test

class IdleResumeWindowTest {
    private val window = IdleResumeWindow()
    private val delays = mutableListOf<Long>()

    private fun defer(now: Long, expired: Boolean = true): Boolean =
        window.defer(now, expired) { delays.add(it) }

    @Test fun longGapGetsOnlyOneBoundedWindow() {
        assertFalse(defer(0, false))
        assertTrue(defer(360_000))
        assertTrue(defer(361_999))
        assertFalse(defer(362_000))
        assertFalse(defer(365_000))
        assertEquals(listOf(2_000L), delays)
    }

    @Test fun lateRecheckAfterAnotherLongPauseCannotRenewTheWindow() {
        assertFalse(defer(170_000, false))
        assertTrue(defer(180_000))
        assertFalse(defer(200_000))
        assertEquals(listOf(2_000L), delays)
    }

    @Test fun longGapBeforeExpiryAndShortGapAtExpiryDoNotScheduleAnything() {
        assertFalse(defer(0, false))
        assertFalse(defer(170_001, false))
        assertFalse(defer(180_000))
        assertTrue(delays.isEmpty())
    }

    @Test fun cancellationAndNewStartupDiscardOldGrace() {
        assertFalse(defer(0, false))
        assertTrue(defer(180_000))
        assertFalse(defer(180_001, false))
        assertFalse(defer(180_002))
        assertTrue(defer(360_000))
        window.reset()
        assertFalse(defer(360_001))
        assertEquals(listOf(2_000L, 2_000L), delays)
    }

    @Test fun graceDoesNotChangeIdleDeadline() {
        val budget = IdleBudget()
        assertFalse(defer(0, budget.expired(0, "car", false)))
        assertTrue(defer(200_000, budget.expired(200_000, "car", false)))
        assertEquals(180_000L, budget.deadline)
        assertTrue(budget.isDue(201_000))
        assertFalse(defer(202_000, budget.expired(202_000, "car", false)))
        assertTrue(budget.isDue(202_000))
    }
}
