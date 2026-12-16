package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.airplay.GatewayRetry.Action
import io.github.shaonialife.carptocar.airplay.PairingRecovery.*
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession.CarPlayEndpoint
import io.github.shaonialife.carptocar.net.AirPlayPortSource
import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException

class GatewayRetryTest {
    private val gateway = CarPlayEndpoint("test", "", 0, 0, 7000, null, null, null,
        listOf("127.0.0.1"), airPlayPortSource = AirPlayPortSource.FALLBACK)
    private val retry = GatewayRetry()

    @Test fun recoveryCannotOpenTcpUntilTheTargetReturns() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = AirPlayClient(gateway.copy(airPlayPort = server.localPort), {})
            try {
                client.pairingRecovery = { ABSENT }
                assertFalse(client.reconnect(1_000))
                client.pairingRecovery = { PRESENT }
                assertTrue(client.reconnect(1_000))
                server.soTimeout = 1_000
                server.accept().close()
            } finally {
                client.dispose()
            }
        }
    }

    @Test fun noVehicleStopsRecoveryButDoesNotBlockInitialStartOrReturn() {
        fun state(established: Boolean = true, due: Boolean = false, bluetooth: Boolean = false,
                  invite: Boolean = false, wifi: Boolean = false) =
            PairingRecovery.assess(established, due, bluetooth, invite, wifi)
        assertNull(state(established = false))
        assertEquals(ABSENT, state())
        assertEquals(NETWORK_ONLY, state(wifi = true))
        assertEquals(PRESENT, state(bluetooth = true))
        assertEquals(PRESENT, state(invite = true, wifi = true))
        assertEquals(ABSENT, state(due = true, wifi = true))
        assertEquals(ABSENT, state(due = true, invite = true))
        assertEquals(PRESENT, state(due = true, bluetooth = true))
        assertEquals(ABSENT, state(established = false, due = true))
    }

    @Test fun onlyConsecutiveGatewayRefusalsSlowRecoveryAndDelayIsCapped() {
        var now = 0L
        assertEquals(Action.DIAL, retry.next(now, gateway, NETWORK_ONLY))
        for (delay in listOf(2_000L, 2_000L, 4_000L, 8_000L, 8_000L)) {
            retry.afterAttempt(now, gateway, NETWORK_ONLY)
            now += delay
            assertEquals(Action.WAIT, retry.next(now - 1, gateway, NETWORK_ONLY))
            assertEquals(Action.DIAL, retry.next(now, gateway, NETWORK_ONLY))
        }
        retry.afterAttempt(now, null, NETWORK_ONLY)
        retry.afterAttempt(now + 2_000, gateway, NETWORK_ONLY)
        assertEquals(Action.DIAL, retry.next(now + 4_000, gateway, NETWORK_ONLY))
    }

    @Test fun recheckStopsOnLossOrResumesOnInvitationOrNewEndpointEvenAtSamePort() {
        repeat(3) { retry.afterAttempt(it * 2_000L, gateway, NETWORK_ONLY) }
        assertEquals(Action.WAIT, retry.next(6_000, gateway, NETWORK_ONLY))
        assertEquals(Action.STOP, retry.next(6_000, gateway, ABSENT))
        assertEquals(Action.DIAL, retry.next(6_000, gateway, PRESENT))
        for (source in listOf(AirPlayPortSource.MDNS, AirPlayPortSource.IAP2)) {
            assertEquals(Action.DIAL, retry.next(6_000, gateway.copy(airPlayPortSource = source), NETWORK_ONLY))
        }
        val changed = gateway.copy(ipAddresses = listOf("127.0.0.2"))
        assertEquals(Action.DIAL, retry.next(6_000, changed, NETWORK_ONLY))
        retry.afterAttempt(6_000, changed, NETWORK_ONLY)
        assertEquals(Action.DIAL, retry.next(8_000, changed, NETWORK_ONLY))
    }

    @Test fun initialPairingAndAnnouncedPortsKeepTheirCadence() {
        val announced = gateway.copy(airPlayPortSource = AirPlayPortSource.MDNS)
        for ((target, state) in listOf(gateway to null, gateway to PRESENT, announced to NETWORK_ONLY)) {
            repeat(5) {
                retry.afterAttempt(it * 2_000L, target, state)
                assertEquals(Action.DIAL, retry.next((it + 1) * 2_000L, target, state))
            }
        }
    }

    @Test fun timeoutsAndOtherConnectionErrorsAreNotRefusals() {
        assertTrue(GatewayRetry.isRefusal(SocketException("connect failed: ECONNREFUSED")))
        assertTrue(GatewayRetry.isRefusal(ConnectException("Connection refused")))
        assertFalse(GatewayRetry.isRefusal(ConnectException("Network unreachable")))
        assertFalse(GatewayRetry.isRefusal(SocketTimeoutException("connect timed out")))
    }
}
