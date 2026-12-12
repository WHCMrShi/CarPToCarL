package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VideoDataPortTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 30, 0, 0, 0, 1, 0x68, 1, 0, 0, 0, 1, 0x65, 1)
    private val p = byteArrayOf(0, 0, 0, 1, 0x61, 1)
    private val loopback = InetAddress.getByName("127.0.0.1")

    /** Fail a selected write halfway through a frame. A listening replacement port would accept a retry. */
    private class BrokenPort(@Volatile var failOpcode: Int) : Socket() {
        private val wire = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                if (len >= 128 && bytes[off + 4].toInt() == failOpcode) {
                    super.write(bytes, off, len / 2)
                    throw IOException("interrupted video write")
                }
                super.write(bytes, off, len)
            }
        }
        override fun getOutputStream(): java.io.OutputStream = wire
    }

    private fun sender(
        server: ServerSocket,
        port: BrokenPort,
        cipher: StreamFrameCipher,
        now: AtomicLong,
        log: (String) -> Unit,
        ended: (VideoSender) -> Unit,
    ): VideoSender {
        val sender = VideoSender(
            "127.0.0.1", server.localPort, cipher, 1412, 654,
            log = log, onEnded = ended, uptimeMillis = now::get,
        )
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(sender, port)
        assertTrue(sender.startPassthrough())
        return sender
    }

    private fun verifyReconnect(
        opcode: Int,
        afterFrame: Boolean = false,
        cipher: StreamFrameCipher = StreamFrameCipher.ChaCha(ByteArray(32)),
    ) {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2_000
            val now = AtomicLong(1_000)
            val port = BrokenPort(-1)
            val ready = CountDownLatch(1)
            val endCount = AtomicInteger()
            val sender = sender(server, port, cipher, now, {
                // accept() can return before the heartbeat thread publishes the replacement socket.
                if (it.startsWith("VIDEO: 视频通道已重连")) ready.countDown()
            }) { endCount.incrementAndGet() }
            try {
                if (afterFrame) assertTrue(sender.submitSourceH264(idr, true))
                port.failOpcode = opcode
                when {
                    opcode == 2 -> now.set(2_100)
                    afterFrame -> assertFalse(sender.submitSourceH264(p, false))
                    else -> assertFalse(sender.submitSourceH264(idr, true))
                }
                assertTrue(ready.await(3, TimeUnit.SECONDS))
                assertTrue(port.isClosed)
                server.accept().use { peer ->
                    peer.soTimeout = 2_000
                    assertFalse(sender.submitSourceH264(p, false))
                    assertTrue(sender.submitSourceH264(idr, true))
                    assertTrue(sender.submitSourceH264(p, false))
                    val input = DataInputStream(peer.getInputStream())
                    val header = ByteArray(128)
                    for (expected in intArrayOf(1, 0, 0)) {
                        input.readFully(header)
                        assertEquals(expected, header[4].toInt())
                        val size = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
                        assertTrue(size in 1..1024)
                        input.readFully(ByteArray(size))
                    }
                }
                assertTrue(sender.isRunning)
                assertEquals(0, endCount.get())
            } finally { sender.stop() }
        }
    }

    @Test fun failureBeforeEncryptionStillAllowsLocalReconnect() = verifyReconnect(opcode = 1)

    @Test fun aesKeepsExistingReconnectPolicy() =
        verifyReconnect(opcode = 0, cipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)))

    @Test fun partiallyWrittenFirstFrameRecoversLocally() = verifyReconnect(opcode = 0)

    @Test fun frameFailureAfterSuccessfulVideoRecoversLocally() = verifyReconnect(opcode = 0, afterFrame = true)

    @Test fun heartbeatFailureAfterSuccessfulVideoRecoversLocally() = verifyReconnect(opcode = 2, afterFrame = true)

    @Test fun idleReplayFailureAloneDoesNotEndTheSession() {
        ServerSocket(0, 1, loopback).use { server ->
            val now = AtomicLong(1_000)
            val port = BrokenPort(-1)
            val failed = CountDownLatch(1)
            val endCount = AtomicInteger()
            val sender = sender(server, port, StreamFrameCipher.ChaCha(ByteArray(32)), now, {
                if (it.startsWith("VIDEO: 空闲保活重发失败")) failed.countDown()
            }) { endCount.incrementAndGet() }
            try {
                assertTrue(sender.submitSourceH264(idr, true))
                port.failOpcode = 0
                now.set(2_100)
                assertTrue(failed.await(3, TimeUnit.SECONDS))
                port.failOpcode = -1
                assertTrue(sender.submitSourceH264(idr, true))
                assertFalse(port.isClosed)
                assertEquals(0, endCount.get())
            } finally { sender.stop() }
        }
    }
}
