package io.github.shaonialife.carptocar.iap2

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** P3873 当前通话。一次通话从首次上报到 DISCONNECTED 必须用同一个 [uuid]。 */
internal data class Q4CallUpdate(
    val uuid: UUID,
    val state: State,
    val direction: Direction? = null,
    val number: String? = null,
    val name: String? = null,
    val startedAtUnixSeconds: Long? = null,
    val telephony: Boolean = false,
) {
    // dio_manager 的 0x3581c0 状态映射，枚举名称见 0x17c700 和 0x17c7a0。
    enum class State(val wire: Int) {
        DISCONNECTED(0),
        SENDING(1),
        RINGING(2),
        CONNECTING(3),
        ACTIVE(4),
        HELD(5),
        DISCONNECTING(6),
    }

    enum class Direction(val wire: Int) {
        INCOMING(1),
        OUTGOING(2),
    }

    override fun toString(): String = "Q4CallUpdate(state=$state, direction=$direction)"

    class Request private constructor(private val fields: Set<Int>) {
        companion object {
            // libesoiap2.so 0x55f50 用空 TLV 点名 0x4155 的字段，0x58cf0 按同一标签读取。
            fun parse(body: ByteArray): Request =
                Request(Iap2Csm.parseParams(body).filter { it.value.isEmpty() }.map { it.id }.toSet())
        }

        /** 仅返回 0x4155 正文。初始空闲没有可更新的通话，挂断则显式发送 DISCONNECTED。 */
        fun encode(currentCall: Q4CallUpdate?): ByteArray? {
            // P3873 订阅 2 和 4。0x1f47fc 优先用 UUID 作键，单发状态会落入 Invalid uuid。
            if (currentCall == null || 2 !in fields || 4 !in fields) return null
            val body = ByteArrayOutputStream()
            fun text(id: Int, value: String?) {
                if (id in fields && !value.isNullOrBlank() && '\u0000' !in value) {
                    body.write(Iap2Csm.string(id, value))
                }
            }

            text(0, currentCall.number)
            // P3873 未知通话的显示占位只在编码时补，不能盖住号码或污染后续身份更新。
            val anonymous = currentCall.name.isNullOrBlank() && currentCall.number.isNullOrBlank()
            text(1, if (anonymous && currentCall.state != State.DISCONNECTED) "CarPlay" else currentCall.name)
            body.write(Iap2Csm.u8(2, currentCall.state.wire))
            if (3 in fields && currentCall.direction != null) body.write(Iap2Csm.u8(3, currentCall.direction.wire))
            body.write(Iap2Csm.string(4, currentCall.uuid.toString()))
            if (8 in fields && currentCall.telephony) body.write(Iap2Csm.u8(8, 1))
            // 无会议分组来源，省略 9 和 10。0x1f2698 只在 ACTIVE/HELD 时用接通时间启动计时器。
            val start = currentCall.startedAtUnixSeconds
            val connected = currentCall.state == State.ACTIVE || currentCall.state == State.HELD
            if (12 in fields && connected && start != null && start > 0) {
                body.write(Iap2Csm.param(12, ByteBuffer.allocate(Long.SIZE_BYTES).putLong(start).array()))
            }
            return body.toByteArray()
        }
    }
}
