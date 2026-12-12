package io.github.shaonialife.carptocar.video

import io.github.shaonialife.carptocar.airplay.StreamFrameCipher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoConfigStateTest {
    private val sps = byteArrayOf(0,0,0,1,0x67,66,0,30,1)
    private val pps = byteArrayOf(0,0,0,1,0x68,1)
    private val idr = byteArrayOf(0,0,0,1,0x65,1)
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
    private fun sender(out: Output, clock: () -> Long = { 1_000L }): VideoSender {
        val s = VideoSender("127.0.0.1", 5000, StreamFrameCipher.ChaCha(ByteArray(32)),1412,654,log={},uptimeMillis=clock)
        val socket = object : java.net.Socket() { override fun getOutputStream() = out }
        VideoSender::class.java.getDeclaredField("socket").apply { isAccessible = true }.set(s,socket)
        assertTrue(s.startPassthrough())
        return s
    }
    private fun field(s: VideoSender, name: String): Any? =
        VideoSender::class.java.getDeclaredField(name).apply { isAccessible = true }.get(s)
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
            try { config(s,sps+pps,out); fail("write should fail") }
            catch (error: InvocationTargetException) { assertTrue(error.cause is IOException) }
            assertNull(field(s,"sentSps")); assertNull(field(s,"sentPps"))
            assertNull(field(s,"cachedCsd")); assertEquals(false,field(s,"configSent"))
            out.fail=false
            assertTrue(s.submitSourceH264(sps+pps+idr,true))
            assertEquals(1,out.configs)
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
