package io.github.shaonialife.carptocar.iap2

import java.io.ByteArrayOutputStream

/** P3873 libesoiap2 0x59690 解码 0x4158。字段由 0x4157 中的空参数选择。 */
internal data class CommunicationsUpdate(
    val cellular: Boolean? = null,
    val voiceCapable: Boolean? = null,
    val airplaneMode: Boolean? = null,
    val signalLevel: Int? = null,
    val registration: Registration = Registration.UNKNOWN,
    val operator: String? = null,
) {
    // P3873 BlTelephonyState.RegistrationState 的 carplayDsiRepr。
    enum class Registration(val wire: Int) {
        UNKNOWN(0), NOT_REGISTERED(1), SEARCHING(2), DENIED(3), HOME(4), ROAMING(5), EMERGENCY_ONLY(6),
    }

    fun encode(requested: Set<Int>): ByteArray {
        val body = ByteArrayOutputStream()
        fun number(id: Int, value: Int?) {
            if (value != null && id in requested) body.write(Iap2Csm.u8(id, value))
        }
        fun flag(id: Int, value: Boolean?) = number(id, value?.let { if (it) 1 else 0 })

        val state = registration
        if (cellular == true) {
            // P3873 将 0 解释为无服务，已注册时把 Android 的 0..4 映射到 1..5。
            val bars = when (state) {
                Registration.HOME, Registration.ROAMING -> signalLevel?.plus(1)
                Registration.UNKNOWN -> null
                else -> 0
            }
            number(0, bars)
            number(1, state.wire)
        }
        flag(2, airplaneMode)
        if (cellular == true && 4 in requested) {
            // 丢失服务时清掉上一次的网名，避免把搜索状态写成运营商名称。
            val name = when (state) {
                Registration.HOME, Registration.ROAMING -> operator
                Registration.UNKNOWN -> null
                else -> ""
            }
            if (name != null && '\u0000' !in name) body.write(Iap2Csm.string(4, name))
        }
        flag(5, cellular)
        flag(6, voiceCapable)
        flag(7, false) // FaceTime Audio
        flag(8, false) // FaceTime Video
        // 省略无法确认的 9..11。12..17 为拨号及多路通话能力，单路接听和挂断不依赖这些位。
        for (id in 12..17) flag(id, false)
        return body.toByteArray()
    }

    companion object {
        fun requested(body: ByteArray): Set<Int> =
            Iap2Csm.parseParams(body).filter { it.value.isEmpty() }.mapTo(mutableSetOf()) { it.id }
    }
}
