package io.github.shaonialife.carptocar.audio

import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.*
import java.nio.channels.spi.SelectorProvider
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

    @Test fun pcmTailIsObservedOncePerFillRunWithoutChangingTheSilenceOrTheResumedPacket() {
        val logs = mutableListOf<String>()
        val sender = AudioSender("127.0.0.1", 5000, ByteArray(32), { logs.add(it) })
        val type = AudioSender::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        val process = type.getDeclaredMethod("processPcmLocked", ByteArray::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val fill = type.getDeclaredMethod("dispatchSilenceLocked", ByteArray::class.java).apply { isAccessible = true }
        val window = field("continuity").get(sender) as AudioContinuityWindow
        val silence = ByteArray(AudioSender.PACKET_BYTES)
        fun input(pcm: ByteArray) = process.invoke(sender, pcm, pcm.size, 48_000, 2, false)

        ScriptedChannel(alwaysWritable = true).use { channel ->
            field("socket").set(sender, channel)
            (field("running").get(sender) as AtomicBoolean).set(true)
            input(ByteArray(4096) { 1 })
            sender.beginIdleFill()
            sender.endIdleFill()
            fill.invoke(sender, silence)
            assertArrayEquals(sender.sealPacket(silence, 2, 704, 2), channel.packet)
            fill.invoke(sender, silence)
            val first = window.summary(System.nanoTime())!!
            assertTrue(first.contains("silenceSubmissions=2"))
            assertTrue(first.contains("pcmSilenceStarts=1 pcmTailStarts=1 pcmTailBytes=1280 pcmTailMaxBytes=1280"))

            // Same fill run in the next log window. The old tail remains queued until real input.
            fill.invoke(sender, silence)
            val b = ByteArray(128) { 2 }
            input(b)
            assertArrayEquals(sender.sealPacket(ByteArray(1280) { 1 } + b, 5, 1760, 5), channel.packet)
            fill.invoke(sender, silence) // Exactly aligned
            input(ByteArray(3))
            fill.invoke(sender, silence)
            input(ByteArray(4))
            fill.invoke(sender, silence)
            sender.stop()
            sender.stop()
            val summary = logs.single { it.startsWith("AUDIO-DIAG:") }
            assertTrue(summary.contains("silenceSubmissions=4"))
            assertTrue(summary.contains("pcmSilenceStarts=3 pcmTailStarts=2 pcmTailBytes=10 pcmTailMaxBytes=7"))
            assertTrue(summary.contains("final=true"))
            assertEquals(9, channel.calls)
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
