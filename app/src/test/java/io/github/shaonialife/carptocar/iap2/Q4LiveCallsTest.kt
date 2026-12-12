package io.github.shaonialife.carptocar.iap2

import android.telephony.TelephonyManager
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.Direction
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.State
import io.github.shaonialife.carptocar.media.CallNotice
import org.junit.Assert.*
import org.junit.Test

class Q4LiveCallsTest {
    private val source = Q4LiveCalls(setOf("dialer"))
    private val incoming = CallNotice("a", "dialer", true, "Example", "123", null)

    @Test
    fun incomingThenAnsweredKeepsIdAndDoesNotEndOnNotificationReplacement() {
        val first = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single()
        assertEquals(Direction.INCOMING, first.direction)
        assertNull(first.name)
        val named = source.notifications(listOf(incoming)).single()
        assertEquals(first.uuid, named.uuid)
        assertEquals("Example", named.name)
        source.notifications(emptyList())
        assertEquals(State.CONNECTING, source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single().state)
        val live = source.notifications(listOf(incoming.copy(key = "b", incoming = false, startedAtUnixSeconds = 123))).single()
        assertEquals(first.uuid, live.uuid)
        assertEquals(State.ACTIVE, live.state)
        assertEquals(Direction.INCOMING, live.direction)
        assertEquals(123L, live.startedAtUnixSeconds)
        assertTrue(live.telephony)
        assertEquals(live, source.notifications(emptyList()).single())
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_IDLE).isEmpty())
        assertNotEquals(first.uuid, source.phoneState(TelephonyManager.CALL_STATE_RINGING).single().uuid)
    }

    @Test
    fun callAlreadyInProgressDoesNotInventAnOutgoingDirectionOrTime() {
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).isEmpty())
        val call = source.notifications(listOf(incoming.copy(incoming = false))).single()
        assertNull(call.direction)
        assertNull(call.startedAtUnixSeconds)
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_IDLE).isEmpty())
        assertTrue(source.notifications(emptyList()).isEmpty())
    }

    @Test
    fun notificationBeforeRadioAndIndependentVoipDoNotDoubleReport() {
        val voip = incoming.copy(packageName = "voip", key = "other")
        val other = source.notifications(listOf(voip, incoming)).single()
        assertFalse(other.telephony)
        val calls = source.phoneState(TelephonyManager.CALL_STATE_RINGING)
        assertEquals(2, calls.size)
        assertEquals("123", calls.single { it.telephony }.number)
        assertEquals(other, source.phoneState(TelephonyManager.CALL_STATE_IDLE).single())
        assertEquals(other.uuid, source.notifications(listOf(voip.copy(incoming = false))).single().uuid)
        assertTrue(source.notifications(emptyList()).isEmpty())
    }
}
