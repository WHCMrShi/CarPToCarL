package io.github.shaonialife.carptocar.iap2

import android.telephony.TelephonyManager
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.Direction
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.State
import io.github.shaonialife.carptocar.iap2.Q4LiveCalls.Action
import io.github.shaonialife.carptocar.media.CallNotice
import org.junit.Assert.*
import org.junit.Test

class Q4LiveCallsTest {
    private val source = Q4LiveCalls(setOf("dialer"))
    private val incoming = CallNotice("a", "dialer", true, "Example", "123", null)

    @Test
    fun standardDialerActionsFollowTheCurrentNotificationAndState() {
        val id = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single().uuid.toString()
        assertTrue(source.target(id, true)!!.canUseTelecom)
        source.notifications(listOf(incoming))
        assertTrue(source.target(id, false)!!.canUseTelecom)
        assertEquals(incoming, source.target(id, true)!!.notice)
        assertEquals(Action.DECLINE, source.target(id, false)!!.action)
        source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK)
        assertNull(source.target(id, true))
        assertNull(source.target(id, false)!!.notice)
        val ongoing = incoming.copy(key = "ongoing", incoming = false)
        source.notifications(listOf(ongoing))
        assertEquals(ongoing, source.target(id, false)!!.notice)
        assertEquals(Action.HANG_UP, source.target(id, false)!!.action)
        source.phoneState(TelephonyManager.CALL_STATE_IDLE)
        assertNull(source.target(id, false))
    }

    @Test
    fun voiceAppControlsStayWithTheSelectedCallEvenWhenMobileIsRinging() {
        val voip = incoming.copy(packageName = "voip", key = "other")
        val id = source.notifications(listOf(voip, incoming)).single().uuid.toString()
        source.phoneState(TelephonyManager.CALL_STATE_RINGING)
        val answer = source.target(id, true)!!
        assertEquals(voip, answer.notice)
        assertFalse(answer.canUseTelecom)
        source.notifications(listOf(voip.copy(incoming = false), incoming))
        assertEquals(Action.HANG_UP, source.target(id, false)!!.action)
        source.notifications(listOf(incoming))
        assertNull(source.target(id, false))
    }

    @Test
    fun reconnectDuringCallWaitingDoesNotEndTheOngoingCall() {
        val ongoing = incoming.copy(key = "ongoing", incoming = false)
        source.notifications(listOf(ongoing))
        val id = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single().uuid.toString()
        val reject = source.target(id, false)!!
        assertNull(reject.notice)
        assertFalse(reject.canUseTelecom)
        source.notifications(listOf(ongoing, incoming))
        assertEquals(incoming, source.target(id, false)!!.notice)
        assertFalse(source.target(id, false)!!.canUseTelecom)
    }

    @Test
    fun waitingCallNeverUsesForegroundHangupToReject() {
        val first = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single()
        source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK)
        val second = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single()
        assertNotEquals(first.uuid, second.uuid)
        assertNull(source.target(first.uuid.toString(), false))
        assertFalse(source.target(second.uuid.toString(), false)!!.canUseTelecom)
        source.notifications(listOf(incoming, incoming.copy(key = "ongoing", incoming = false)))
        assertEquals(incoming, source.target(second.uuid.toString(), false)!!.notice)
        source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK)
        assertNull(source.target(second.uuid.toString(), false))
    }

    @Test
    fun incomingThenAnsweredKeepsIdAndDoesNotEndOnNotificationReplacement() {
        val first = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single()
        assertEquals(Direction.INCOMING, first.direction)
        assertNull(first.name)
        val named = source.notifications(listOf(incoming)).single()
        assertEquals(first.uuid, named.uuid)
        assertEquals("Example", named.name)
        source.notifications(emptyList())
        assertEquals(State.ACTIVE, source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single().state)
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
        val initial = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        assertEquals(State.ACTIVE, initial.state)
        assertNull(initial.direction)
        assertNull(initial.startedAtUnixSeconds)
        val call = source.notifications(listOf(incoming.copy(incoming = false))).single()
        assertEquals(initial.uuid, call.uuid)
        assertEquals(State.ACTIVE, call.state)
        assertNull(call.direction)
        assertNull(call.startedAtUnixSeconds)
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_IDLE).isEmpty())
        assertTrue(source.notifications(emptyList()).isEmpty())
    }

    @Test
    fun lateIncomingNoticeCannotDowngradeOffhookOrReviveEndedMobileCall() {
        val active = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        assertEquals(State.ACTIVE, active.state)
        assertEquals(active, source.notifications(listOf(incoming)).single())
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_IDLE).isEmpty())
        assertTrue(source.notifications(listOf(incoming.copy(incoming = false))).isEmpty())
    }

    @Test
    fun offhookWithoutNoticeUsesOneHangupTargetUntilIdle() {
        source.phoneState(TelephonyManager.CALL_STATE_IDLE)
        val mobile = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        val id = mobile.uuid.toString()
        assertEquals(mobile, source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single())
        assertEquals(mobile, source.notifications(emptyList()).single())
        assertNull(source.target(id, true))
        val end = source.target(id, false)!!
        assertEquals(Action.HANG_UP, end.action)
        assertTrue(end.canUseTelecom)
        source.notifications(listOf(incoming.copy(packageName = "voip")))
        assertFalse(source.target(id, false)!!.canUseTelecom)
        source.notifications(emptyList())
        assertTrue(source.phoneState(TelephonyManager.CALL_STATE_IDLE).isEmpty())
        assertNotEquals(mobile.uuid, source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single().uuid)
        assertNull(source.target(id, false))
    }

    @Test
    fun returningFromWaitingWithoutNoticeDoesNotEnableGlobalHangupUntilIdle() {
        val active = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        val waiting = source.phoneState(TelephonyManager.CALL_STATE_RINGING).single()
        val resumed = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        assertNull(source.target(active.uuid.toString(), false))
        assertNull(source.target(waiting.uuid.toString(), false))
        assertFalse(source.target(resumed.uuid.toString(), false)!!.canUseTelecom)
        source.phoneState(TelephonyManager.CALL_STATE_IDLE)
        val next = source.phoneState(TelephonyManager.CALL_STATE_OFFHOOK).single()
        assertTrue(source.target(next.uuid.toString(), false)!!.canUseTelecom)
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
