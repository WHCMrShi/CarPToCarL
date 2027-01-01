package io.github.shaonialife.carptocar.carlife

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class CarLifeControlFailureTest {
    @Test fun retiredMediaReaderDoesNotPublishBufferedPcmToTheNewChannel() {
        val hu = CarLifeHuClient(log = {}, onVideoFrame = { _, _, _ -> },
            onAudioFormat = { _, _ -> fail("stale format") }, onAudioPcm = { _, _ -> fail("stale PCM") })
        val type = CarLifeHuClient::class.java
        val media = type.getDeclaredField("mediaChan").apply { isAccessible = true }.get(hu)
        val generation = media.javaClass.getDeclaredField("generation").apply { isAccessible = true }
        val bytes = CarLifeProtocol.packStream(0, CarLifeProtocol.MUSIC_PKG_NORMAL, byteArrayOf(1, 2))
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (available() == 0) generation.setInt(media, 1)
                return count
            }
        }
        (type.getDeclaredField("running").apply { isAccessible = true }.get(hu) as AtomicBoolean).set(true)
        try {
            type.getDeclaredMethod("audioReader", media.javaClass, Int::class.javaPrimitiveType, InputStream::class.java)
                .apply { isAccessible = true }.invoke(hu, media, 0, input)
            assertEquals(1, generation.getInt(media))
            assertEquals(0L, hu.audioPacketCount)
        } finally { hu.stop() }
    }

    @Test fun partialControlWriteRetiresHuAndDoesNotReplayFrame() {
        val lines = mutableListOf<String>()
        val hu = CarLifeHuClient(log = lines::add, onVideoFrame = { _, _, _ -> })
        val running = CarLifeHuClient::class.java.getDeclaredField("running").apply { isAccessible = true }.get(hu) as AtomicBoolean
        running.set(true)
        var writes = 0
        val output = object : OutputStream() {
            override fun write(value: Int) { writes++; throw IOException("partial write") }
        }
        CarLifeHuClient::class.java.getDeclaredField("cmdOut").apply { isAccessible = true }.set(hu, output)
        val send = CarLifeHuClient::class.java.getDeclaredMethod("send", Int::class.javaPrimitiveType, ByteArray::class.java).apply { isAccessible = true }
        assertEquals(false, send.invoke(hu, CarLifeHudProtocol.START, byteArrayOf(8, 1)))
        assertFalse(hu.isRunning)
        assertEquals(false, send.invoke(hu, CarLifeHudProtocol.START, byteArrayOf(8, 1)))
        assertEquals(1, writes)
        assertTrue(lines.any { it.contains("frame boundary uncertain") })
    }
}
