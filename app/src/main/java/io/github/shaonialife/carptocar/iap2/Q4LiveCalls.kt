package io.github.shaonialife.carptocar.iap2

import android.telephony.TelephonyManager
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.Direction
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate.State
import io.github.shaonialife.carptocar.media.CallNotice
import java.util.UUID

/** 一个默认蜂窝订阅。系统拨号器通知和电话回调描述同一通电话，不能各报一次。 */
internal class Q4LiveCalls(private val dialers: Set<String>) {
    private var mobileState: Int? = null
    private var sawCallWaiting = false
    private var mobile: Q4CallUpdate? = null
    private var notices = emptyList<CallNotice>()
    private var otherCalls = emptyMap<String, Q4CallUpdate>()

    fun phoneState(state: Int): List<Q4CallUpdate> {
        if (state != mobileState) {
            // OFFHOOK → RINGING 是插入的等待来电，不能复用正在通话一方的 UUID。
            // 等待来电结束后 OFFHOOK 仍可能包含多路通话，直到空闲前禁用全局挂断。
            if (state == TelephonyManager.CALL_STATE_IDLE) sawCallWaiting = false
            if (mobileState == TelephonyManager.CALL_STATE_OFFHOOK && state == TelephonyManager.CALL_STATE_RINGING) {
                sawCallWaiting = true
            }
            if (sawCallWaiting) mobile = null
        }
        mobileState = state
        return current()
    }

    enum class Action { ANSWER, DECLINE, HANG_UP }
    data class Target(val action: Action, val notice: CallNotice?, val canUseTelecom: Boolean)

    /** 与电话和通知回调在同一线程查找当前通话，动作不依赖通知文字、按钮顺序或拨号器品牌。 */
    fun target(callId: String, answer: Boolean): Target? {
        val other = otherCalls.entries.firstOrNull { it.value.uuid.toString() == callId }
        val call = other?.value ?: mobile?.takeIf { it.uuid.toString() == callId } ?: return null
        val ringing = call.state == State.RINGING
        val action = when {
            answer && !ringing -> return null
            answer -> Action.ANSWER
            ringing -> Action.DECLINE
            else -> Action.HANG_UP
        }
        val notice = if (other != null) {
            notices.first { it.key == other.key }
        } else {
            notices.singleOrNull { it.packageName in dialers && it.incoming == ringing }
        }
        // TelecomManager.endCall() 在多路并存时优先结束前台通话，不能用于拒接等待来电。
        val singleMobile = call.telephony && !sawCallWaiting && (notices.isEmpty() || (notices.size == 1 && notice != null))
        return Target(action, notice, singleMobile)
    }

    fun notifications(value: List<CallNotice>): List<Q4CallUpdate> {
        notices = value
        otherCalls = value.filterNot { it.packageName in dialers }.associate { notice ->
            notice.key to fromNotice(notice, otherCalls[notice.key])
        }
        return current()
    }

    private fun current(): List<Q4CallUpdate> {
        val previous = mobile
        val notice = notices.singleOrNull { it.packageName in dialers }
        mobile = when (mobileState) {
            TelephonyManager.CALL_STATE_IDLE -> null
            TelephonyManager.CALL_STATE_RINGING -> {
                val call = previous ?: Q4CallUpdate(UUID.randomUUID(), State.RINGING, telephony = true)
                val caller = notice?.takeIf { it.incoming }
                call.copy(state = State.RINGING, direction = Direction.INCOMING,
                    name = caller?.name ?: call.name, number = caller?.number ?: call.number)
            }
            // OFFHOOK 同时包含拨号、接通和保持，不能单凭它上报 ACTIVE 或去电方向。
            TelephonyManager.CALL_STATE_OFFHOOK -> when {
                notice != null && !notice.incoming -> fromNotice(notice, previous).copy(telephony = true)
                previous?.state == State.RINGING -> previous.copy(state = State.CONNECTING)
                else -> previous ?: Q4CallUpdate(UUID.randomUUID(), State.CONNECTING, telephony = true)
            }
            else -> null // 等待电话回调的首个快照
        }
        return listOfNotNull(mobile) + otherCalls.values
    }

    private fun fromNotice(notice: CallNotice, previous: Q4CallUpdate?) = Q4CallUpdate(
        uuid = previous?.uuid ?: UUID.randomUUID(),
        state = if (notice.incoming) State.RINGING else State.ACTIVE,
        direction = if (notice.incoming) Direction.INCOMING else previous?.direction,
        name = notice.name ?: previous?.name,
        number = notice.number ?: previous?.number,
        startedAtUnixSeconds = notice.startedAtUnixSeconds ?: previous?.startedAtUnixSeconds,
    )
}
