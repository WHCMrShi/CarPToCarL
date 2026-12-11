package io.github.shaonialife.carptocar.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class CarLifeIgnoredCommandTest {
    @Test
    fun repeatedPhoneReportsAreSilentAndLeaveTheNextCommandAligned() {
        val next = command(0x1FFFF, byteArrayOf(7))
        val phone = command(0x10014) + command(0x10015) + command(0x10016, next) +
            command(0x10017) + command(0x10017)
        val expected = readLog(next.inputStream())
        assertTrue(expected.any { it.contains("id=131071 (0x1ffff) 1B") })
        assertEquals(expected, readLog((phone + next).inputStream()))
        // skip() 可以返回零。即使引擎附带了非标准正文，也必须完整消费后再读下一条命令。
        val cannotSkip = object : ByteArrayInputStream(phone + next) {
            override fun skip(n: Long) = 0L
        }
        assertEquals(expected, readLog(cannotSkip))
    }

    private fun command(id: Int, body: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(8 + body.size).putShort(body.size.toShort()).putShort(0).putInt(id).put(body).array()

    @Test
    fun vehicleQueryAndSubscriptionControlsProduceNoReplyOrLog() {
        val next = command(0x1FFFF, byteArrayOf(7))
        val module = CarLifeProtocol.pbVarint(1, 1) + CarLifeProtocol.pbVarint(3, 5)
        val ignored = command(0x10031) + command(0x10033, module) + command(0x10034, module)
        val output = ByteArrayOutputStream()
        assertEquals(readLog(next.inputStream()), readLog((ignored + next).inputStream(), output))
        assertEquals(0, output.size())
    }

    private fun readLog(input: InputStream, output: ByteArrayOutputStream = ByteArrayOutputStream()): List<String> {
        val lines = mutableListOf<String>()
        val client = CarLifeHuClient(log = lines::add, onVideoFrame = { _, _, _ -> })
        val running = CarLifeHuClient::class.java.getDeclaredField("running").apply { isAccessible = true }
        (running.get(client) as AtomicBoolean).set(true)
        CarLifeHuClient::class.java.getDeclaredField("cmdOut").apply { isAccessible = true }.set(client, output)
        CarLifeHuClient::class.java.getDeclaredMethod("cmdReader", InputStream::class.java)
            .apply { isAccessible = true }.invoke(client, input)
        return lines
    }
}
