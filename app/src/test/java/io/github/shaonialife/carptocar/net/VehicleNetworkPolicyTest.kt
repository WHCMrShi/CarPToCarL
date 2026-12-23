package io.github.shaonialife.carptocar.net

import org.junit.Assert.*
import org.junit.Test

class VehicleNetworkPolicyTest {
    @Test fun cacheMissWaitsPassivelyUntilFreshCredentialsTakeOver() {
        var now = 0L
        var probes = 0
        assertFalse(VehicleNetworkPolicy.awaitReuse(
            { now < 4_000 }, { false }, { false }, { probes++; false }, { now }, { now += it },
        ))
        assertEquals(1, probes)
        assertEquals(4_000L, now)
    }

    @Test fun existingNetworkCanBeVerifiedEvenWhenSynchronousSsidIsRedacted() {
        assertTrue(VehicleNetworkPolicy.awaitReuse(
            { true }, { false }, { false }, { true }, { 0L }, { fail() },
        ))
    }

    @Test fun lateAssociationOrVerifiedInvitationStillRequiresSuccessfulAdoption() {
        for (viaInvite in listOf(false, true)) {
            var now = 0L
            assertTrue(VehicleNetworkPolicy.awaitReuse(
                { now < 5_000 }, { !viaInvite && now >= 1_000 }, { viaInvite && now >= 1_000 },
                { now >= 2_000 }, { now }, { now += it },
            ))
            assertEquals(2_000L, now)
        }
    }

    @Test fun freshCredentialsDuringProbeRetireCachedResult() {
        var valid = true
        assertFalse(VehicleNetworkPolicy.awaitReuse(
            { valid }, { true }, { false }, { valid = false; true }, { 0L }, { fail() },
        ))
    }

    @Test fun deadlineDoesNotExtendAndCancellationDuringObservationWins() {
        var now = 0L
        assertFalse(VehicleNetworkPolicy.awaitPresence({ true }, { false }, { now }, { now += it }, 2_500))
        assertEquals(2_500L, now)
        var valid = true
        assertFalse(VehicleNetworkPolicy.awaitPresence({ valid }, { valid = false; true }, { 0 }, { fail() }))
    }

    @Test fun latePresenceReleasesSameWaitAndInterruptPreservesCancellation() {
        var now = 0L
        assertTrue(VehicleNetworkPolicy.awaitPresence({ true }, { now >= 1_000 }, { now }, { now += it }))
        assertEquals(1_000L, now)
        try {
            assertFalse(VehicleNetworkPolicy.awaitPresence({ true }, { false }, { 0 }, { throw InterruptedException() }))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun oldOrRedactedObservationsCannotAuthorizeNewNetwork() {
        val identities = LiveWifiIdentity<Int>()
        val old = identities.restart()
        assertTrue(identities.update(old, 1, "car"))
        assertTrue(identities.observed("car"))
        assertFalse(identities.update(old, 1, "car"))
        assertTrue(identities.matches("car", listOf(1)))
        assertFalse(identities.matches("car", listOf(2)))
        assertFalse(identities.update(old, 1, "<unknown ssid>"))
        assertFalse(identities.observed("car"))
        assertFalse(identities.matches("car", listOf(1)))
        val current = identities.restart()
        assertFalse(identities.update(old, 1, "car"))
        assertFalse(identities.matches("car", listOf(1)))
        identities.update(current, 2, "car")
        identities.lost(old, 2)
        assertTrue(identities.matches("car", listOf(2)))
        identities.lost(current, 2)
        assertFalse(identities.observed("car"))
        assertTrue(identities.update(current, 3, "car"))
        assertFalse(identities.matches("car", listOf(2)))
    }

    @Test fun unsuccessfulMigrationRetriesButCompletedMigrationDoesNotDisruptLiveNetwork() {
        val migration = OwnedSuggestionMigration()
        var calls = 0
        assertFalse(migration.ensure { calls++; false })
        assertTrue(migration.ensure { calls++; true })
        assertTrue(migration.ensure { fail("must not remove suggestions again during same connector lifetime"); false })
        assertEquals(2, calls)
    }
}
