package io.github.shaonialife.carptocar.iap2

import android.telephony.ServiceState
import io.github.shaonialife.carptocar.iap2.CommunicationsUpdate.Registration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CommunicationsUpdateTest {
    private val fields = (0..17).toSet() - 3

    @Test
    fun q4SubscriptionCarriesAvailableValuesAndBridgeCapabilities() {
        val snapshot = CommunicationsUpdate(
            cellular = true, voiceCapable = true, airplaneMode = false, signalBars = 3,
            registration = Registration.HOME, operator = "中国联通", microphoneMuted = true, inCall = false,
        )
        val params = Iap2Csm.parseParams(snapshot.encode(fields))
        assertEquals(fields.sorted() - 11, params.map { it.id })
        assertEquals("中国联通", params.single { it.id == 4 }.asString())
        assertEquals(
            listOf(3, 4, 0, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0),
            params.filter { it.id != 4 }.map { it.value.single().toInt() },
        )
    }

    @Test
    fun unknownRegistrationDoesNotHideOtherReadingsOrInventCallCounts() {
        val snapshot = CommunicationsUpdate(cellular = true, operator = "中国联通", signalBars = 4)
        val expected = Iap2Csm.u8(0, 4) + Iap2Csm.u8(1, 0) + Iap2Csm.string(4, "中国联通")
        for (inCall in listOf(null, true)) {
            assertArrayEquals(expected, snapshot.copy(inCall = inCall).encode(setOf(0, 1, 4, 10, 11)))
        }
        assertArrayEquals(Iap2Csm.u8(1, 0), CommunicationsUpdate(cellular = true).encode(setOf(0, 1, 4)))
        assertArrayEquals(byteArrayOf(), snapshot.copy(cellular = false).encode(setOf(0, 1, 4)))
        assertArrayEquals(Iap2Csm.u8(0, 0), snapshot.copy(airplaneMode = true).encode(setOf(0)))
    }

    @Test
    fun carrierLabelUsesConfirmedSimAndServiceState() {
        val status = CommunicationsUpdate(cellular = true)
        assertArrayEquals(Iap2Csm.string(4, "无SIM卡"), status.copy(simAbsent = true).encode(setOf(4)))
        assertArrayEquals(Iap2Csm.string(4, "无服务"), status.copy(registration = Registration.NOT_REGISTERED).encode(setOf(4)))
        assertArrayEquals(Iap2Csm.string(4, "正在搜索…"), status.copy(registration = Registration.SEARCHING).encode(setOf(4)))
    }

    @Test
    fun registrationUsesVoiceServiceAndRoamingOnThatLine() {
        fun status(state: Int?, roaming: Boolean = false, searching: Boolean = false, emergencyOnly: Boolean = false) =
            Registration.from(state, roaming, searching, emergencyOnly)
        assertEquals(Registration.HOME, status(ServiceState.STATE_IN_SERVICE))
        assertEquals(Registration.ROAMING, status(ServiceState.STATE_IN_SERVICE, roaming = true))
        assertEquals(Registration.SEARCHING, status(ServiceState.STATE_OUT_OF_SERVICE, searching = true))
        assertEquals(Registration.NOT_REGISTERED, status(ServiceState.STATE_OUT_OF_SERVICE))
        assertEquals(Registration.EMERGENCY_ONLY, status(ServiceState.STATE_OUT_OF_SERVICE, searching = true, emergencyOnly = true))
        assertEquals(Registration.EMERGENCY_ONLY, status(ServiceState.STATE_EMERGENCY_ONLY))
        assertEquals(Registration.NOT_REGISTERED, status(ServiceState.STATE_POWER_OFF))
        assertEquals(Registration.UNKNOWN, status(null))
    }
}
