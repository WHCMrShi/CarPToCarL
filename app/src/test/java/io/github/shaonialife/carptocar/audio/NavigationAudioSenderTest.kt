package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.Q4HeadUnit
import io.github.shaonialife.carptocar.airplay.AirPlayClient
import io.github.shaonialife.carptocar.airplay.AirPlayCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NavigationAudioSenderTest {
    private class Prompts : AutoCloseable {
        private val host = "127.0.0.1"
        private val channel = DatagramChannel.open().apply { socket().bind(java.net.InetSocketAddress(host, 0)) }
        val receiver = channel.socket()
        val key = ByteArray(32) { it.toByte() }
        val commands = LinkedBlockingQueue<Boolean>()
        private val reports = LinkedBlockingQueue<String>()
        val sender = NavigationAudioSender(
            host, AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, key),
            { if ("9241 prompt=" in it) reports.add(it) },
            NavigationPromptDucking(Q4HeadUnit.PCM_PREBUFFER_MS) { commands.add(it) },
        )

        fun offer(pcm: ByteArray, size: Int = pcm.size) = sender.offer(pcm, size, 48_000, 1, 16, this, 1)
        fun report() = reports.poll(2, TimeUnit.SECONDS) ?: error("missing navigation report")

        fun assertNoPendingRtp() {
            channel.configureBlocking(false)
            try {
                assertNull(channel.receive(ByteBuffer.allocate(2048)))
            } finally { channel.configureBlocking(true) }
        }

        override fun close() {
            sender.close()
            channel.close()
        }
    }

    // Only the last sample is nonzero, including the quietest representable speech.
    private fun packet(sample: Int, order: ByteOrder = ByteOrder.LITTLE_ENDIAN) =
        ByteBuffer.allocate(704).order(order).putShort(702, sample.toShort()).array()

    @Test
    fun silentPromptAndLeadingZerosCannotDuckOrConsumeTheFirstMarkerButAnInternalPauseSurvives() {
        Prompts().use { p ->
            val quiet = packet(0)
            p.offer(quiet + quiet)
            p.sender.start()
            val report = p.report()
            assertTrue(report, "sent=0 " in report)
            assertTrue(report, "rtpQueuePeak=0 " in report && "skippedSilence=2 " in report)
            p.assertNoPendingRtp()
            assertNull(p.commands.poll())

            p.offer(quiet + packet(1) + quiet + packet(-1))
            val spoken = p.report()
            assertTrue(spoken, "sent=3 " in spoken)
            assertTrue(spoken, "signalWrites=2 " in spoken)
            assertRtpPackets(p.receiver, p.key, packet(1, ByteOrder.BIG_ENDIAN) + quiet + packet(-1, ByteOrder.BIG_ENDIAN))
            p.assertNoPendingRtp()
            assertEquals(true, p.commands.poll(2, TimeUnit.SECONDS))
            assertEquals(false, p.commands.poll(2, TimeUnit.SECONDS))
            assertNull(p.commands.poll())
        }
    }

    @Test
    fun silentPrefixLeavesRoomForAShortWordAndNeverConsumesTheMarker() {
        Prompts().use { p ->
            p.offer(packet(0) + byteArrayOf(1, 0))
            p.sender.start()
            val report = p.report()
            assertTrue(report, "sent=1 " in report && "skippedSilence=1 " in report)
            assertRtpPackets(p.receiver, p.key, byteArrayOf(0, 1) + ByteArray(702))
            p.assertNoPendingRtp()
        }
    }

    @Test
    fun zeroOnlyGenerationCannotInheritThePreviousPromptOrItsWriteCounts() {
        Prompts().use { p ->
            p.offer(packet(1))
            p.sender.offer(packet(0), 704, 48_000, 1, 16, p, 2)
            p.sender.start()
            val report = p.report()
            assertTrue(report, "sent=1 " in report && "skippedSilence=1 " in report)
            assertRtpPackets(p.receiver, p.key, packet(1, ByteOrder.BIG_ENDIAN))
            assertEquals(true, p.commands.poll(2, TimeUnit.SECONDS))
            assertEquals(false, p.commands.poll(2, TimeUnit.SECONDS))
            p.offer(packet(0))
            val next = p.report()
            assertTrue(next, "sent=0 " in next && "firstWriteUs=none" in next)
            p.assertNoPendingRtp()
            assertNull(p.commands.poll())
        }
    }

    @Test
    fun continuousZeroFillCannotKeepMusicDuckedOrEmitAnUnboundedTail() {
        Prompts().use { p ->
            val quiet = packet(0)
            p.offer(packet(1) + ByteArray(704 * 12))
            p.sender.start()
            assertEquals(true, p.commands.poll(2, TimeUnit.SECONDS))
            // Continue feeding digital silence until the sender restores music on its own.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var restored: Boolean? = null
            while (restored == null && System.nanoTime() < deadline) {
                p.offer(quiet)
                restored = p.commands.poll(10, TimeUnit.MILLISECONDS)
            }
            assertEquals(false, restored)
            assertFalse(p.sender.isClosed)
            val report = p.report()
            val count = Regex("\\bsent=(\\d+)").find(report)!!.groupValues[1].toInt()
            assertTrue(report, count in 1..9)
            assertRtpPackets(p.receiver, p.key, packet(1, ByteOrder.BIG_ENDIAN) + ByteArray((count - 1) * 704))
            p.assertNoPendingRtp()
            assertNull(p.commands.poll())
        }
    }

    @Test
    fun fullIngressEvictsOnlyTheSilentBlockAndOwnsTheValidPrefixOfEveryBuffer() {
        Prompts().use { p ->
            // The producer reuses the buffer. Its nonzero suffix is outside every valid block.
            val buffer = ByteArray(706).apply { this[704] = 1 }
            p.offer(buffer, 1)
            for (sample in listOf(0, 1, 2, 3, 4, 5, 6, 7)) {
                buffer[702] = sample.toByte()
                p.offer(buffer, 704)
            }
            // None may evict silence across a change of source, reader or format.
            p.sender.offer(buffer, 704, 48_000, 1, 16, Any(), 1)
            p.sender.offer(buffer, 704, 48_000, 1, 16, p, 2)
            p.sender.offer(buffer, 704, 16_000, 1, 16, p, 1)
            p.sender.offer(buffer, 704, 48_000, 2, 16, p, 1)
            buffer[702] = 8
            p.offer(buffer, 704) // Reclaims the silent block carrying the earlier invalid input.
            p.offer(buffer, 704) // All remaining blocks contain signal.
            buffer.fill(0)
            p.sender.start()
            val report = p.report()
            assertTrue(report, "sent=8 " in report)
            assertTrue(report, "inputBlocks=8 inputQueueDrops=6 invalidInput=1 " in report)
            assertTrue(report, "inputQueuePeak=8 inputSignalDrops=5 " in report)
            val expected = (1..8).fold(byteArrayOf()) { bytes, sample -> bytes + packet(sample, ByteOrder.BIG_ENDIAN) }
            assertRtpPackets(p.receiver, p.key, expected)
            p.assertNoPendingRtp()
        }
    }

    @Test
    fun sendsMonoPcmOnType101WithNetworkByteOrderAndSampleTimestamps() = assertPcmRtp(1)

    @Test
    fun averages48kStereoChannelsWithoutResampling() = assertPcmRtp(2)

    @Test
    fun naturalIdleKeepsRealTailAndZeroesUnusedSamplesOfSecondPacket() {
        assertPcmRtp(channels = 1, samples = 352 + 17)
    }

    @Test
    fun firstLocalWriteRequiresPositiveBytesAndKeepsItsOriginalTime() {
        val prompt = NavigationPromptStats(1, firstInputNs = 2_000, firstReadNs = 7_000)
        val output = NavigationPromptOutput()
        output.write(0, 15_000)
        assertNull(output.firstWriteNs)
        assertTrue(output.markerPending)
        assertTrue(prompt.summary(output).contains("firstWriteUs=none"))
        output.write(740, 32_000)
        output.write(0, 45_000)
        assertFalse(output.markerPending)
        output.write(740, 50_000)
        assertEquals(2, output.sent)
        assertEquals(2, output.udpZeroWrites)
        assertEquals(32_000L, output.firstWriteNs)
        assertTrue(prompt.summary(output).contains("firstWriteUs=30"))
    }

    @Test
    fun idleSeparatesInputRejectionsAndTailFromNextSuccessfulPrompt() {
        val host = "127.0.0.1"
        DatagramSocket(0, InetAddress.getByName(host)).use { receiver ->
            val stream = AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, ByteArray(32))
            val reports = LinkedBlockingQueue<String>()
            val sender = NavigationAudioSender(host, stream, { if ("9241 prompt=" in it) reports.add(it) })
            sender.use {
                fun offer(bytes: Int) = sender.offer(ByteArray(bytes) { 1 }, bytes, 48_000, 1, 16, this, 0)
                // Fill the ingress queue before starting the worker. No UDP traffic in this prompt.
                offer(1)
                repeat(8) { offer(2) }
                offer(2)
                sender.start()
                val first = reports.poll(2, TimeUnit.SECONDS) ?: error("missing tail-only prompt")
                assertTrue(first, "prompt=1 inputBlocks=8 inputQueueDrops=1 invalidInput=1 staleBlocks=0" in first)
                assertTrue(first, "tailSamples=8 packetized=0" in first)
                assertTrue(first, "firstWriteUs=none" in first)

                offer(2 * 704)
                val second = reports.poll(2, TimeUnit.SECONDS) ?: error("missing two-packet prompt")
                assertTrue(second, "prompt=2 inputBlocks=1 inputQueueDrops=0 invalidInput=0" in second)
                assertTrue(second, "tailSamples=0 packetized=2 rtpQueueDrops=0 rtpAgeDrops=0 sent=2 udpZeroWrites=0" in second)
                assertFalse(second, "firstWriteUs=none" in second)
                assertFalse(sender.isClosed)
            }
            assertTrue(sender.isClosed)
        }
    }

    @Test
    fun emptySegmentBetweenPromptsDoesNotReleaseMusicAndNewSourceCannotFlushOldTail() {
        val host = "127.0.0.1"
        DatagramSocket(0, InetAddress.getByName(host)).use { receiver ->
            receiver.soTimeout = 2_000
            val stream = AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, ByteArray(32))
            val reports = LinkedBlockingQueue<String>()
            val commands = LinkedBlockingQueue<Boolean>()
            // Leave a large window for the next prompt. Synchronize on sender reports, not sleeps.
            val ducking = NavigationPromptDucking(30_000) { commands.add(it) }
            val sender = NavigationAudioSender(host, stream, { if ("9241 prompt=" in it) reports.add(it) }, ducking)
            sender.use {
                fun offer(samples: Int, generation: Int) {
                    val pcm = ByteArray(2 * samples) { 1 }
                    sender.offer(pcm, pcm.size, 48_000, 1, 16, this, generation)
                }
                fun expectSent(count: Int) {
                    val report = reports.poll(2, TimeUnit.SECONDS) ?: error("missing prompt report")
                    assertTrue(report, "sent=$count " in report)
                }
                // Both blocks are available before packetization. Neither source's tail is eligible.
                offer(352 + 8, 1)
                offer(4, 2)
                sender.start()
                expectSent(1)
                assertEquals(true, commands.poll(2, TimeUnit.SECONDS))
                offer(17, 2)
                expectSent(0)
                offer(352, 2)
                expectSent(1)
                repeat(2) { index ->
                    val packet = DatagramPacket(ByteArray(2_048), 2_048)
                    receiver.receive(packet)
                    val header = ByteBuffer.wrap(packet.data)
                    assertEquals(0xe5, header.get(1).toInt() and 255)
                    assertEquals(index, header.getShort(2).toInt())
                }
            }
            assertEquals(false, commands.poll(2, TimeUnit.SECONDS))
            assertNull(commands.poll())
        }
    }

    @Test
    fun naturalRestoreIncludesFinalWriteAndBufferWithoutWaitingForClose() {
        val host = "127.0.0.1"
        DatagramSocket(0, InetAddress.getByName(host)).use { receiver ->
            val stream = AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, ByteArray(32), latencyMs = Q4HeadUnit.PCM_PREBUFFER_MS)
            val commands = LinkedBlockingQueue<Pair<Boolean, Long>>()
            val ducking = NavigationPromptDucking(stream.latencyMs) { commands.add(it to System.nanoTime()) }
            NavigationAudioSender(host, stream, {}, ducking).use { sender ->
                sender.start()
                val pcm = ByteArray(2 * (352 + 17)) { 1 }
                val start = System.nanoTime()
                sender.offer(pcm, pcm.size, 48_000, 1, 16, this, 1)
                assertEquals(true, commands.poll(2, TimeUnit.SECONDS)?.first)
                val restored = commands.poll(2, TimeUnit.SECONDS) ?: error("missing natural restore")
                assertFalse(restored.first)
                // The tail is queued only after the existing idle poll. No upper bound on scheduler jitter.
                val minimumNs = TimeUnit.MILLISECONDS.toNanos(60 + stream.latencyMs) + 352 * 1_000_000_000L / 48_000
                assertTrue(restored.second - start >= minimumNs)
            }
            assertNull(commands.poll())
        }
    }

    private fun assertPcmRtp(channels: Int, samples: Int = 2 * 352) {
        val key = ByteArray(32) { it.toByte() }
        val host = "127.0.0.1"
        val loopback = InetAddress.getByName(host)
        val samplesPerPacket = 352
        val monoBytes = 2 * samplesPerPacket * 2
        val pcm = ByteBuffer.allocate(2 * samples * channels).order(ByteOrder.LITTLE_ENDIAN)
        val expected = ByteBuffer.allocate(monoBytes).order(ByteOrder.BIG_ENDIAN)
        repeat(samples) { index ->
            val sample = (index * 83 - 30_000).toShort()
            if (channels == 1) pcm.putShort(sample)
            else {
                pcm.putShort((sample - 1000).toShort())
                pcm.putShort((sample + 1000).toShort())
            }
            expected.putShort(sample)
        }

        DatagramSocket(0, loopback).use { receiver ->
            receiver.soTimeout = 2_000
            val stream = AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, key)
            NavigationAudioSender(host, stream, {}).use { sender ->
                sender.start()
                sender.offer(pcm.array(), pcm.capacity(), 48_000, channels, 16, this, 0)
                assertRtpPackets(receiver, key, expected.array())
            }
        }
    }

    private fun assertRtpPackets(receiver: DatagramSocket, key: ByteArray, expected: ByteArray) {
        receiver.soTimeout = 2_000
        val samplesPerPacket = 352
        val payloadBytes = 2 * samplesPerPacket
        assertEquals(0, expected.size % payloadBytes)
        var firstTimestamp = 0
        repeat(expected.size / payloadBytes) { index ->
            val packet = DatagramPacket(ByteArray(2_048), 2_048)
            receiver.receive(packet)
            val wire = packet.data.copyOf(packet.length)
            val header = ByteBuffer.wrap(wire)
            assertEquals(12 + payloadBytes + 16 + 8, wire.size)
            assertEquals(0x80, header.get().toInt() and 255)
            assertEquals(if (index == 0) 0xe5 else 101, header.get().toInt() and 255)
            assertEquals(index, header.short.toInt())
            val timestamp = header.int
            if (index == 0) firstTimestamp = timestamp else assertEquals(index * samplesPerPacket, timestamp - firstTimestamp)
            assertEquals(0, header.int)
            val nonce = AirPlayCrypto.nonce64(index + 1L)
            assertArrayEquals(nonce.copyOfRange(4, 12), wire.copyOfRange(wire.size - 8, wire.size))
            val receivedPcm = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
            val from = index * payloadBytes
            assertArrayEquals(expected.copyOfRange(from, from + payloadBytes), receivedPcm)
        }
    }
}
