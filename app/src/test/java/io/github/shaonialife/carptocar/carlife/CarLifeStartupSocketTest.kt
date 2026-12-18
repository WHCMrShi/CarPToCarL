package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeLaunchGate.Attempt
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class CarLifeStartupSocketTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun client() = CarLifeHuClient(log = {}, onVideoFrame = { _, _, _ -> })

    @Test fun eitherStartupOrderRevokesLaunchBeforeHandshakeAndCancellationClosesControl() {
        for (pending in listOf(null, Attempt.FIRST, Attempt.RETRY, Attempt.MANUAL)) {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 2_000
                var now = 0L
                val gate = CarLifeLaunchGate(nowMs = { now }) { true }
                if (pending != null) assertTrue(gate.shouldQueue(true, true))
                if (pending == Attempt.RETRY || pending == Attempt.MANUAL) {
                    assertEquals(Attempt.FIRST, gate.takeQueued(true))
                    repeat(7) { assertFalse(gate.shouldQueue(true, true)) }
                    assertTrue(gate.shouldQueue(true, true))
                }
                if (pending == Attempt.MANUAL) {
                    assertEquals(Attempt.RETRY, gate.takeQueued(true))
                    gate.recordResult(CarLifeLauncher.Result.SUBMITTED)
                    now = 1_500
                    assertFalse(gate.shouldQueue(true, true))
                    assertTrue(gate.requestManualLaunch())
                    assertTrue(gate.shouldQueue(true, true))
                }
                val hu = client()
                var peer: Socket? = null
                try {
                    // 在首个真实控制连接后立即取消，不拨其余通道，也不等待版本协商。
                    assertFalse(hu.start(
                        controlPort = server.localPort,
                        onControlConnected = {
                            gate.connected()
                            peer = server.accept()
                        },
                        keepStarting = { !hu.controlConnected },
                    ))
                    assertTrue(hu.controlConnected)
                    assertFalse(hu.controlRefused)
                    assertFalse(hu.isRunning)
                    assertNull(gate.takeQueued(foregroundUnlocked = true))
                    assertFalse(gate.shouldQueue(refused = true, foregroundUnlocked = true))
                    assertNull(gate.recoveryHint())
                    assertFalse(gate.requestManualLaunch())
                    val accepted = requireNotNull(peer)
                    accepted.soTimeout = 2_000
                    assertEquals(-1, accepted.getInputStream().read())
                } finally {
                    peer?.close()
                    hu.stop()
                }
            }
        }
    }

    @Test fun timeoutAndOtherConnectFailuresDoNotCountTowardsRetry() {
        assertFalse(CarLifeHuClient.isConnectionRefused(SocketTimeoutException("connect timed out")))
        assertFalse(CarLifeHuClient.isConnectionRefused(ConnectException("Network unreachable")))
        assertTrue(CarLifeHuClient.isConnectionRefused(ConnectException("connect failed: ECONNREFUSED")))
    }

    @Test fun onlyAnActualRefusalCountsTowardsRetry() {
        // 绑定但不监听，避免关闭临时 ServerSocket 后端口被其他测试抢占。
        Socket().use { reserved ->
            reserved.bind(InetSocketAddress(loopback, 0))
            for (cancelled in listOf(true, false)) {
                val hu = client()
                try {
                    assertFalse(hu.start(
                        quietWhenUnavailable = true,
                        controlPort = reserved.localPort,
                        onControlConnected = { fail("unexpected control connection") },
                        keepStarting = { !cancelled },
                    ))
                    assertFalse(hu.controlConnected)
                    assertEquals(!cancelled, hu.controlRefused)
                    assertFalse(hu.isRunning)
                } finally {
                    hu.stop()
                }
            }
        }
    }
}
