package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Q4ScreenHandoverVideoTest {
    private val csd = byteArrayOf(0,0,0,1,0x67,66,0,30,0,0,0,1,0x68,1)
    private val idr = byteArrayOf(0,0,0,1,0x65,1)
    private val pFrame = byteArrayOf(0,0,0,1,0x61,1)
    private fun sender(output: ByteArrayOutputStream = ByteArrayOutputStream()): VideoSender {
        val sender = VideoSender("127.0.0.1", 5000, StreamFrameCipher.ChaCha(ByteArray(32)), 1412, 654, log = {}, uptimeMillis = { 1_000L })
        val socket = object : java.net.Socket() { override fun getOutputStream(): java.io.OutputStream = output }
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(sender, socket)
        assertTrue(sender.startPassthrough())
        return sender
    }
    @Test fun borrowingAcrossSourceRestartResumesOnlyLatestVideoRecovery() {
        val sender = sender()
        val events = mutableListOf<Q4ScreenHandover.Ticket>()
        sender.onSourceHandover = { events += it }
        try {
            sender.armSourceHandover("old")
            assertTrue(sender.submitSourceH264(csd + idr, true))
            val old = events.single()
            assertEquals(Q4ScreenHandover.Result.DEFERRED,
                sender.recoverSourceHandover(old, { true }, { true }, { true }, { false }))
            sender.onSourceRestart("new")
            assertTrue(sender.submitSourceH264(csd + idr, true))
            val next = events.last()
            assertNotSame(old, next)
            assertEquals(Q4ScreenHandover.Result.DEFERRED,
                sender.recoverSourceHandover(next, { true }, { true }, { true }, { false }))
            assertEquals(Q4ScreenHandover.Result.STALE,
                sender.recoverSourceHandover(old, { true }, { true }, { true }))
            sender.resumeResourceHandover()
            assertEquals(3, events.size)
            assertSame(next, events.last())
            assertEquals(Q4ScreenHandover.Result.ACTIVATED,
                sender.recoverSourceHandover(next, { true }, { true }, { true }))
            sender.resumeResourceHandover()
            assertEquals(3, events.size)
        } finally { sender.stop() }
    }
    @Test fun passthroughRequestHasToReachSourceAndNoticeCannotCompleteIt() {
        val sender = sender()
        try {
            assertFalse(sender.requestKeyFrame())
            var current: (() -> Boolean)? = null
            var forwards = 0
            sender.sourceKeyFrameRequest = { _, alive, done -> forwards++; current = alive; done(true); true }
            assertTrue(sender.requestKeyFrame())
            assertTrue(sender.requestKeyFrame())
            assertEquals(1, forwards)
            assertTrue(current!!())
            assertTrue(sender.submitH264(csd + idr, true))
            assertTrue(current!!()) // local notice IDR is not source recovery
            assertTrue(sender.submitSourceH264(csd + idr, true))
            assertFalse(current!!())
        } finally { sender.stop() }
    }
    @Test fun sourceRestartAndStopInvalidateQueuedKeyframeRequest() {
        val sender = sender()
        var current: (() -> Boolean)? = null
        try {
            sender.sourceKeyFrameRequest = { _, alive, _ -> current = alive; true }
            assertTrue(sender.requestKeyFrame())
            sender.onSourceRestart("test")
            assertFalse(current!!())
            assertTrue(sender.requestKeyFrame())
            sender.stop()
            assertFalse(current!!())
        } finally { sender.stop() }
    }
    @Test fun carlifeFirstCacheAndLiveDeltaShareOneQueueWithoutExtraHandoverOrRequest() {
        val sender = sender()
        val handovers = AtomicInteger()
        val requests = AtomicInteger()
        val written = CountDownLatch(25)
        sender.onSourceHandover = { handovers.incrementAndGet() }
        sender.sourceKeyFrameRequest = { _, _, done -> requests.incrementAndGet(); done(true); true }
        try {
            val gop = listOf(csd + idr) + List(23) { pFrame }
            assertTrue(sender.enqueueSourceGop(gop, pictureAgeMs = 34) { written.countDown() })
            assertTrue(sender.enqueueSourceH264(pFrame, 1L, false) { written.countDown() })
            assertTrue(written.await(2, TimeUnit.SECONDS))
            assertEquals(25L, sender.framesSentTotal)
            assertEquals(0, handovers.get())
            assertEquals(0, requests.get())
        } finally { sender.stop() }
    }

    @Test fun failedCacheWriteRejectsDependentPicturesAndCoalescesRecoveryUntilFreshIdr() {
        val sender = sender()
        val requests = AtomicInteger()
        val requested = CountDownLatch(1)
        val written = CountDownLatch(1)
        sender.sourceKeyFrameRequest = { _, _, done ->
            requests.incrementAndGet()
            done(true)
            requested.countDown()
            true
        }
        try {
            assertTrue(sender.enqueueSourceGop(listOf(idr, pFrame)) { fail("missing configuration") })
            assertTrue(requested.await(2, TimeUnit.SECONDS))
            assertFalse(sender.enqueueSourceH264(pFrame, 1L, false) { fail("missing reference") })
            assertEquals(1, requests.get())
            assertTrue(sender.enqueueSourceH264(csd + idr, 2L, true) { written.countDown() })
            assertTrue(written.await(2, TimeUnit.SECONDS))
            assertEquals(1L, sender.framesSentTotal)
        } finally { sender.stop() }
    }

    @Test fun waitingForNaturalIdrDoesNotReinitializeForRejectedPictures() {
        val sender = sender()
        val requests = AtomicInteger()
        val first = CountDownLatch(1)
        sender.sourceKeyFrameRequest = { _, _, done -> requests.incrementAndGet(); done(true); true }
        try {
            assertTrue(sender.enqueueSourceH264(csd + idr, 1L, true) { first.countDown() })
            assertTrue(first.await(2, TimeUnit.SECONDS))
            sender.resetSourceQueue()
            repeat(20) { assertFalse(sender.enqueueSourceH264(pFrame, 2L, false) {}) }
            assertEquals(0, requests.get())
            sender.requestMissingSourceIdr()
            sender.requestMissingSourceIdr()
            assertEquals(1, requests.get())
        } finally { sender.stop() }
    }

    @Test fun carlifeFirstCachedGopAndNextLiveIdrKeepExistingStartup() {
        val sender = sender()
        val calls = AtomicInteger()
        sender.onSourceHandover = { calls.incrementAndGet() }
        try {
            assertTrue(sender.submitSourceH264(csd + idr, true))
            assertTrue(sender.submitSourceH264(idr, true))
            assertEquals(2L, sender.framesSentTotal)
            assertEquals(0, calls.get())
        } finally { sender.stop() }
    }
    @Test fun noticeConfigAloneCannotQualifyLateSourceForRecovery() {
        val sender = sender()
        val calls = AtomicInteger()
        sender.onSourceHandover = { calls.incrementAndGet() }
        try {
            assertTrue(sender.submitH264(csd + idr, true)) // production notice submission path
            sender.armSourceHandover("notice-to-real-source")
            assertFalse(sender.submitSourceH264(pFrame, false))
            assertFalse(sender.submitSourceH264(idr, true)) // no source SPS/PPS or seeded source CSD
            assertEquals(0, calls.get())
            assertTrue(sender.submitSourceH264(csd + idr, true))
            assertEquals(1, calls.get())
            assertTrue(sender.submitSourceH264(idr, true))
            assertEquals(1, calls.get())
        } finally { sender.stop() }
    }
    @Test fun sourceRestartNeedsFreshKeyframeAndDoesNotResetCipherCounter() {
        val sender = sender()
        val events = mutableListOf<Q4ScreenHandover.Ticket>()
        sender.onSourceHandover = { events += it }
        try {
            assertTrue(sender.submitSourceH264(csd + idr, true))
            sender.onSourceRestart("test")
            assertFalse(sender.submitSourceH264(pFrame, false))
            assertTrue(sender.submitSourceH264(csd + idr, true))
            assertEquals(1, events.size)
            assertEquals(2L, sender.framesSentTotal)
            val field = VideoSender::class.java.getDeclaredField("frameCounter").apply { isAccessible = true }
            assertEquals(2L, field.getLong(sender))
        } finally { sender.stop() }
    }
    @Test fun asynchronousQueueAdmissionIsNotDeliveryAndRecoveryWaitsForCompletedWrite() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val notified = CountDownLatch(1)
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length >= 128 && bytes[offset + 4] == 0.toByte()) {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                }
                super.write(bytes, offset, length)
            }
        }
        val sender = sender(output)
        sender.onSourceHandover = { assertTrue(sender.framesSentTotal > 0); notified.countDown() }
        try {
            sender.armSourceHandover("late-source")
            assertTrue(sender.enqueueSourceH264(csd + idr, 0L) { })
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(notified.await(50, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(notified.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); sender.stop() }
    }
    private fun generation(sender: VideoSender): Long =
        (VideoSender::class.java.getDeclaredField("q4Handover").apply { isAccessible = true }
            .get(sender) as Q4ScreenHandover).sourceGeneration()

    private fun awaitRetirement(sender: VideoSender, old: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (generation(sender) == old && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("source retirement must not wait for a blocked video write", generation(sender) != old)
    }

    @Test fun restartDuringAsyncIdrWriteRejectsOldCompletionAndPreservesNewRecovery() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val notified = CountDownLatch(1)
        val writes = AtomicInteger()
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length >= 128 && bytes[offset + 4] == 0.toByte() && writes.incrementAndGet() == 1) {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                }
                super.write(bytes, offset, length)
            }
        }
        val sender = sender(output)
        val calls = AtomicInteger()
        val oldDelivered = AtomicInteger()
        val newDelivered = CountDownLatch(1)
        sender.onSourceHandover = { calls.incrementAndGet(); notified.countDown() }
        var restart: Thread? = null
        try {
            sender.armSourceHandover("old-source")
            val old = generation(sender)
            assertTrue(sender.enqueueSourceH264(csd + idr, 0L) { oldDelivered.incrementAndGet() })
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            restart = Thread { sender.onSourceRestart("new-source") }.apply { start() }
            awaitRetirement(sender, old)
            release.countDown(); restart.join(3000)
            assertFalse(restart.isAlive)
            assertEquals(0, calls.get())
            assertEquals(0, oldDelivered.get())
            assertTrue(sender.enqueueSourceH264(csd + idr, 0L) { newDelivered.countDown() })
            assertTrue(notified.await(3, TimeUnit.SECONDS))
            assertTrue(newDelivered.await(3, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertEquals(2L, sender.framesSentTotal)
        } finally { release.countDown(); sender.stop(); restart?.join(3000) }
    }

    @Test fun restartRetiresQueuedTicketBeforeBlockedSynchronousWriteCompletes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = AtomicInteger()
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length >= 128 && bytes[offset + 4] == 0.toByte() && writes.incrementAndGet() == 2) {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                }
                super.write(bytes, offset, length)
            }
        }
        val sender = sender(output)
        val events = java.util.concurrent.CopyOnWriteArrayList<Q4ScreenHandover.Ticket>()
        sender.onSourceHandover = { events += it }
        var writing: Thread? = null
        var restart: Thread? = null
        try {
            sender.armSourceHandover("old-source")
            assertTrue(sender.submitSourceH264(csd + idr, true))
            val oldTicket = events.single()
            val old = generation(sender)
            writing = Thread { sender.submitSourceH264(idr, true) }.apply { start() }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            restart = Thread { sender.onSourceRestart("new-source") }.apply { start() }
            awaitRetirement(sender, old)
            assertEquals(Q4ScreenHandover.Result.STALE, sender.recoverSourceHandover(oldTicket,
                { true }, { error("old modes must not execute") }, { error("old RECORD must not execute") }))
            release.countDown(); writing.join(3000); restart.join(3000)
            assertFalse(writing.isAlive); assertFalse(restart.isAlive)
            assertEquals(1, events.size)
            assertTrue(sender.submitSourceH264(csd + idr, true))
            assertEquals(2, events.size)
            assertEquals(Q4ScreenHandover.Result.ACTIVATED, sender.recoverSourceHandover(events.last(),
                { true }, { true }, { true }))
        } finally { release.countDown(); sender.stop(); writing?.join(3000); restart?.join(3000) }
    }

}
