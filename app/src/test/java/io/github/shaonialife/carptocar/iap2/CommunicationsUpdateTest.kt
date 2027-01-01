package io.github.shaonialife.carptocar.iap2

import android.telephony.ServiceState
import io.github.shaonialife.carptocar.iap2.CommunicationsUpdate.Registration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommunicationsUpdateTest {
    private val home = CommunicationsUpdate(
        cellular = true,
        voiceCapable = true,
        airplaneMode = false,
        signalLevel = 4,
        registration = Registration.HOME,
        operator = "测试网络",
    )

    @Test
    fun answersOnlyRequestedEmptyParametersAndDoesNotDuplicateThem() {
        val request = Iap2Csm.param(4, byteArrayOf()) + Iap2Csm.param(1, byteArrayOf()) +
            Iap2Csm.u8(0, 1) + Iap2Csm.param(4, byteArrayOf()) + Iap2Csm.param(99, byteArrayOf())
        val fields = CommunicationsUpdate.requested(request)
        assertArrayEquals(
            Iap2Csm.u8(1, 4) + Iap2Csm.string(4, "测试网络"),
            home.encode(fields),
        )
        assertTrue(home.encode(emptySet()).isEmpty())
    }

    @Test
    fun encodesP3873FieldsWithoutInventingControlsOrVoicemailCounts() {
        val body = home.encode((0..17).toSet())
        val params = Iap2Csm.parseParams(body).associate { it.id to it.value }
        assertEquals((0..17).toSet() - setOf(3, 9, 10, 11), params.keys)
        assertArrayEquals("测试网络\u0000".encodeToByteArray(), params.getValue(4))
        for (id in listOf(5, 6)) assertArrayEquals(byteArrayOf(1), params.getValue(id))
        for (id in listOf(2, 7, 8) + (12..17)) assertArrayEquals(byteArrayOf(0), params.getValue(id))
        assertTrue(home.encode(setOf(10, 11)).isEmpty())
    }

    @Test
    fun mapsRegisteredAndroidLevelsToOneThroughFiveBars() {
        for (state in listOf(Registration.HOME, Registration.ROAMING)) {
            val registered = home.copy(registration = state)
            for (level in 0..4) {
                assertArrayEquals(
                    Iap2Csm.u8(0, level + 1) + Iap2Csm.u8(1, state.wire),
                    registered.copy(signalLevel = level).encode(setOf(0, 1)),
                )
            }
            assertTrue(registered.copy(signalLevel = null).encode(setOf(0)).isEmpty())
        }
    }

    @Test
    fun lossOfServiceClearsStaleBarsAndCarrier() {
        val noService = Iap2Csm.u8(0, 0) + Iap2Csm.u8(1, 1) + Iap2Csm.string(4, "")
        val requested = setOf(0, 1, 4)
        assertArrayEquals(noService, home.copy(airplaneMode = true, registration = Registration.NOT_REGISTERED).encode(requested))
        assertArrayEquals(noService, home.copy(registration = Registration.NOT_REGISTERED).encode(requested))
        val searching = home.copy(registration = Registration.SEARCHING)
        assertArrayEquals(Iap2Csm.u8(0, 0) + Iap2Csm.u8(1, 2), searching.encode(setOf(0, 1)))
        for (state in listOf(Registration.DENIED, Registration.EMERGENCY_ONLY)) {
            assertArrayEquals(Iap2Csm.u8(0, 0), home.copy(registration = state).encode(setOf(0)))
        }
    }

    @Test
    fun unavailableDataDoesNotFabricateAnOperatorOrNetwork() {
        val unavailable = CommunicationsUpdate(cellular = true, registration = Registration.UNKNOWN)
        assertArrayEquals(Iap2Csm.u8(1, 0), unavailable.encode(setOf(0, 1, 4)))
        assertTrue(home.copy(operator = "bad\u0000name").encode(setOf(4)).isEmpty())
        assertArrayEquals(Iap2Csm.u8(5, 0), CommunicationsUpdate(cellular = false).encode(setOf(0, 1, 4, 5)))
    }

    @Test
    fun registrationUsesAndroidServiceState() {
        fun wire(state: Int, roaming: Boolean = false, searching: Boolean = false) =
            cellularRegistration(state, roaming, searching).wire
        assertEquals(4, wire(ServiceState.STATE_IN_SERVICE))
        assertEquals(5, wire(ServiceState.STATE_IN_SERVICE, roaming = true))
        assertEquals(6, wire(ServiceState.STATE_EMERGENCY_ONLY))
        assertEquals(2, wire(ServiceState.STATE_OUT_OF_SERVICE, searching = true))
        assertEquals(1, wire(ServiceState.STATE_OUT_OF_SERVICE))
        assertEquals(1, wire(ServiceState.STATE_POWER_OFF))
    }
}
