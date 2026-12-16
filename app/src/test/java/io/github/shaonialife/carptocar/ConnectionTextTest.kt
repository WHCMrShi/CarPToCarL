package io.github.shaonialife.carptocar

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionTextTest {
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
