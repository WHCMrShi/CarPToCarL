package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeSourceEvidenceTest {
    private val budget = ZeroFrameRecoveryBudget()

    @Test
    fun onlyConfiguredIdrCanStartAReaderAndRestoreRecoveryBudget() {
        val source = CarLifeSourceEvidence({ 100L }, budget)
        fun restart() = budget.acquire(30_000, false, 2, true)
        repeat(2) { assertTrue(restart()) }
        for (kind in FrameKind.entries.filter { it != FrameKind.IDR }) {
            assertFalse(source.frame(128, kind))
            assertFalse(source.hasPicture)
            assertNull(source.lease { true })
            assertFalse(restart())
        }
        assertTrue(source.frame(128, FrameKind.IDR))
        val lease = source.lease { true }!!
        assertTrue(restart())
        source.readerEnded()
        assertFalse(lease())
        assertFalse(source.frame(128, FrameKind.DELTA))
        assertNull(source.lease { true })
        assertTrue(source.frame(128, FrameKind.IDR))
        assertFalse(lease())
        assertNotNull(source.lease { true })
        repeat(2) { assertTrue(restart()) }
        source.retire()
        assertFalse(source.frame(128, FrameKind.IDR))
        assertFalse(restart())
    }

    @Test
    fun parameterPacketsCannotRefreshPictureAge() {
        var now = 0L
        val source = CarLifeSourceEvidence({ now }, budget)
        source.frame(512, FrameKind.IDR)
        val lease = source.lease { true }!!
        now = 10_000
        source.frame(128, FrameKind.METADATA)
        assertFalse(lease())
        source.frame(128, FrameKind.DELTA)
        assertTrue(lease())
    }

    @Test
    fun `CarPlay first waits for a configured CarLife IDR`() {
        val source = CarLifeSourceEvidence({ 0L }, budget)
        assertNull(source.lease { true })
        source.frame(0, FrameKind.IDR)
        assertNull(source.lease { true })
        source.frame(128, FrameKind.IDR)
        assertNotNull(source.lease { true })
    }

    @Test
    fun `CarLife first can qualify after source adoption and projection attachment`() {
        var attached = false
        val source = CarLifeSourceEvidence({ 100L }, budget)
        source.frame(128, FrameKind.IDR)
        assertNull(source.lease { attached })
        attached = true
        assertTrue(source.lease { attached }!!.invoke())
    }

    @Test
    fun `same source lease follows fresh frames instead of freezing initial timestamp`() {
        var now = 100L
        val source = CarLifeSourceEvidence({ now }, budget)
        source.frame(128, FrameKind.IDR)
        val lease = source.lease { true }!!
        now = 10_099
        assertTrue(lease())
        now = 10_100
        assertFalse(lease())
        source.frame(128, FrameKind.IDR)
        assertTrue(lease())
        now = 10_099 // A backwards clock is not fresh evidence.
        assertFalse(lease())
    }

    @Test
    fun `late old source frames cannot qualify replacement source`() {
        var now = 100L
        val old = CarLifeSourceEvidence({ now }, budget)
        var current = old
        old.frame(128, FrameKind.IDR)
        val lease = old.lease { current === old }!!
        val replacement = CarLifeSourceEvidence({ now }, budget)
        current = replacement
        now = 200
        old.frame(128, FrameKind.IDR)
        assertFalse(lease())
        assertNull(replacement.lease { current === replacement })
        replacement.frame(128, FrameKind.IDR)
        assertNotNull(replacement.lease { current === replacement })
    }

    @Test
    fun `queued lease rechecks live HU and current projection before handoff`() {
        val source = CarLifeSourceEvidence({ 100L }, budget)
        val projection = ProjectionOwner<Any>()
        val owner = Any()
        var huRunning = true
        projection.bind(owner)
        source.frame(128, FrameKind.IDR)
        val lease = source.lease { huRunning && projection.isCurrent(owner) }!!
        huRunning = false
        assertFalse(lease())
        huRunning = true
        projection.bind(Any())
        assertFalse(lease())
        projection.clear()
        assertFalse(lease())
    }

    @Test
    fun `retirement during frame publication cannot revive a stopped source`() {
        val clockEntered = CountDownLatch(1)
        val releaseClock = CountDownLatch(1)
        val source = CarLifeSourceEvidence({
            clockEntered.countDown()
            check(releaseClock.await(2, TimeUnit.SECONDS))
            100L
        }, budget)
        val frameThread = Thread { source.frame(128, FrameKind.IDR) }
        frameThread.start()
        try {
            assertTrue(clockEntered.await(2, TimeUnit.SECONDS))
            source.retire()
        } finally {
            releaseClock.countDown()
            frameThread.join(2_000)
        }
        assertFalse(frameThread.isAlive)
        assertNull(source.lease { true })
        source.frame(128, FrameKind.IDR)
        assertNull(source.lease { true })
    }

    @Test
    fun `retirement while queued invalidates captured lease`() {
        val source = CarLifeSourceEvidence({ 100L }, budget)
        source.frame(128, FrameKind.IDR)
        val lease = source.lease { true }!!
        source.retire()
        assertFalse(lease())
        source.frame(128, FrameKind.IDR)
        assertFalse(lease())
    }
}
