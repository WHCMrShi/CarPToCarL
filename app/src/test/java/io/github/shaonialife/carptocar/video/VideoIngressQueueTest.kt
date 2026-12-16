package io.github.shaonialife.carptocar.video

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class VideoIngressQueueTest {
    @Test fun expiredWhileWaitingForWriterBreaksReferenceAndCacheCannotRenewItsBudget() {
        for (cached in listOf(true, false)) {
            val clock = AtomicLong()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val checked = CountDownLatch(1)
            val results = CopyOnWriteArrayList<Boolean>()
            lateinit var queue: VideoIngressQueue
            queue = VideoIngressQueue(clock = clock::get, consume = {
                entered.countDown()
                release.await()
                results += queue.readyToWrite(it)
                checked.countDown()
            })
            try {
                if (cached) {
                    assertTrue(queue.offerGop(listOf(byteArrayOf(1), byteArrayOf(2)), 1, pictureAgeMs = 220))
                } else {
                    assertTrue(queue.offer(byteArrayOf(1), true, 1, 1))
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(queue.offer(byteArrayOf(3), false, 2, 1))
                clock.set(if (cached) 31_000_000 else 251_000_000)
                release.countDown()
                assertTrue(checked.await(2, TimeUnit.SECONDS))
                assertEquals(listOf(false), results)
                assertTrue(queue.needsIdr())
                assertFalse(queue.offer(byteArrayOf(4), false, 3, 1))
                assertTrue(queue.describe(clock.get()).contains("localWaitN=1,localWaitUs(p50<=/p95<=/p99<=/max)=0/0/0/0"))
            } finally { release.countDown(); queue.close() }
        }
    }

    @Test fun freshIdrReplacesQueuedPicturesEvenBeforeTheDeadline() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val consumed = CountDownLatch(3)
        val clock = AtomicLong()
        val seen = CopyOnWriteArrayList<Int>()
        val queue = VideoIngressQueue(clock = clock::get, consume = {
            if (it.data[0] == 1.toByte()) { entered.countDown(); release.await() }
            seen += it.data[0].toInt()
            consumed.countDown()
        })
        try {
            assertTrue(queue.offerGop(listOf(byteArrayOf(1), byteArrayOf(2)), 1))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(queue.offer(byteArrayOf(3), false, 1, 1))
            clock.set(220_000_000)
            assertTrue(queue.offer(byteArrayOf(4), true, 2, 1))
            clock.set(260_000_000)
            assertTrue(queue.offer(byteArrayOf(5), false, 3, 1))
            release.countDown()
            assertTrue(consumed.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1, 4, 5), seen.toList())
        } finally { release.countDown(); queue.close() }
    }

    @Test fun aPartialOrOversizeCacheCannotOpenTheDeltaGate() {
        val queue = VideoIngressQueue(maxFrames = 2, maxBytes = 3, consume = {})
        try {
            assertFalse(queue.offerGop(listOf(ByteArray(2), ByteArray(2)), 1))
            assertFalse(queue.offerGop(List(3) { ByteArray(1) }, 1))
            assertFalse(queue.offerGop(listOf(ByteArray(1), ByteArray(0)), 1))
            assertFalse(queue.offer(ByteArray(1), false, 1, 1))
            assertTrue(queue.needsIdr())
        } finally { queue.close() }
    }

    @Test fun queueWaitUsesLocalTimeAndStartsAFreshWindowAtEachSnapshot() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val consumed = CountDownLatch(4)
        val clock = AtomicLong()
        val queue = VideoIngressQueue(clock = clock::get, consume = {
            if (it.idr) { entered.countDown(); release.await() }
            consumed.countDown()
        })
        try {
            assertTrue(queue.offer(byteArrayOf(1), true, null))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            clock.set(1_000_000)
            assertTrue(queue.offer(byteArrayOf(2), false, 90_000))
            clock.set(3_000_000)
            assertTrue(queue.offer(byteArrayOf(3), false, 0))
            clock.set(4_001_001)
            assertTrue(queue.offer(byteArrayOf(4), false, null))
            clock.set(4_001_002)
            release.countDown()
            assertTrue(consumed.await(2, TimeUnit.SECONDS))
            // 向上取整到微秒的四个样本为 0、3002、1002、1。
            val first = queue.describe(clock.get())
            assertTrue(first, first.contains("localWaitN=4,localWaitUs(p50<=/p95<=/p99<=/max)=100/3002/3002/3002"))
            val second = queue.describe(clock.get())
            assertTrue(second, second.contains("localWaitN=0"))
            assertFalse(second.contains("localWaitUs"))
        } finally { release.countDown(); queue.close() }
    }

    @Test fun dropReasonsAreDisjointAndCumulativeAcrossSnapshots() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = AtomicLong()
        val queue = VideoIngressQueue(maxBytes = 4, maxFrames = 2, maxAgeNs = 100, clock = clock::get, consume = {
            entered.countDown()
            release.await()
        })
        fun offer(idr: Boolean, size: Int = 1) = queue.offer(ByteArray(size), idr, null)
        try {
            assertFalse(offer(false))
            assertTrue(offer(true))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(offer(false))
            clock.set(100)
            assertTrue(offer(false))
            clock.set(101)
            assertTrue(offer(true)) // 同时命中帧数与年龄上限，两个旧帧只归入容量。
            clock.set(202)
            assertFalse(offer(false)) // 清除超龄 IDR，当前帧另计等待 IDR。
            assertFalse(offer(true, 5))
            assertTrue(offer(true, 3))
            assertFalse(offer(false, 2))
            assertTrue(offer(true))
            assertFalse(offer(true, 0))
            assertTrue(offer(true))
            assertTrue(offer(false))
            queue.reset()
            repeat(2) {
                val status = queue.describe(clock.get())
                assertTrue(status, status.contains("dropped=12,waitingIdr=true,epoch=6"))
                assertTrue(status, status.contains("dropWaitIdr=3,dropAge=1,dropCapacity=4,dropReset=2,dropInvalid=2"))
            }
        } finally { release.countDown(); queue.close() }
    }

    @Test fun closingAShortSessionReportsOnceAndSeparatesPendingFromInFlight() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        val queue = VideoIngressQueue(clock = { 0L }, log = { logs.add(it) }, consume = {
            entered.countDown()
            release.await()
        })
        try {
            assertTrue(queue.offer(byteArrayOf(1), true, null))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(queue.offer(byteArrayOf(2), false, null))
            queue.close()
            queue.close()
            val final = logs.single()
            assertTrue(final.contains("VIDEO-QUEUE: final=true"))
            assertTrue(final.contains("dropped=1,"))
            assertTrue(final.contains("dropClose=1,localWaitN=1,"))
            assertTrue(final.contains("dropReset=0,"))
        } finally { release.countDown(); queue.close() }
    }

    @Test fun expiryOnDequeueIsADropAndNotAWaitSample() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val checked = CountDownLatch(1)
        val clock = AtomicLong()
        val queue = VideoIngressQueue(maxAgeNs = 100, clock = {
            clock.get().also { if (it == 101L) checked.countDown() }
        }, consume = {
            entered.countDown()
            release.await()
        })
        try {
            assertTrue(queue.offer(byteArrayOf(1), true, null))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(queue.offer(byteArrayOf(2), false, null))
            clock.set(101)
            release.countDown()
            assertTrue(checked.await(2, TimeUnit.SECONDS))
            val status = queue.describe(clock.get())
            assertTrue(status, status.contains("dropped=1,waitingIdr=true,epoch=1"))
            assertTrue(status, status.contains("dropAge=1"))
            assertTrue(status, status.contains("localWaitN=1,"))
        } finally { release.countDown(); queue.close() }
    }

    @Test fun readerCanContinueWhileConsumerIsBlockedAndOwnsBytes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val seen = CopyOnWriteArrayList<Int>()
        val queue = VideoIngressQueue(consume = {
            if (it.idr) { entered.countDown(); release.await() }
            seen += it.data[0].toInt(); delivered.countDown()
        })
        try {
            assertTrue(queue.offer(byteArrayOf(1), true, 1))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val borrowed = byteArrayOf(2)
            assertTrue(queue.offer(borrowed, false, 2))
            borrowed[0] = 99
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1, 2), seen.toList())
        } finally { release.countDown(); queue.close() }
    }

    @Test fun overloadDropsDependentFramesUntilFreshIdr() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val seen = CopyOnWriteArrayList<Int>()
        val queue = VideoIngressQueue(maxFrames = 1, consume = {
            if (it.data[0] == 1.toByte()) { entered.countDown(); release.await() }
            seen += it.data[0].toInt(); delivered.countDown()
        })
        try {
            assertFalse(queue.offer(byteArrayOf(0), false, null))
            assertTrue(queue.offer(byteArrayOf(1), true, null))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(queue.offer(byteArrayOf(2), false, null))
            assertFalse(queue.offer(byteArrayOf(3), false, null))
            assertFalse(queue.offer(byteArrayOf(4), false, null))
            assertTrue(queue.offer(byteArrayOf(5), true, null))
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1, 5), seen.toList())
        } finally { release.countDown(); queue.close() }
    }

    @Test fun agedBacklogRequiresNewIdrAndCloseRejectsInput() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = AtomicLong(0)
        val queue = VideoIngressQueue(clock = clock::get, maxAgeNs = 100, consume = {
            entered.countDown(); release.await()
        })
        try {
            queue.offer(byteArrayOf(1), true, null)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            queue.offer(byteArrayOf(2), false, null)
            clock.set(101)
            assertFalse(queue.offer(byteArrayOf(3), false, null))
            assertTrue(queue.offer(byteArrayOf(4), true, null))
            queue.close()
            assertFalse(queue.offer(byteArrayOf(5), true, null))
        } finally { release.countDown(); queue.close() }
    }

    @Test fun resettingRetiresInFlightEpochAndOversizeBreaksGop() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val current = CopyOnWriteArrayList<VideoIngressQueue.Frame>()
        val queue = VideoIngressQueue(maxBytes = 4, consume = {
            current += it; entered.countDown(); release.await()
        })
        try {
            queue.offer(byteArrayOf(1), true, null)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(queue.isCurrent(current.first()))
            queue.reset()
            assertFalse(queue.isCurrent(current.first()))
            assertFalse(queue.offer(ByteArray(5), true, null))
            assertFalse(queue.offer(byteArrayOf(2), false, null))
        } finally { release.countDown(); queue.close() }
    }
}
