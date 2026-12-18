package io.github.shaonialife.carptocar.audio

import org.junit.Assert.*
import org.junit.Test

class MainPcmPacerTest {
    @Test fun normal4096ByteStereoBlocksStartImmediatelyAndDoNotBuildUpDelay() {
        val pacer = MainPcmPacer(48_000)
        var sent = 0
        var now = 0L
        repeat(1_100) { index ->
            val arrival = index * 1024L * 1_000_000_000 / 48_000
            assertTrue(now <= arrival)
            now = arrival
            val packets = (index + 1) * 1024 / 352 - sent
            assertTrue(packets in 2..3)
            assertEquals(0L, pacer.waitNs(now))
            repeat(packets) {
                now += pacer.waitNs(now)
                assertTrue(now - arrival < 7_333_334L)
                pacer.attempted(now, now - arrival)
                sent++
            }
        }
        assertEquals(3_200, sent)
    }

    @Test fun idleAndSchedulerStallsNeverAccumulateMoreThanThreeImmediatePackets() {
        val pacer = MainPcmPacer(48_000)
        for (now in listOf(0L, 400_000_000L, 300_000_000_000L)) {
            repeat(3) {
                assertEquals(0L, pacer.waitNs(now))
                pacer.attempted(now, 0)
            }
            assertEquals(7_333_334L, pacer.waitNs(now))
        }
    }

    @Test fun deadlinesAccumulateExactSampleTimeAndOnlyBoundedCatchUp() {
        for (rate in listOf(44_100, 48_000)) {
            for (lag in listOf(0L, 150_000_000L)) {
                val pacer = MainPcmPacer(rate)
                var now = 0L
                repeat(100_000) {
                    now += pacer.waitNs(now)
                    pacer.attempted(now, lag)
                }
                val mediaTime = 100_000 * 352L * (if (lag == 0L) 1_000_000_000L else 900_000_000L) / rate
                assertEquals(mediaTime - 704_000_000_000L / rate, now + pacer.waitNs(now))
            }
        }
    }

    @Test fun ageUsesOriginalBlockArrivalAndTheCurrentSamplePosition() {
        val pacer = MainPcmPacer(48_000)
        val at = 123_456_789L
        val limit = AudioIngressQueue.MEDIA_MAX_AGE_NS
        val packet = AudioSender.PACKET_BYTES
        val block = 256 * 1024
        val offset = 120 * packet
        assertEquals(at + 880_000_000L, pacer.sampleAt(at, offset))
        // A legal large input has been playing for 880 ms. The remainder is still fresh.
        val now = at + 880_000_000L + limit
        val age = now - pacer.sampleAt(at, offset)
        assertEquals(0, pacer.expiredBytes(age, limit, block - offset))
        assertEquals(packet, pacer.expiredBytes(age + 1, limit, block - offset))
        assertEquals(3 * packet, pacer.expiredBytes(age + 22_000_000, limit, block - offset))
        assertEquals(4 * packet, pacer.expiredBytes(age + 22_000_001, limit, block - offset))
        assertEquals(0, pacer.expiredBytes(now + 22_000_000 - pacer.sampleAt(at, offset + 3 * packet),
            limit, block - offset - 3 * packet))
        assertEquals(43, pacer.expiredBytes(Long.MAX_VALUE, limit, 43))
    }
}
