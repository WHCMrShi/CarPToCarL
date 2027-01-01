package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind
import io.github.shaonialife.carptocar.carlife.CarLifeVideoWatchdog.Action
import java.io.ByteArrayInputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class CarLifeVideoWatchdogTest {
    private val budget = ZeroFrameRecoveryBudget()
    private var attached = true
    private fun watch(startedAt: Long = 0L) = CarLifeVideoWatchdog(startedAt) { idle, seen, retries ->
        budget.acquire(idle, seen, retries, attached)
    }

    @Test fun invalidInputAndParametersCannotMaskMissingIdrOrSpendHandshakeTime() {
        val watch = watch(startedAt = 15_000)
        val source = CarLifeVideoFrames()
        val sps = byteArrayOf(0, 0, 1, 0x67, 66, 0, 31, 1)
        val pps = byteArrayOf(0, 0, 1, 0x68, 1)
        val delta = byteArrayOf(0, 0, 1, 0x61, 1)
        val idr = byteArrayOf(0, 0, 1, 0x65, 1)
        for (packet in listOf(idr, sps, pps, delta, idr.copyOf(4))) {
            source.inspect(packet) { _, kind, _ ->
                assertFalse(kind.isPicture)
                assertTrue(watch.accept(kind, 24_999))
            }
        }
        assertEquals(Action.WAIT, watch.tick(24_999, true).action)
        assertEquals(Action.REINIT, watch.tick(25_000, true).action)
        assertTrue(watch.accept(FrameKind.METADATA, 34_999))
        assertEquals(Action.REINIT, watch.tick(35_000, true).action)
        assertTrue(watch.accept(FrameKind.MISSING_REFERENCE, 44_999))
        assertEquals(Action.WAIT, watch.tick(44_999, true).action)
        assertEquals(Action.REBUILD, watch.tick(45_000, true).action)
        assertFalse(watch.accept(FrameKind.IDR, 45_001))
        assertEquals(Action.WAIT, watch.tick(60_000, false).action)
    }

    @Test fun configuredIdrWinsBeforeDeadlineAndTemporaryStallNeverTearsDownAnIntactReader() {
        val watch = watch()
        watch.tick(10_000, true)
        watch.tick(20_000, true)
        assertTrue(watch.accept(FrameKind.IDR, 29_999))
        assertEquals(Action.WAIT, watch.tick(30_000, true).action)
        watch.accept(FrameKind.DELTA, 30_001)
        watch.accept(FrameKind.METADATA, 39_999)
        assertEquals(30_001L, watch.lastPictureAt)
        for (time in listOf(40_001L, 50_001L, 60_001L, 80_001L)) {
            assertEquals(Action.REINIT, watch.tick(time, true).action)
        }
    }

    @Test fun resetLoopsAndUnavailablePortsShareTheContinuousWaitAndBoundedBudget() {
        repeat(3) { round ->
            val watch = watch()
            watch.accept(FrameKind.IDR, 1_000)
            watch.readerEnded(100_000)
            assertEquals(Action.REOPEN, watch.tick(101_000, false).action)
            watch.readerEnded(102_000)
            assertEquals(Action.REOPEN, watch.tick(103_000, false).action)
            watch.accept(FrameKind.DELTA, 129_998)
            assertEquals(-1L, watch.lastPictureAt)
            assertEquals(Action.REOPEN, watch.tick(129_999, false).action)
            val expected = if (round < 2) Action.REBUILD else Action.REOPEN
            assertEquals(expected, watch.tick(130_000, false).action)
        }
    }

    @Test fun portFailuresDoNotDelayEncoderRecoveryOrForceRestartWhileDetached() {
        val watch = watch()
        attached = false
        repeat(12) { assertEquals(Action.REOPEN, watch.tick(it * 1_000L, false).action) }
        assertEquals(Action.REINIT, watch.tick(21_000, true).action)
        assertEquals(Action.REINIT, watch.tick(31_000, true).action)
        attached = true
        assertEquals(Action.REBUILD, watch.tick(32_000, true).action)
    }

    @Test fun aReopenedVideoReaderMustObtainItsOwnParametersAndIdrBeforeReportingVideo() {
        val source = CarLifeSourceEvidence({ 1_000 }, budget)
        val watch = watch()
        val accepted = mutableListOf<FrameKind>()
        var ended = 0
        val hu = CarLifeHuClient(
            log = {}, encoderInitClock = { 1_000 },
            onVideoFrame = { frame, kind, _ ->
                source.frame(frame.size, kind)
                assertEquals(source.hasPicture, watch.lastPictureAt >= 0)
                if (source.hasPicture) accepted += kind
            },
            onVideoReaderEnded = { source.readerEnded(); ended++ },
        )
        val type = CarLifeHuClient::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }.get(hu)
        @Suppress("UNCHECKED_CAST")
        val sockets = field("sockets") as MutableMap<Int, Socket>
        (field("running") as AtomicBoolean).set(true)
        fun read(vararg packets: ByteArray) {
            val wire = packets.fold(byteArrayOf()) { bytes, payload -> bytes + CarLifeProtocol.packStream(1, 0, payload) }
            val socket = object : Socket() {
                override fun getInputStream() = ByteArrayInputStream(wire)
            }
            sockets[CarLifeProtocol.PORT_VIDEO] = socket
            type.getDeclaredMethod("videoReader", Socket::class.java, CarLifeVideoWatchdog::class.java)
                .apply { isAccessible = true }.invoke(hu, socket, watch)
            assertTrue(socket.isClosed)
            assertFalse(source.hasPicture)
            assertTrue(sockets.isEmpty())
        }
        try {
            val sps = byteArrayOf(0, 0, 1, 0x67, 66, 0, 31, 1)
            val pps = byteArrayOf(0, 0, 1, 0x68, 1)
            val idr = byteArrayOf(0, 0, 1, 0x65, 1)
            val delta = byteArrayOf(0, 0, 1, 0x61, 1)
            read(sps, pps, idr, delta)
            read(delta, idr)
            read(sps + pps + idr)
            assertEquals(3, ended)
            assertEquals(listOf(FrameKind.IDR, FrameKind.DELTA, FrameKind.IDR), accepted)
        } finally { hu.stop() }
    }

    @Test fun inputStreamFailureReleasesOnlyTheCurrentSocketAfterQueueCleanup() {
        val type = CarLifeHuClient::class.java
        lateinit var sockets: MutableMap<Int, Socket>
        val port = CarLifeProtocol.PORT_VIDEO
        val owner = Socket()
        var ended = 0
        val hu = CarLifeHuClient(
            log = {}, onVideoFrame = { _, _, _ -> fail() }, encoderInitClock = { 1_000 },
            onVideoReaderEnded = { assertSame(owner, sockets[port]); ended++ },
        )
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }.get(hu)
        @Suppress("UNCHECKED_CAST")
        val current = field("sockets") as MutableMap<Int, Socket>
        sockets = current
        (field("running") as AtomicBoolean).set(true)
        val read = type.getDeclaredMethod("videoReader", Socket::class.java, CarLifeVideoWatchdog::class.java)
            .apply { isAccessible = true }
        try {
            sockets[port] = owner // 未连接的 socket 在获取流时就会失败。
            read.invoke(hu, owner, watch())
            assertTrue(owner.isClosed)
            assertNull(sockets[port])
            val replacement = Socket()
            sockets[port] = replacement
            read.invoke(hu, owner, watch())
            assertEquals(1, ended)
            assertSame(replacement, sockets[port])
            assertFalse(replacement.isClosed)
        } finally { hu.stop() }
    }
}
