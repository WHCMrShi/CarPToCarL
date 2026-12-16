package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.iap2.Iap2SenderSession.CarPlayEndpoint
import io.github.shaonialife.carptocar.net.AirPlayPortSource
import java.io.IOException
import java.net.SocketException

internal enum class PairingRecovery {
    ABSENT, NETWORK_ONLY, PRESENT;

    companion object {
        /** 首连保留主动探测。投屏后的自动恢复只认当前目标的在场证据。 */
        fun assess(established: Boolean, due: Boolean, bluetooth: Boolean, invite: Boolean, wifi: Boolean): PairingRecovery? = when {
            due && !bluetooth -> ABSENT
            !established -> null
            bluetooth || invite -> PRESENT
            wifi -> NETWORK_ONLY
            else -> ABSENT
        }
    }
}

/** 仅本轮配对有效。每次实际拨号后，所有候选明确拒绝才累计退避。 */
internal class GatewayRetry {
    enum class Action { DIAL, WAIT, STOP }

    private var last: CarPlayEndpoint? = null
    private var streak = 0
    private var nextAt = 0L

    fun next(now: Long, endpoint: CarPlayEndpoint, recovery: PairingRecovery?): Action = when {
        recovery == PairingRecovery.ABSENT -> Action.STOP
        recovery == PairingRecovery.NETWORK_ONLY && last == endpoint && now < nextAt -> Action.WAIT
        else -> Action.DIAL
    }

    fun afterAttempt(now: Long, refused: CarPlayEndpoint?, recovery: PairingRecovery?) {
        if (recovery != PairingRecovery.NETWORK_ONLY || refused?.airPlayPortSource != AirPlayPortSource.FALLBACK) {
            last = null
            streak = 0
            return
        }
        streak = if (last == refused) streak + 1 else 1
        last = refused
        nextAt = now + when (streak) {
            1, 2 -> 2_000L
            3 -> 4_000L
            else -> 8_000L
        }
    }

    companion object {
        fun isRefusal(error: IOException): Boolean = error is SocketException &&
            (error.message.orEmpty().contains("ECONNREFUSED") || error.message.orEmpty().contains("Connection refused", true))
    }
}
