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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NavigationAudioSenderTest {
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
                fun offer(bytes: Int) = sender.offer(ByteArray(bytes), bytes, 48_000, 1, 16, this, 0)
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
                var firstTimestamp = 0
                repeat(2) { index ->
                    val packet = DatagramPacket(ByteArray(2_048), 2_048)
                    receiver.receive(packet)
                    val wire = packet.data.copyOf(packet.length)
                    val header = ByteBuffer.wrap(wire)
                    assertEquals(12 + 2 * samplesPerPacket + 16 + 8, wire.size)
                    assertEquals(0x80, header.get().toInt() and 255)
                    assertEquals(if (index == 0) 0xe5 else 101, header.get().toInt() and 255)
                    assertEquals(index, header.short.toInt())
                    val timestamp = header.int
                    if (index == 0) firstTimestamp = timestamp else assertEquals(samplesPerPacket, timestamp - firstTimestamp)
                    assertEquals(0, header.int)
                    val nonce = AirPlayCrypto.nonce64(index + 1L)
                    assertArrayEquals(nonce.copyOfRange(4, 12), wire.copyOfRange(wire.size - 8, wire.size))
                    val receivedPcm = AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12))
                    val from = index * 2 * samplesPerPacket
                    assertArrayEquals(expected.array().copyOfRange(from, from + 2 * samplesPerPacket), receivedPcm)
                }
            }
        }
    }
}
