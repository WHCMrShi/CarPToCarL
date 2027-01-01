package io.github.shaonialife.carptocar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectRetryTest {
    @Test fun inviteTakesOverSleepingRetryAndOldCleanupKeepsSuccessor() {
        val retries = ConnectRetry(3)
        val sleeping = checkNotNull(retries.queue())
        val invite = checkNotNull(retries.prioritizeInvite())
        assertNull(retries.prioritizeInvite())
        assertTrue(retries.acceptSetup(invite) { true })
        val successor = checkNotNull(retries.queue())

        assertFalse(retries.acceptSetup(sleeping) { error("Stale worker tried to claim setup") })
        retries.release(sleeping)
        retries.release(invite)
        assertTrue(retries.isPending(successor))
        assertEquals(1, successor.attempt)
        assertNull(retries.queue())
    }

    @Test fun fastFailureCanQueueNextAttemptBeforePreviousWorkerFinishes() {
        val retries = ConnectRetry(3)
        var queued = retries.queue()
        repeat(3) { index ->
            val pending = checkNotNull(queued)
            assertEquals(index + 1, pending.attempt)
            assertTrue(retries.acceptSetup(pending) { true })
            queued = retries.queue()
            retries.release(pending)
            queued?.let { assertTrue(retries.isPending(it)) }
            assertFalse(retries.acceptSetup(pending) { error("Consumed ticket reused") })
        }
        assertTrue(retries.exhausted)
        assertNull(retries.queue())
        assertNull(retries.prioritizeInvite())
        retries.reset()
        assertEquals(1, checkNotNull(retries.queue()).attempt)
    }

    @Test fun missingSetupClaimAndNetworkCancellationDoNotConsumeBudget() {
        val retries = ConnectRetry(3)
        assertNull(retries.queue { false })
        val busy = checkNotNull(retries.queue())
        assertFalse(retries.acceptSetup(busy) { false })
        retries.release(busy)

        val cancelled = checkNotNull(retries.queue())
        assertEquals(1, cancelled.attempt)
        retries.cancelPending()
        val next = checkNotNull(retries.queue())
        assertFalse(retries.acceptSetup(cancelled) { error("Cancelled ticket reused") })
        retries.release(cancelled)
        assertTrue(retries.isPending(next))
        assertEquals(1, next.attempt)
    }

    @Test fun manualRestartAndFreshEndpointRevokeOldOwners() {
        val retries = ConnectRetry(3)
        val beforeRestart = checkNotNull(retries.queue())
        retries.reset()
        val beforeEndpoint = checkNotNull(retries.queue())
        assertFalse(retries.acceptSetup(beforeRestart) { error("Pre-stop ticket reused") })
        assertFalse(retries.acceptSetup(null) { false })
        assertTrue(retries.isPending(beforeEndpoint))
        assertTrue(retries.acceptSetup(null) { true })
        assertFalse(retries.isPending(beforeEndpoint))
        assertEquals(1, checkNotNull(retries.queue()).attempt)
    }
}
