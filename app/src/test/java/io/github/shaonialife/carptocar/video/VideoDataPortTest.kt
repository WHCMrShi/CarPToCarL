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
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class VideoDataPortTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 30, 0, 0, 0, 1, 0x68, 1, 0, 0, 0, 1, 0x65, 1)
    private val p = byteArrayOf(0, 0, 0, 1, 0x61, 1)
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val chacha = StreamFrameCipher.ChaCha(ByteArray(32))

    private class BrokenPort : Socket() {
        @Volatile var failOpcode = -1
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

    private fun verifyFailure(
        opcode: Int,
        afterFrame: Boolean = false,
        advanceClock: Boolean = false,
        cipher: StreamFrameCipher = chacha,
    ) {
        ServerSocket(0, 1, loopback).use { server ->
            val now = AtomicLong(1_000)
            val port = BrokenPort()
            val completion = Completion()
            val sender = VideoSender("127.0.0.1", server.localPort, cipher, 1412, 654,
                log = {}, onEnded = completion::ended, uptimeMillis = now::get, keepAliveWithStats = opcode != 2)
            VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(sender, port)
            try {
                assertTrue(sender.startPassthrough())
                if (afterFrame) assertTrue(sender.submitSourceH264(idr, true))
                port.failOpcode = opcode
                when {
                    advanceClock -> now.set(2_100)
                    afterFrame -> assertFalse(sender.submitSourceH264(p, false))
                    else -> assertFalse(sender.submitSourceH264(idr, true))
                }
                completion.assertEnded(sender)
                assertTrue(port.isClosed)
                val expectedCounter = (if (afterFrame) 1L else 0L) + (if (opcode == 0) 1L else 0L)
                val counter = VideoSender::class.java.getDeclaredField("frameCounter").apply { isAccessible = true }
                assertEquals(expectedCounter, counter.getLong(sender))
                assertNoNewDial(server, sender)
            } finally { sender.stop() }
        }
    }

    @Test fun configurationWriteFailureEndsBeforeConsumingAnyNonce() = verifyFailure(opcode = 1)

    @Test fun aesWriteFailureAlsoEndsTheStream() =
        verifyFailure(opcode = 0, cipher = StreamFrameCipher.AesCtr(ByteArray(16), ByteArray(16)))

    @Test fun partiallyWrittenFirstFrameEndsTheStream() = verifyFailure(opcode = 0)

    @Test fun writeFailureAfterSuccessfulVideoEndsTheStream() = verifyFailure(opcode = 0, afterFrame = true)

    @Test fun emptyHeartbeatFailureEndsTheStream() = verifyFailure(opcode = 2, afterFrame = true, advanceClock = true)

    @Test fun nonEmptyHeartbeatFailureEndsTheStream() = verifyFailure(opcode = 5, afterFrame = true, advanceClock = true)

    @Test fun idleReplayFailureAloneEndsTheStream() = verifyFailure(opcode = 0, afterFrame = true, advanceClock = true)

    @Test fun peerResetEndsTheSenderAndWorkersWithoutDialingTheStillListeningPort() {
        ServerSocket(0, 2, loopback).use { server ->
            server.soTimeout = 2_000
            val now = AtomicLong(1_000)
            val completion = Completion()
            val sender = VideoSender("127.0.0.1", server.localPort, chacha, 1412, 654,
                log = {}, onEnded = completion::ended, uptimeMillis = now::get, keepAliveWithStats = true)
            val previousThreads = Thread.getAllStackTraces().keys
            try {
                assertTrue(sender.openDataPort())
                val socketField = VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }
                val client = socketField.get(sender) as Socket
                server.accept().use { peer ->
                    peer.soTimeout = 2_000
                    assertTrue(sender.startPassthrough())
                    val workers = Thread.getAllStackTraces().keys.filter {
                        it !in previousThreads && it.name in setOf("video-passthrough-ka", "video-source-send")
                    }
                    assertEquals(2, workers.size)
                    val delivered = CountDownLatch(1)
                    assertTrue(sender.enqueueSourceH264(idr, 0) { delivered.countDown() })
                    assertTrue(delivered.await(2, TimeUnit.SECONDS))
                    val input = DataInputStream(peer.getInputStream())
                    for (opcode in intArrayOf(1, 0)) {
                        val header = ByteArray(128).also(input::readFully)
                        assertEquals(opcode, header[4].toInt())
                        val size = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
                        assertTrue(size in 1..1024)
                        input.readFully(ByteArray(size))
                    }
                    peer.setSoLinger(true, 0)
                    peer.close()
                    // A write started just before the local stack observes RST may complete once.
                    for (tick in 1..5) {
                        now.set(1_000L + tick * 1_100L)
                        if (completion.await(300)) break
                    }
                    completion.assertEnded(sender)
                    assertTrue(client.isClosed)
                    for (worker in workers) {
                        worker.join(2_000)
                        assertFalse("${worker.name} still active", worker.isAlive)
                    }
                    assertFalse(sender.enqueueSourceH264(idr, 0) { fail("retired sender cannot deliver frames") })
                    assertNoNewDial(server, sender)
                    completion.assertEnded(sender)
                }
            } finally { sender.stop() }
        }
    }

    private fun assertNoNewDial(server: ServerSocket, sender: VideoSender) {
        assertFalse(sender.openDataPort())
        assertFalse(sender.startPassthrough())
        server.soTimeout = 250
        try {
            server.accept().use { fail("retired sender dialed the old port") }
        } catch (_: SocketTimeoutException) {
            // The listener remains available, so any attempt to redial would be accepted.
        }
    }

    private class Completion {
        private val complete = CountDownLatch(1)
        private val owners = CopyOnWriteArrayList<VideoSender>()

        fun ended(sender: VideoSender) {
            owners += sender
            complete.countDown()
        }

        fun await(timeoutMs: Long) = complete.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun assertEnded(sender: VideoSender) {
            assertTrue(await(3_000))
            assertEquals(listOf(sender), owners.toList())
            assertFalse(sender.isRunning)
        }
    }
}
