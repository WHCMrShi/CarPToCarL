package io.github.shaonialife.carptocar.iap2

import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.Direction
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.Request
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class Q4CallUpdateTest {
    private val id = UUID.fromString("01234567-89ab-4cde-8012-3456789abcde")

    // 按 P3873 0x4154 的九个字段合成订阅，测试不需要车测报文或真实号码。
    private val subscription = request(0, 1, 2, 3, 4, 8, 9, 10, 12)
    private val call = Q4CallUpdate(id, State.RINGING, Direction.INCOMING, "12345", "测试", telephony = true)

    private fun request(vararg ids: Int): Request =
        Request.parse(ids.fold(byteArrayOf()) { body, tag -> body + Iap2Csm.param(tag, byteArrayOf()) })

    private fun fields(update: Q4CallUpdate, request: Request = subscription): Map<Int, Iap2Csm.Param> =
        Iap2Csm.parseParams(checkNotNull(request.encode(update))).associateBy { it.id }

    @Test
    fun idleAndIncompleteSubscriptionsDoNotProduceStateOnlyReplies() {
        assertNull(subscription.encode(null))
        assertNull(request(0, 1, 2, 3).encode(call))
        assertNull(request(0, 1, 4).encode(call))
        assertNull(Request.parse(Iap2Csm.param(2, byteArrayOf()) + Iap2Csm.u8(4, 1)).encode(call))
    }

    @Test
    fun incomingPhoneCallUsesOnlyKnownFieldsAndNulTerminatedUtf8() {
        val params = fields(call)
        assertEquals(listOf(0, 1, 2, 3, 4, 8), params.keys.toList())
        assertArrayEquals("12345\u0000".encodeToByteArray(), params.getValue(0).value)
        assertArrayEquals("测试\u0000".encodeToByteArray(), params.getValue(1).value)
        assertArrayEquals(byteArrayOf(2), params.getValue(2).value)
        assertArrayEquals(byteArrayOf(1), params.getValue(3).value)
        assertEquals(id.toString(), params.getValue(4).asString())
        assertArrayEquals(byteArrayOf(1), params.getValue(8).value)
    }

    @Test
    fun anonymousCallUsesCarPlayUntilDisconnectAndKeepsTheSameKey() {
        val anonymous = Q4CallUpdate(id, State.ACTIVE)
        val active = fields(anonymous)
        val ended = fields(anonymous.copy(state = State.DISCONNECTED))
        assertEquals(listOf(1, 2, 4), active.keys.toList())
        assertArrayEquals("CarPlay\u0000".encodeToByteArray(), active.getValue(1).value)
        assertEquals(listOf(2, 4), ended.keys.toList())
        assertArrayEquals(byteArrayOf(4), active.getValue(2).value)
        assertArrayEquals(byteArrayOf(0), ended.getValue(2).value)
        assertEquals(id.toString(), active.getValue(4).asString())
        assertEquals(active.getValue(4), ended.getValue(4))
    }

    @Test
    fun placeholderRespectsSubscriptionAndYieldsToRealIdentity() {
        val unknown = Q4CallUpdate(id, State.ACTIVE, telephony = true)
        assertEquals(listOf(1, 2, 4, 8), fields(unknown).keys.toList())
        assertEquals("CarPlay", fields(unknown.copy(name = " ", number = "")).getValue(1).asString())
        assertEquals(listOf(2, 4), fields(unknown, request(2, 4)).keys.toList())
        val numbered = fields(unknown.copy(number = "12345"))
        assertFalse(1 in numbered)
        assertEquals("12345", numbered.getValue(0).asString())
        assertEquals("测试", fields(unknown.copy(name = "测试")).getValue(1).asString())
        assertNull(unknown.name)
    }

    @Test
    fun outgoingAndHeldCallsUseFirmwareCodesAndBigEndianEpochSecondsOnlyWhileConnected() {
        val outgoing = call.copy(direction = Direction.OUTGOING, startedAtUnixSeconds = 1_700_000_000L)
        val states = listOf(State.SENDING, State.CONNECTING, State.ACTIVE, State.HELD, State.DISCONNECTING)
        val codes = listOf(1, 3, 4, 5, 6)
        for ((state, code) in states.zip(codes)) {
            val params = fields(outgoing.copy(state = state))
            assertArrayEquals(byteArrayOf(code.toByte()), params.getValue(2).value)
            assertArrayEquals(byteArrayOf(2), params.getValue(3).value)
            if (state == State.ACTIVE || state == State.HELD) {
                assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0x65, 0x53, 0xf1.toByte(), 0), params.getValue(12).value)
            } else {
                assertFalse(12 in params)
            }
        }
    }

    @Test
    fun omittedFieldsAndUnusableStringsLeaveTheCallIdentifiable() {
        val active = call.copy(state = State.ACTIVE, startedAtUnixSeconds = 1_700_000_000L)
        assertEquals(listOf(2, 4), fields(active, request(2, 4)).keys.toList())
        val partial = active.copy(number = " ", name = "a\u0000b", telephony = false, startedAtUnixSeconds = 0)
        assertEquals(listOf(2, 3, 4), fields(partial).keys.toList())
    }

    @Test
    fun diagnosticStringOmitsNamesNumbersAndIdentifiers() {
        val description = call.toString()
        assertFalse(description.contains("测试"))
        assertFalse(description.contains("12345"))
        assertFalse(description.contains(id.toString()))
    }
}
