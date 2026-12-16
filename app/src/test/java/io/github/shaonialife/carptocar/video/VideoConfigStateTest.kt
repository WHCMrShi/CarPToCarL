package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoConfigStateTest {
    private val sps = byteArrayOf(0,0,0,1,0x67,66,0,30,1)
    private val pps = byteArrayOf(0,0,0,1,0x68,1)
    private val idr = byteArrayOf(0,0,0,1,0x65,1)
    private val pFrame = byteArrayOf(0, 0, 0, 1, 0x61, 1)
    private class Output : ByteArrayOutputStream() {
        var configs = 0
        var fail = false
        var onFlush: (() -> Unit)? = null
        override fun write(bytes: ByteArray, off: Int, len: Int) {
            if (len >= 128 && bytes[off + 4] == 1.toByte()) {
                if (fail) throw IOException("config write")
                configs++
            }
            super.write(bytes, off, len)
        }
        override fun flush() { onFlush?.invoke() }
    }
    private fun sender(
        out: Output,
        withStats: Boolean = true,
        log: (String) -> Unit = {},
        queueClockNs: () -> Long = System::nanoTime,
        clock: () -> Long = { 1_000L },
    ): VideoSender {
        val s = VideoSender(
            "127.0.0.1", 5000, StreamFrameCipher.ChaCha(ByteArray(32)), 1412, 654,
            log = log, uptimeMillis = clock, keepAliveWithStats = withStats,
        )
        val socket = object : java.net.Socket() { override fun getOutputStream() = out }
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(s,socket)
        assertTrue(s.startPassthrough(queueClockNs))
        return s
    }
    private fun field(s: VideoSender, name: String): Any? =
        VideoSender::class.java.getDeclaredField(name).apply { isAccessible = true }.get(s)
    private fun idleTick(s: VideoSender, out: Output) {
        for (method in listOf("maybeSendKeepAlive", "maybeResendIdleFrame")) {
            VideoSender::class.java.getDeclaredMethod(method, java.io.OutputStream::class.java)
                .apply { isAccessible = true }.invoke(s, out)
        }
    }
    private fun config(s: VideoSender, bytes: ByteArray, out: Output) {
        VideoSender::class.java.getDeclaredMethod("sendConfigFromNals", List::class.java, java.io.OutputStream::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(s,AnnexBNals.split(bytes),out,"test",true)
    }
    @Test fun missingPpsWithoutActiveConfigDoesNotDeliverOrReplaceTheIdleFrame() {
        val out = Output()
        var now = 1_000L
        val s = sender(out) { now }
        try {
            assertFalse(s.submitSourceH264(sps + idr, true))
            assertFalse(s.isVideoFlowing)
            assertEquals(0, out.size())
            assertEquals(0L, s.framesSentTotal)
            assertNull(field(s, "lastIdrNals"))
            assertTrue(s.submitSourceH264(sps + pps + idr, true))
            val lastIdr = field(s, "lastIdrNals")
            val size = out.size()
            now += 100
            val changed = sps.copyOf().also { it[it.lastIndex] = 2 }
            assertFalse(s.submitSourceH264(changed + idr, true))
            assertEquals(size, out.size())
            assertEquals(1L, s.framesSentTotal)
            assertEquals(1_000L, field(s, "lastFrameAtMs"))
            assertTrue(s.isVideoFlowing)
            assertSame(lastIdr, field(s, "lastIdrNals"))
        } finally { s.stop() }
    }

    @Test fun configuredSenderAcceptsPFramesBareIdrsAndUnchangedSpsWithoutPps() {
        val out = Output()
        val s = sender(out)
        try {
            s.seedCsd(sps + pps)
            assertTrue(s.submitSourceH264(idr, true))
            assertTrue(s.submitSourceH264(byteArrayOf(0, 0, 0, 1, 0x61, 1), false))
            assertTrue(s.submitSourceH264(sps + idr, true))
            assertTrue(s.submitSourceH264(idr, true))
            assertEquals(1, out.configs)
            assertEquals(4L, s.framesSentTotal)
        } finally { s.stop() }
    }

    @Test fun parameterSetsAloneCanChangeConfigWithoutBecomingAnIdlePicture() {
        val out = Output()
        val s = sender(out)
        try {
            assertTrue(s.submitSourceH264(sps + pps + idr, true))
            val changed = sps.copyOf().also { it[it.lastIndex] = 2 }
            assertFalse(s.submitSourceH264(changed + pps, true))
            assertEquals(2, out.configs)
            assertEquals(1L, s.framesSentTotal)
            assertNull(field(s, "lastIdrNals"))
            assertTrue(s.submitSourceH264(idr, true))
            assertEquals(2L, s.framesSentTotal)
        } finally { s.stop() }
    }

    @Test fun aSlowConfigCannotExtendCacheFreshnessOrOpenTheDeltaGate() {
        val now = java.util.concurrent.atomic.AtomicLong()
        val configWritten = CountDownLatch(1)
        val fresh = CountDownLatch(1)
        val out = Output()
        val s = sender(out, queueClockNs = now::get)
        try {
            out.onFlush = {
                if (out.configs == 1) {
                    out.onFlush = null
                    now.set(31_000_000L)
                    configWritten.countDown()
                }
            }
            assertTrue(s.enqueueSourceGop(listOf(sps + pps + idr, pFrame), 220) { fail("expired picture") })
            assertTrue(configWritten.await(2, TimeUnit.SECONDS))
            synchronized(requireNotNull(field(s, "submissionLock"))) {
                assertEquals(0L, s.framesSentTotal)
                assertFalse(s.enqueueSourceH264(pFrame, 1, false) {})
            }
            assertTrue(s.enqueueSourceH264(sps + pps + idr, 2, true) { fresh.countDown() })
            assertTrue(fresh.await(2, TimeUnit.SECONDS))
            assertEquals(1L, s.framesSentTotal)
        } finally { s.stop() }
    }

    @Test fun queuedIdrWithoutConfigNeverCallsDelivered() {
        val s = sender(Output())
        val complete = sps + pps + idr
        val written = CountDownLatch(1)
        val sizes = mutableListOf<Int>()
        val delivered: (Int) -> Unit = { size ->
            sizes += size
            if (size == complete.size) written.countDown()
        }
        try {
            assertTrue(s.enqueueSourceH264(sps + idr, 0, delivered))
            assertTrue(s.enqueueSourceH264(complete, 1, delivered))
            assertTrue(written.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(complete.size), sizes)
            assertEquals(1L, s.framesSentTotal)
        } finally { s.stop() }
    }

    @Test fun retiringDuringFrameFlushCountsTheWriteButRejectsSourceDelivery() {
        val out = Output()
        val s = sender(out)
        try {
            assertTrue(s.submitSourceH264(sps + pps + idr, true))
            val lastIdr = field(s, "lastIdrNals")
            out.onFlush = { out.onFlush = null; s.onSourceRestart("during-frame") }
            assertFalse(s.submitSourceH264(idr, true))
            assertEquals(2L, s.framesSentTotal)
            assertSame(lastIdr, field(s, "lastIdrNals"))
            assertTrue(s.submitSourceH264(sps + pps + idr, true))
        } finally { s.stop() }
    }

    @Test fun idleResendCountsWrittenNoticeButNotASkipAfterRestart() {
        val out = Output()
        var now = 1_000L
        val s = sender(out) { now }
        val resend = VideoSender::class.java.getDeclaredMethod("maybeResendIdleFrame", java.io.OutputStream::class.java)
            .apply { isAccessible = true }
        try {
            synchronized(requireNotNull(field(s, "submissionLock"))) {
                assertTrue(s.pushNotice(listOf("waiting")) { _, _, _ -> NoticeFrameEncoder.NoticeFrame(sps + pps, idr) })
                assertNull(field(s, "cachedCsd"))
                now += 1_100
                resend.invoke(s, out)
                assertEquals(1L, field(s, "idleResendCount"))
                s.onSourceRestart("new-source")
                now += 1_100
                resend.invoke(s, out)
                assertEquals(1L, field(s, "idleResendCount"))
                assertEquals(2L, s.framesSentTotal)
            }
        } finally { s.stop() }
    }

    @Test fun q4KeepsNoticeAndLatestIdrButDoesNotReplayAnOlderPictureOverSourceVideo() {
        var now = 1_000L
        val out = Output()
        val s = sender(out) { now }
        try {
            synchronized(requireNotNull(field(s, "submissionLock"))) {
                assertTrue(s.pushNotice(listOf("waiting")) { _, _, _ -> NoticeFrameEncoder.NoticeFrame(sps + pps, idr) })
                now += 1_100
                idleTick(s, out)
                assertEquals(2L, s.framesSentTotal)
                assertTrue(s.submitSourceH264(sps + pps + idr, true))
                assertTrue(s.submitSourceH264(pFrame, false))
                repeat(2) {
                    val before = out.size()
                    now += 1_100
                    idleTick(s, out)
                    val wire = out.toByteArray()
                    assertEquals(5, wire[before + 4].toInt())
                    assertTrue(wire.size > before + 128)
                    assertEquals(4L, s.framesSentTotal)
                }
                assertTrue(s.submitSourceH264(pFrame, false))
                s.onSourceRestart("new-source")
                assertFalse(s.submitSourceH264(pFrame, false))
                assertTrue(s.submitSourceH264(sps + pps + idr, true))
                now += 1_100
                idleTick(s, out)
                assertEquals(7L, s.framesSentTotal)
                // CarLife 的回放缓存可能把 SPS 开头的非 IDR 也标为关键帧。
                assertTrue(s.submitSourceH264(sps + pps + pFrame, true))
                now += 1_100
                idleTick(s, out)
                assertEquals(8L, s.framesSentTotal)
            }
        } finally { s.stop() }
    }

    @Test fun emptyKeepAliveDoesNotRetireTheIdleIdr() {
        var now = 1_000L
        val out = Output()
        val s = sender(out, withStats = false) { now }
        try {
            synchronized(requireNotNull(field(s, "submissionLock"))) {
                assertTrue(s.submitSourceH264(sps + pps + idr, true))
                assertTrue(s.submitSourceH264(pFrame, false))
                now += 1_100
                idleTick(s, out)
                assertEquals(3L, s.framesSentTotal)
            }
        } finally { s.stop() }
    }

    @Test fun sourceSpsLevelMismatchIsReportedOnceWithoutChangingAvcc() {
        // Baseline 3.0，89×41 宏块，裁掉右侧 12 像素和下方 2 像素。
        val sourceSps = byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 30, -12, 2, -56, 41, -13, -46)
        val logs = mutableListOf<String>()
        val out = Output()
        val s = sender(out, log = { logs += it })
        try {
            assertTrue(s.submitSourceH264(sourceSps + pps + idr, true))
            s.onSourceRestart("new-source")
            assertTrue(s.submitSourceH264(sourceSps + pps + idr, true))
            val warning = logs.single { it.contains("MaxFS=") }
            assertTrue(warning.contains("1412x654") && warning.contains("3649") && warning.contains("MaxFS=1620"))
            val wire = out.toByteArray()
            assertEquals(30, wire[128 + 3].toInt())
            assertArrayEquals(sourceSps.copyOfRange(4, sourceSps.size), wire.copyOfRange(136, 136 + sourceSps.size - 4))
        } finally { s.stop() }
    }

    @Test fun repeatedIdenticalParameterSetsOnlyWriteOneConfig() {
        val out = Output(); val s = sender(out)
        try {
            repeat(10) { assertTrue(s.submitSourceH264(sps+pps+idr,true)) }
            assertEquals(1,out.configs)
            assertNotNull(field(s,"cachedCsd"))
        } finally { s.stop() }
    }
    @Test fun changedSpsOrPpsWritesNewConfiguration() {
        val out = Output(); val s = sender(out)
        try {
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            val newPps = pps.copyOf().also { it[it.lastIndex]=2 }
            assertTrue(s.submitSourceH264(sps+newPps+idr,true))
            val newSps = sps.copyOf().also { it[it.lastIndex]=2 }
            assertTrue(s.submitSourceH264(newSps+newPps+idr,true))
            assertEquals(3,out.configs)
        } finally { s.stop() }
    }
    @Test fun configurationFailureDoesNotCommitFingerprintOrCache() {
        val out = Output(); val s = sender(out)
        try {
            out.fail = true
            assertFalse(s.submitSourceH264(sps + pps + idr, true))
            assertNull(field(s,"sentSps")); assertNull(field(s,"sentPps"))
            assertNull(field(s,"cachedCsd")); assertEquals(false,field(s,"configSent"))
            assertFalse(s.isRunning)
            out.fail = false
            assertFalse(s.submitSourceH264(sps + pps + idr, true))
            assertEquals(0, out.configs)
        } finally { s.stop() }
    }
    @Test fun newConfigInvalidatesOldIdleIdrAndOwnsInputBytes() {
        val out = Output(); val s = sender(out)
        try {
            val data=sps+pps+idr
            assertTrue(s.submitSourceH264(data,true))
            assertNotNull(field(s,"lastIdrNals"))
            data.fill(0)
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            assertEquals(1,out.configs)
            config(s,sps+pps,out)
            assertNull(field(s,"lastIdrNals"))
        } finally { s.stop() }
    }
    @Test fun sourceRetirementDuringFlushCannotPublishOldConfigState() {
        val out = Output(); val s = sender(out)
        try {
            out.onFlush = { out.onFlush=null; s.onSourceRestart("during-config") }
            config(s,sps+pps,out)
            assertNull(field(s,"sentSps")); assertNull(field(s,"cachedCsd"))
            assertEquals(false,field(s,"configSent"))
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            assertEquals(2,out.configs)
        } finally { s.stop() }
    }
    @Test fun newHuCannotReusePreviousConfigButCanSeedItsOwnForBareIdr() {
        val out = Output(); val s = sender(out)
        try {
            assertTrue(s.submitSourceH264(sps + pps + idr, true))
            s.onSourceRestart("new HU")
            assertFalse(s.submitSourceH264(idr, true))
            assertEquals(1, out.configs)
            s.seedCsd(sps + pps)
            assertTrue(s.submitSourceH264(idr, true))
            assertEquals(2, out.configs)
        } finally { s.stop() }
    }

    @Test fun sourceRestartStillResendsConfigForIdenticalParameters() {
        val out = Output(); val s = sender(out)
        try {
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            s.onSourceRestart("test")
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            assertEquals(2,out.configs)
        } finally { s.stop() }
    }
}
