package io.github.shaonialife.carptocar.bt

import org.junit.Assert.*
import org.junit.Test

class IdleBudgetTest {
    private val budget = IdleBudget()

    @Test fun retryCheckReadsTheCurrentDeadlineWithoutChangingIt() {
        assertFalse(budget.isDue(500_000))
        budget.expired(500_000, "car", false)
        assertFalse(budget.isDue(679_999))
        assertTrue(budget.isDue(680_000))
        assertTrue(budget.isDue(681_999))
        assertEquals(680_000L, budget.deadline)
        budget.expired(682_000, "car", true)
        assertFalse(budget.isDue(682_000))
        budget.expired(683_000, "car", false)
        budget.clear()
        assertFalse(budget.isDue(900_000))
    }

    @Test fun startupHasThreeMinutesEvenWithRepeatedDisconnects() {
        assertFalse(budget.expired(1_000, "car", false))
        assertFalse(budget.expired(31_000, "car", false))
        assertFalse(budget.expired(180_999, "car", false))
        assertTrue(budget.expired(181_000, "car", false))
    }

    @Test fun lossAfterContactGetsAFreshThreeMinutes() {
        assertFalse(budget.expired(0, "car", false))
        assertFalse(budget.expired(179_000, "car", true))
        assertEquals(0L, budget.deadline)
        assertFalse(budget.expired(200_000, "car", false))
        // Repeated loss, ordinary backoffs and a slow pairing window must not move the deadline.
        for (elapsed in listOf(3_000L, 13_000L, 30_000L, 43_000L, 60_000L, 120_000L, 179_999L)) {
            assertFalse(budget.expired(200_000 + elapsed, "car", false))
            assertEquals(380_000L, budget.deadline)
        }
        assertTrue(budget.expired(380_000, "car", false))
    }

    @Test fun activeTransportCanOutlastBluetoothAndItsLossStartsTheClock() {
        assertFalse(budget.expired(0, "car", true))
        assertFalse(budget.expired(600_000, "car", true))
        assertEquals(0L, budget.deadline)
        assertFalse(budget.expired(601_000, "car", false))
        assertEquals(781_000L, budget.deadline)
    }

    @Test fun contactAtTheDeadlineWinsAndClearsTheOldAlarm() {
        assertFalse(budget.expired(0, "car", false))
        assertFalse(budget.expired(180_000, "car", true))
        assertEquals(0L, budget.deadline)
        assertFalse(budget.expired(180_001, "car", false))
        assertEquals(360_001L, budget.deadline)
    }

    @Test fun noRequestMeansDisconnectAndStaleAlarmCannotStartTheClock() {
        assertFalse(budget.expired(0, null, false))
        assertFalse(budget.expired(200_000, null, false))
        assertEquals(0L, budget.deadline)
    }

    @Test fun stopAndRestartDoNotInheritTheOldDeadline() {
        budget.expired(0, "car", false)
        budget.clear()
        assertFalse(budget.expired(170_000, "car", false))
        assertFalse(budget.expired(180_000, "car", false))
        assertTrue(budget.expired(350_000, "car", false))
    }

    @Test fun onlyAnActualTargetChangeResetsTheWait() {
        budget.expired(0, "ab", false)
        budget.expired(50_000, "AB", false)
        assertEquals(180_000L, budget.deadline)
        assertFalse(budget.expired(180_000, "cd", false))
        assertEquals(360_000L, budget.deadline)
    }
}
