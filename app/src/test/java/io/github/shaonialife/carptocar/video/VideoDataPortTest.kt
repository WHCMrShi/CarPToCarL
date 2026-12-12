package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VideoDataPortTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 30, 0, 0, 0, 1, 0x68, 1, 0, 0, 0, 1, 0x65, 1)
    private val loopback = InetAddress.getByName("127.0.0.1")

    /** Fail a selected write halfway through a frame. A listening replacement port would accept a retry. */
    private class BrokenPort(var failOpcode: Int) : Socket() {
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
        cipher: StreamFrameCipher = StreamFrameCipher.ChaCha(ByteArray(32)),
        now: AtomicLong = AtomicLong(1_000),
        ended: (VideoSender) -> Unit = {},
    ): VideoSender {
        val sender = VideoSender(
            "127.0.0.1", server.localPort, cipher, 1412, 654,
            log = {}, onEnded = ended, uptimeMillis = now::get,
        )
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(sender, port)
        assertTrue(sender.startPassthrough())
        return sender
    }

    @Test fun firstEncryptedFrameHalfWrittenEndsOnceEvenWithAListeningReplacementPort() {
        ServerSocket(0, 1, loopback).use { server ->
            val ended = mutableListOf<VideoSender>()
            val port = BrokenPort(0)
            val sender = sender(server, port, ended = { ended += it })
            try {
                assertFalse(sender.submitSourceH264(idr, true))
                assertEquals(0L, sender.framesSentTotal)
                assertTrue(port.isClosed)
                assertTrue(sender.endedForKeyChange)
                assertFalse(sender.isRunning)
                assertFalse(sender.startPassthrough())
                assertFalse(sender.submitSourceH264(idr, true))
                assertEquals(listOf(sender), ended)
            } finally { sender.stop() }
        }
    }

    @Test fun failureBeforeEncryptionStillAllowsLocalReconnect() {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2_000
            val sender = sender(server, BrokenPort(1))
            try {
                assertFalse(sender.submitSourceH264(idr, true))
                assertFalse(sender.endedForKeyChange)
                server.accept().use {
                    assertTrue(sender.submitSourceH264(idr, true))
                    assertEquals(1L, sender.framesSentTotal)
                }
            } finally { sender.stop() }
        }
    }

    @Test fun aesKeepsExistingReconnectPolicy() {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2_000
            val sender = sender(server, BrokenPort(0), StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)))
            try {
                assertFalse(sender.submitSourceH264(idr, true))
                assertFalse(sender.endedForKeyChange)
                server.accept().use { assertTrue(sender.submitSourceH264(idr, true)) }
            } finally { sender.stop() }
        }
    }

    @Test fun failedHeartbeatAndIdleIdrCannotReconnectAfterEncryptedVideo() {
        for (opcode in listOf(2, 0)) {
            ServerSocket(0, 1, loopback).use { server ->
                val endCount = AtomicInteger()
                val done = CountDownLatch(1)
                val now = AtomicLong(1_000)
                val port = BrokenPort(-1)
                val sender = sender(server, port, now = now) {
                    endCount.incrementAndGet()
                    done.countDown()
                }
                try {
                    assertTrue(sender.submitSourceH264(idr, true))
                    port.failOpcode = opcode
                    now.set(2_100)
                    assertTrue("opcode=$opcode", done.await(3, TimeUnit.SECONDS))
                    assertTrue(sender.endedForKeyChange)
                    assertFalse(sender.isRunning)
                    assertEquals(1, endCount.get())
                    assertEquals(1L, sender.framesSentTotal)
                } finally { sender.stop() }
            }
        }
    }
}
