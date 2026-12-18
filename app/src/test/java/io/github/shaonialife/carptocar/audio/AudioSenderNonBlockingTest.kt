package io.github.shaonialife.carptocar.audio

import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.*
import java.nio.channels.spi.SelectorProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class AudioSenderNonBlockingTest {
    @Test fun zeroWriteDropsWithoutRetryAndNextPacketKeepsAdvancedRtpAndNonce() {
        val logs = mutableListOf<String>()
        val sender = AudioSender("127.0.0.1", 5000, ByteArray(32), { logs.add(it) })
        ScriptedChannel().use { channel ->
            val type = AudioSender::class.java
            fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
            field("socket").set(sender, channel)
            (field("running").get(sender) as AtomicBoolean).set(true)
            val send = type.getDeclaredMethod("sendPayload", ByteArray::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
            val pcm = ByteArray(AudioSender.PACKET_BYTES)
            assertEquals(true, send.invoke(sender, pcm, 0, pcm.size))
            assertEquals(1, channel.calls)
            assertEquals(0L, field("packetsSent").getLong(sender))
            assertEquals(0L, field("bytesSent").getLong(sender))
            assertEquals(true, send.invoke(sender, pcm, 0, pcm.size))
            assertEquals(2, channel.calls)
            assertArrayEquals(sender.sealPacket(pcm, 1, 352, 1, false), channel.packet)
            assertEquals(1L, field("packetsSent").getLong(sender))
            assertEquals(channel.packet!!.size.toLong(), field("bytesSent").getLong(sender))
            assertEquals(false, send.invoke(sender, pcm, 0, pcm.size))
            assertEquals(3, channel.calls) // IOException retains the existing failure result; no retry.
            assertEquals(1L, field("packetsSent").getLong(sender))
            sender.stop()
            val summary = logs.single { it.startsWith("AUDIO-DIAG:") }
            assertTrue(summary.contains("udpPackets=1"))
            assertTrue(summary.contains("udpZeroWrites=1"))
        }
    }

    @Test fun shortPausePreservesTailButFirstActualFillConsumesItOnlyOnce() {
        val logs = mutableListOf<String>()
        val sender = AudioSender("127.0.0.1", 5000, ByteArray(32), { logs.add(it) })
        val type = AudioSender::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        val process = type.getDeclaredMethod("processPcm", AudioIngressQueue.Block::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val fill = type.getDeclaredMethod("dispatchSilenceLocked", ByteArray::class.java).apply { isAccessible = true }
        val window = field("continuity").get(sender) as AudioContinuityWindow
        val silence = ByteArray(AudioSender.PACKET_BYTES)
        fun input(pcm: ByteArray, ageNs: Long = 0L, speech: Boolean = false) {
            val block = AudioIngressQueue.Block(pcm, 48_000, 2, System.nanoTime() - ageNs,
                pcm.size * 1_000_000_000L / 192_000, speech)
            process.invoke(sender, block, false)
        }

        ScriptedChannel(alwaysWritable = true).use { channel ->
            field("socket").set(sender, channel)
            (field("running").get(sender) as AtomicBoolean).set(true)
            input(ByteArray(4096) { 1 })
            sender.beginIdleFill()
            sender.endIdleFill()
            val b = ByteArray(128) { 2 }
            input(b)
            assertArrayEquals(sender.sealPacket(ByteArray(1280) { 1 } + b, 2, 704, 2), channel.packet)
            input(ByteArray(1280) { 3 })
            fill.invoke(sender, silence)
            assertArrayEquals(sender.sealPacket(ByteArray(1280) { 3 } + ByteArray(128), 3, 1056, 3), channel.packet)
            fill.invoke(sender, silence)
            assertArrayEquals(sender.sealPacket(silence, 4, 1408, 4), channel.packet)
            val first = window.summary(System.nanoTime())!!
            assertTrue(first.contains("silenceSubmissions=2"))
            assertTrue(first.contains("pcmSilenceStarts=1 pcmTailStarts=1 pcmTailBytes=1280 pcmTailMaxBytes=1280"))
            assertTrue(first.contains("pcmTailPaddedBytes=1280 pcmTailDiscardedBytes=0"))

            // Same fill run in the next window, followed by a tail too old to play.
            fill.invoke(sender, silence)
            input(ByteArray(1280) { 4 })
            field("tailAtNs").setLong(sender, System.nanoTime() - 300_000_000L)
            fill.invoke(sender, silence)
            assertArrayEquals(sender.sealPacket(silence, 6, 2112, 6), channel.packet)
            input(b)
            assertEquals(7, channel.calls)
            input(ByteArray(1280) { 2 })
            assertArrayEquals(sender.sealPacket(ByteArray(1408) { 2 }, 7, 2464, 7), channel.packet)

            // Stale after dequeue: skip before sealing, with a marker on the next real packet.
            input(ByteArray(2816) { 5 }, ageNs = 1_000_000_000L)
            assertEquals(8, channel.calls)
            val fresh = ByteArray(1408) { 6 }
            input(fresh)
            assertArrayEquals(sender.sealPacket(fresh, 8, 2816, 8, true), channel.packet)
            input(ByteArray(1280) { 7 })
            field("tailAtNs").setLong(sender, System.nanoTime() - 230_000_000L)
            input(fresh, speech = true) // The next input cannot extend an older media tail's lifetime.
            assertArrayEquals(sender.sealPacket(fresh, 9, 3168, 9, true), channel.packet)
            sender.stop()
            sender.stop()
            val summary = logs.single { it.startsWith("AUDIO-DIAG:") }
            assertTrue(summary.contains("silenceSubmissions=2"))
            assertTrue(summary.contains("pcmSilenceStarts=1 pcmTailStarts=1 pcmTailBytes=1280 pcmTailMaxBytes=1280"))
            assertTrue(summary.contains("pcmTailPaddedBytes=0 pcmTailDiscardedBytes=1280"))
            assertTrue(summary.contains("pcmExpiredBytes=4096 pcmYieldedBytes=0"))
            assertTrue(summary.contains("final=true"))
            assertEquals(10, channel.calls)
        }
    }

    @Test fun oversizedInFlightBlockYieldsOnceToActualQueuePressureBeforeSealing() {
        val logs = mutableListOf<String>()
        val sender = AudioSender("127.0.0.1", 5000, ByteArray(32), { logs.add(it) })
        val type = AudioSender::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        val process = type.getDeclaredMethod("processPcm", AudioIngressQueue.Block::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        // Dequeue before the clock advances, then evict one pending block while the worker is busy.
        var now = System.nanoTime() - 300_000_000L
        val latest = ByteArray(AudioSender.PACKET_BYTES) { 3 }
        val queue = AudioIngressQueue(consume = { block, gap ->
            if (block.data.size > latest.size) { entered.countDown(); release.await(3, TimeUnit.SECONDS) }
            process.invoke(sender, block, gap)
            if (gap) done.countDown()
        }, clock = { now }, maxBytes = latest.size)
        ScriptedChannel(alwaysWritable = true).use { channel ->
            field("socket").set(sender, channel)
            field("ingress").set(sender, queue)
            (field("running").get(sender) as AtomicBoolean).set(true)
            try {
                val large = ByteArray(256 * 1024) { 1 }
                assertTrue(queue.offer(large, large.size, 48_000, 2))
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                now = System.nanoTime()
                assertTrue(queue.offer(ByteArray(latest.size) { 2 }, latest.size, 48_000, 2))
                assertTrue(queue.offer(latest, latest.size, 48_000, 2))
                release.countDown()
                assertTrue(done.await(3, TimeUnit.SECONDS))
                assertEquals(1, channel.calls)
                assertArrayEquals(sender.sealPacket(latest, 0, 0, 0, true), channel.packet)
            } finally { release.countDown(); sender.stop() }
            val summary = logs.single { it.startsWith("AUDIO-DIAG:") }
            assertTrue(summary.contains("pcmExpiredBytes=0 pcmYieldedBytes=262144"))
        }
    }

    private class ScriptedChannel(private val alwaysWritable: Boolean = false) : DatagramChannel(SelectorProvider.provider()) {
        var calls = 0
        var packet: ByteArray? = null
        override fun write(src: ByteBuffer): Int {
            calls++
            if (!alwaysWritable && calls == 1) return 0
            if (!alwaysWritable && calls > 2) throw IOException("test write failure")
            return src.remaining().also { count -> packet = ByteArray(count).also(src::get) }
        }
        override fun implCloseSelectableChannel() {}
        override fun implConfigureBlocking(block: Boolean) {}
        override fun bind(local: SocketAddress?): DatagramChannel = error("unused")
        override fun <T> setOption(name: SocketOption<T>, value: T): DatagramChannel = error("unused")
        override fun <T> getOption(name: SocketOption<T>): T = error("unused")
        override fun supportedOptions(): Set<SocketOption<*>> = emptySet()
        override fun socket(): DatagramSocket = error("unused")
        override fun isConnected() = true
        override fun connect(remote: SocketAddress): DatagramChannel = error("unused")
        override fun disconnect(): DatagramChannel = error("unused")
        override fun getRemoteAddress(): SocketAddress = error("unused")
        override fun getLocalAddress(): SocketAddress = error("unused")
        override fun receive(dst: ByteBuffer): SocketAddress = error("unused")
        override fun send(src: ByteBuffer, target: SocketAddress): Int = error("unused")
        override fun read(dst: ByteBuffer): Int = error("unused")
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = error("unused")
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = error("unused")
        override fun join(group: InetAddress, interf: NetworkInterface): MembershipKey = error("unused")
        override fun join(group: InetAddress, interf: NetworkInterface, source: InetAddress): MembershipKey = error("unused")
    }
}
