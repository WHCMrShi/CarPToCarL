package io.github.shaonialife.carptocar.bt

import org.junit.Assert.*
import org.junit.Test

class BtLinkRecoveryTest {
    private class Fixture {
        var now = 1_000L
        val links = BtLinkOwnership { now }
        val recovery = BtLinkRecovery({ now }, 180_000L)
        fun claim(direction: String = "outbound") = links.claim(direction)!!
        fun close(owner: BtLinkOwnership.Token, peer: String = "car") {
            assertTrue(owner.finish())
            recovery.noteLost(peer, owner)
        }
    }

    @Test fun realLossKeepsOriginalRecoveryWindowInEitherDirection() {
        for (direction in listOf("outbound", "inbound")) {
            val f = Fixture()
            val owner = f.claim(direction)
            owner.markReady()
            f.close(owner)
            assertNull(f.recovery.target(false))
            assertEquals("car", f.recovery.target(true))
            f.now += 180_000
            assertEquals("car", f.recovery.target(true))
            f.now++
            val expired = f.recovery.decision(true)
            assertNull(expired.target)
            assertTrue(expired.expired)
            assertSame(owner, expired.owner)
        }
    }

    @Test fun unreadyInboundCannotStartRecovery() {
        val f = Fixture()
        f.close(f.claim("inbound"))
        assertNull(f.recovery.target(true))
        assertEquals(0L, f.recovery.lostAt)
    }

    @Test fun lateOldOwnerCannotReplaceNewLoss() {
        val f = Fixture()
        val old = f.claim()
        f.close(old, "old-car")
        val next = f.claim()
        assertNull(f.recovery.target(true))
        f.close(next, "new-car")
        f.recovery.noteLost("old-car", old)
        assertEquals("new-car", f.recovery.target(true))
    }

    @Test fun staleExpiryCleanupCannotClearNewOwnerLoss() {
        val f = Fixture()
        val old = f.claim()
        f.close(old)
        f.now += 180_001
        val expired = f.recovery.decision(true)
        val next = f.claim()
        f.close(next, "new-car")
        f.recovery.clearLoss(expired.owner)
        assertEquals("new-car", f.recovery.target(true))
    }

    @Test fun lossClearedWhileCheckingDeadlineCannotScheduleAnotherDial() {
        var onRead: (() -> Unit)? = null
        val recovery = BtLinkRecovery({ onRead?.invoke(); 1_000L }, 180_000L)
        val owner = BtLinkOwnership { 1_000L }.claim("outbound")!!
        assertTrue(owner.finish())
        recovery.noteLost("car", owner)
        onRead = { recovery.clearLoss(owner) }
        assertNull(recovery.target(true))
    }

    @Test fun endingRecoveryInvalidatesAlreadyCapturedDialOperation() {
        val f = Fixture()
        f.close(f.claim())
        val operation = BtDialOperationScope().capture(f.links) {
            BtDialPolicy.allows("car", "car", f.links.inbound(), true, f.recovery.target(true))
        }
        assertTrue(operation.isCurrent())
        f.recovery.clearLoss()
        assertNull(f.recovery.address)
        assertEquals(0L, f.recovery.lostAt)
        assertFalse(operation.isCurrent())
    }
}
