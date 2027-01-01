package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VideoSessionEndTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 30, 0, 0, 0, 1, 0x68, 1, 0, 0, 0, 1, 0x65, 1)
    private val bareIdr = byteArrayOf(0, 0, 0, 1, 0x65, 1)

    private fun sender(output: OutputStream, ended: (VideoSender) -> Unit): VideoSender {
        val sender = VideoSender("127.0.0.1", 5000, StreamFrameCipher.ChaCha(ByteArray(32)),
            1412, 654, log = {}, onEnded = ended, uptimeMillis = { 1_000L })
        val port = object : Socket() {
            override fun getOutputStream(): OutputStream = output
            override fun close() {
                super.close()
                output.close()
            }
        }
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(sender, port)
        assertTrue(sender.startPassthrough())
        return sender
    }

    @Test fun backpressureLongerThanFourSecondsCanResumeOnTheSameStream() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val result = AtomicReference<Boolean>()
        val ended = CopyOnWriteArrayList<VideoSender>()
        val sender = sender(object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                if (len >= 128 && bytes[off + 4].toInt() == 0) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                super.write(bytes, off, len)
            }
            override fun close() { closed.countDown() }
        }) { ended += it }
        val writer = Thread { result.set(sender.submitSourceH264(idr, true)) }
        try {
            writer.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            // The former watchdog used System.nanoTime(), independent of the injected media clock.
            assertFalse(closed.await(4_500, TimeUnit.MILLISECONDS))
            release.countDown()
            writer.join(2_000)
            assertEquals(true, result.get())
            assertTrue(sender.submitSourceH264(idr, true))
            assertEquals(2L, sender.framesSentTotal)
            assertTrue(sender.isRunning)
            assertTrue(ended.isEmpty())
        } finally {
            release.countDown()
            sender.stop()
            writer.join(2_000)
        }
    }

    @Test fun explicitStopUnblocksTheWriterWithoutReportingATransportFailure() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicReference<Boolean>()
        val ended = CopyOnWriteArrayList<VideoSender>()
        val sender = sender(object : OutputStream() {
            override fun write(value: Int) {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) error("socket close did not release the write")
                throw IOException("write interrupted by close")
            }
            override fun close() { release.countDown() }
        }) { ended += it }
        val writer = Thread { result.set(sender.submitSourceH264(idr, true)) }
        try {
            writer.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            sender.stop()
            assertEquals(0L, release.count)
            writer.join(2_000)
            assertFalse(writer.isAlive)
            assertEquals(false, result.get())
            assertTrue(ended.isEmpty())
        } finally {
            release.countDown()
            sender.stop()
            writer.join(2_000)
        }
    }

    @Test fun failureFromOldSenderCarriesOnlyItsOwner() {
        val ended = CopyOnWriteArrayList<VideoSender>()
        val broken = object : OutputStream() { override fun write(value: Int) = throw IOException("peer closed") }
        val old = sender(broken) { ended += it }
        val current = sender(ByteArrayOutputStream()) { ended += it }
        try {
            assertFalse(old.submitSourceH264(idr, true))
            assertFalse(old.submitSourceH264(idr, true))
            assertEquals(listOf(old), ended.toList())
            assertTrue(current.submitSourceH264(idr, true))
            assertTrue(current.isRunning)
        } finally {
            old.stop()
            current.stop()
        }
        assertEquals(listOf(old), ended.toList())
    }

    @Test fun missingParametersAndSourceRestartKeepTheCurrentTransportAndCounter() {
        val ended = CopyOnWriteArrayList<VideoSender>()
        val wire = ByteArrayOutputStream()
        val sender = sender(wire) { ended += it }
        try {
            assertFalse(sender.submitSourceH264(bareIdr, true))
            assertEquals(0, wire.size())
            assertTrue(sender.submitSourceH264(idr, true))
            sender.onSourceRestart("source changed")
            assertTrue(sender.submitSourceH264(idr, true))
            val counter = VideoSender::class.java.getDeclaredField("frameCounter").apply { isAccessible = true }
            assertEquals(2L, counter.getLong(sender))
            assertTrue(sender.isRunning)
            assertTrue(ended.isEmpty())
        } finally { sender.stop() }
        assertTrue(ended.isEmpty())
    }
}
