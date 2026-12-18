package io.github.shaonialife.carptocar

import io.github.shaonialife.carptocar.carlife.CarLifeHijack.RecoveryHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionTextTest {
    @Test fun onlyAnUndeliveredLiveScreenCanOfferCarLifeRecovery() {
        for (hint in RecoveryHint.entries) {
            val active = ConnectionText.resolve(true, false, false, null, hint)
            assertEquals(R.string.connection_status_connected, active.title)
            assertEquals(hint, active.recovery)
            assertNull(ConnectionText.resolve(false, false, false, null, hint).recovery)
            assertNull(ConnectionText.resolve(false, false, true, null, hint).recovery)
            assertNull(ConnectionText.resolve(true, true, false, null, hint).recovery)
            val failure = ConnectionText.resolve(true, false, false, ConnectionText.AUDIO_FAILED, hint)
            assertEquals(ConnectionText.AUDIO_FAILED, failure.detail)
            assertNull(failure.recovery)
        }
    }

    @Test fun manualWirelessAndRetryUseDifferentGuidance() {
        fun message(hint: RecoveryHint) = ConnectionText.resolve(true, false, true, null, hint).detail
        assertEquals("请在手机车联中选择原无线车辆", message(RecoveryHint.AUTO_OPEN_OFF))
        assertEquals("请解锁手机并返回应用继续连接", message(RecoveryHint.RETURN_TO_APP))
        assertEquals("手机车联未接入，可在应用内重试", message(RecoveryHint.RETRY_AVAILABLE))
    }

    @Test fun idleAndPreparingHaveDifferentDefaults() {
        assertEquals(ConnectionText(R.string.connection_status_idle, "等待车机靠近"), ConnectionText.resolve(false, false, false, null))
        assertEquals(ConnectionText(R.string.connection_status_connecting, "正在准备连接"), ConnectionText.resolve(false, false, true, null))
    }

    @Test fun waitingForCarAndExhaustedRetriesDoNotClaimProgress() {
        assertEquals(
            ConnectionText(R.string.connection_status_idle, "等待车机", "等待车机"),
            ConnectionText.resolve(false, false, true, ConnectionText.WAIT_CAR),
        )
        assertEquals(
            ConnectionText(R.string.connection_status_paused, "请取消后重连"),
            ConnectionText.resolve(false, false, true, ConnectionText.RETRY_STOPPED),
        )
    }

    @Test fun carPlayFirstWaitsForVideoEvenWithStaleRetryHint() {
        assertEquals(
            ConnectionText(R.string.connection_status_connected, "等待 CarLife 画面", "等待画面"),
            ConnectionText.resolve(true, false, true, "正在重试 CarPlay"),
        )
    }

    @Test fun deliveredVideoOnlyCountsWithRunningSender() {
        assertEquals(ConnectionText(R.string.connection_status_connected), ConnectionText.resolve(true, true, false, null))
        assertEquals(
            ConnectionText(R.string.connection_status_connecting, "正在恢复画面"),
            ConnectionText.resolve(false, true, true, "正在恢复画面…"),
        )
    }
}
