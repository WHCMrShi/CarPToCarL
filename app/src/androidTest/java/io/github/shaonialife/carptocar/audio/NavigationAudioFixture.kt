package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.Q4HeadUnit
import io.github.shaonialife.carptocar.airplay.AirPlayClient
import io.github.shaonialife.carptocar.airplay.AirPlayCrypto
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/** 合成单声道 PCM，只向本机随机 UDP 端口发包，音量指令由内存队列接收。 */
internal class NavigationAudioFixture {
    fun run() {
        // 352 个 16 kHz 采样经 Oboe 转成 1,056 个 48 kHz 采样，恰好填满三包。
        val input = ByteBuffer.allocate(352 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(352) { input.putShort((12_000 * sin(2 * PI * it / 16)).toInt().toShort()) }
        val pcm = input.array()
        val host = "127.0.0.1"
        val key = ByteArray(32) { it.toByte() }
        val commands = LinkedBlockingQueue<Boolean>()
        DatagramSocket(0, InetAddress.getByName(host)).use { receiver ->
            receiver.soTimeout = 3_000
            val stream = AirPlayClient.AudioStreamInfo(1L, receiver.localPort, 0, key, latencyMs = Q4HeadUnit.PCM_PREBUFFER_MS)
            val ducking = NavigationPromptDucking(stream.latencyMs) { commands.offer(it) }
            val warmed = CountDownLatch(1)
            val log: (String) -> Unit = { if ("9241 warmupUs=" in it) warmed.countDown() }
            NavigationAudioSender(host, stream, log, ducking).use { sender ->
                sender.start()
                check(warmed.await(3, TimeUnit.SECONDS)) { "Missing warmup before first PCM" }
                check(commands.isEmpty()) { "Warmup changed music volume" }
                sender.offer(pcm, pcm.size, 16_000, 1, 16, this, 1)
                val expected = OboeSpeechResampler().use { resampler ->
                    val samples = resampler.process(pcm, 16_000, 1).asShortBuffer()
                    check(samples.remaining() == 3 * 352) { "Unexpected 48 kHz sample count" }
                    val reference = ShortArray(samples.remaining()).also { samples.get(it) }
                    check(resampler.process(pcm, 24_000, 2).remaining() == 352 * 2) { "Stale warmup format" }
                    reference
                }
                check(expected.any { it > 1_000 }) { "Silent Oboe output" }
                repeat(3) { index ->
                    val packet = DatagramPacket(ByteArray(2_048), 2_048)
                    receiver.receive(packet)
                    val wire = packet.data.copyOf(packet.length)
                    check(wire.size == 12 + 704 + 16 + 8 && (wire[1].toInt() and 0x7f) == 101) { "Invalid 101 RTP packet" }
                    val decoded = AirPlayCrypto.chachaOpen(
                        key, AirPlayCrypto.nonce64(index + 1L), wire.copyOfRange(12, wire.size - 8), wire.copyOfRange(4, 12),
                    )
                    val audio = ByteBuffer.wrap(decoded).asShortBuffer()
                    check((0 until 352).all { audio[it] == expected[index * 352 + it] }) { "Unexpected PCM in packet $index" }
                }
                // 在关闭发送器前验证自然播报结束时的恢复，避免 close() 代为恢复掩盖故障。
                check(commands.poll(3, TimeUnit.SECONDS) == true) { "Missing duck" }
                check(commands.poll(3, TimeUnit.SECONDS) == false) { "Missing unduck" }
                check(commands.isEmpty()) { "Duplicate volume commands" }
            }
        }
    }
}
