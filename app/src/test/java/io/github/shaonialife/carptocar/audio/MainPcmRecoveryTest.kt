package io.github.shaonialife.carptocar.audio

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class MainPcmRecoveryTest {
    @Test fun firstPacketAfterSilenceStartsWithFresh44100HzSamples() = loopback { sender, receiver ->
        // 324 frames give exactly 352 output frames, leaving only interpolation history.
        val before = ByteArray(324 * 4) { 0x40 }
        val after = ByteArray(before.size) { (it * 17 + 3).toByte() }
        sender.feedPcm(before, before.size, 44_100)
        val fill = receiver.expectReal(sender, ByteArray(AudioSender.PACKET_BYTES) { 0x40 }) + 1
        assertArrayEquals(sender.sealPacket(silence, fill, fill * 352L, fill.toLong()), receiver.packet())

        sender.feedPcm(after, after.size, 44_100)
        receiver.expectReal(sender, Pcm441To480().convert(after), fill + 1)
    }

    @Test fun pacingReleasesSenderMonitorAndStopRetiresTheBusyWorker() = loopback { sender, receiver ->
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        val worker = requireNotNull(sender.field("ingress")).field("worker") as Thread
        val pcm = ByteArray(256 * 1024) { 7 }
        sender.feedPcm(pcm, pcm.size, 48_000)
        receiver.expectReal(sender, pcm.copyOf(AudioSender.PACKET_BYTES))

        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            if (worker.state != Thread.State.TIMED_WAITING) {
                Thread.sleep(1)
                continue
            }
            // Only a pacing sleep is timed. An idle worker uses untimed wait().
            if (!synchronized(sender) { worker.state == Thread.State.TIMED_WAITING }) continue
            sender.stop()
            worker.join(2_000)
            assertFalse(worker.isAlive)
            return@loopback
        }
        fail("PCM worker never waited for the next packet")
    }

    private val silence = ByteArray(AudioSender.PACKET_BYTES)

    // At startup or resumption a fill batch may already be in the socket.
    private fun DatagramSocket.expectReal(sender: AudioSender, pcm: ByteArray, start: Int = 0): Int {
        for (seq in start until start + 64) {
            val wire = packet()
            fun seal(data: ByteArray) = sender.sealPacket(data, seq, seq * 352L, seq.toLong(), seq == 0)
            if (wire.contentEquals(seal(silence))) continue
            assertArrayEquals(seal(pcm), wire)
            return seq
        }
        error("No real PCM after the silence fill")
    }

    private fun DatagramSocket.packet(): ByteArray {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        receive(packet)
        return packet.data.copyOf(packet.length)
    }

    private fun loopback(check: (AudioSender, DatagramSocket) -> Unit) {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
            receiver.soTimeout = 2_000
            val sender = AudioSender("127.0.0.1", receiver.localPort, ByteArray(32), {})
            try {
                assertTrue(sender.startPassthrough())
                check(sender, receiver)
            } finally {
                sender.stop()
            }
        }
    }
}
