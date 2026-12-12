package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspControlLoopbackTest {
    private class Fixture : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val logs = ConcurrentLinkedQueue<String>()
        val client = AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null, listOf("127.0.0.1")),
            { logs.add(it) },
            requestClock = { System.nanoTime() / 1_000_000 },
        )
        val calls = Executors.newFixedThreadPool(2)
        val peer = run {
            check(client.reconnect(2_000))
            server.accept().apply { soTimeout = 3_000 }
        }
        private val input = peer.getInputStream().buffered()

        fun readCSeq(method: String): Int {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = input.read()
                check(byte >= 0) { "unexpected EOF" }
                head.append(byte.toChar())
            }
            val text = head.toString()
            assertTrue(text.startsWith("$method "))
            val length = text.substringAfter("Content-Length: ").substringBefore("\r").toInt()
            assertEquals(length, input.readNBytes(length).size)
            return text.substringAfter("CSeq: ").substringBefore("\r").toInt()
        }

        fun respond(cseq: Int, status: String, marker: String) {
            val text = "RTSP/1.0 $status\r\nCSeq: $cseq\r\nX-Probe: $marker\r\nContent-Length: 0\r\n\r\n"
            peer.getOutputStream().write(text.toByteArray())
        }

        fun assertNoPending() {
            val pending = AirPlayClient::class.java.getDeclaredField("pendingResponses")
            pending.isAccessible = true
            assertTrue((pending.get(client) as Map<*, *>).isEmpty())
        }

        override fun close() {
            client.dispose()
            calls.shutdownNow()
            peer.close()
            server.close()
        }
    }

    @Test fun completedRequestsDoNotAccumulateResponseHeaders() = Fixture().use { f ->
        val records = f.calls.submit<Boolean> { (1..500).all { f.client.record() } }
        for (seq in 1..500) {
            assertEquals(seq, f.readCSeq("RECORD"))
            f.respond(seq, "200 OK", "completed-$seq")
        }
        assertTrue(records.get(3, TimeUnit.SECONDS))
        f.assertNoPending()
        // A separate header map used to retain every reply even after pendingResponses was drained.
        for (field in AirPlayClient::class.java.declaredFields.filter { Map::class.java.isAssignableFrom(it.type) }) {
            field.isAccessible = true
            val map = field.get(f.client) as? Map<*, *> ?: continue
            assertFalse(field.name, map.values.any { it is String && "X-Probe: completed-" in it })
        }
    }

    @Test fun reversedSetupRepliesKeepTheirOwnRejectionHeaders() = Fixture().use { f ->
        val screen = f.calls.submit<Boolean> { f.client.runScreenStream(null, "test") == null }
        val first = f.readCSeq("SETUP")
        val tunnel = f.calls.submit<Boolean> { f.client.runIapTunnel(ByteArray(32)) == null }
        val second = f.readCSeq("SETUP")
        f.respond(second, "403 Forbidden", "tunnel")
        f.respond(first, "400 Bad Request", "screen")
        assertTrue(tunnel.get(3, TimeUnit.SECONDS))
        assertTrue(screen.get(3, TimeUnit.SECONDS))
        assertTrue(f.logs.single { it.startsWith("TUNNEL: SETUP 应答 [RTSP/1.0 403") }.contains("X-Probe: tunnel"))
        assertTrue(f.logs.single { it.startsWith("AIRPLAY: 流协商应答 [RTSP/1.0 400") }.contains("X-Probe: screen"))
        f.assertNoPending()
    }

    @Test fun closeWakesAllPendingRequestsBeforeTheirDeadlines() = Fixture().use { f ->
        val first = f.calls.submit<Boolean> { f.client.record() }
        f.readCSeq("RECORD")
        val second = f.calls.submit<Boolean> { f.client.record() }
        f.readCSeq("RECORD")
        f.client.close()
        assertFalse(first.get(3, TimeUnit.SECONDS))
        assertFalse(second.get(3, TimeUnit.SECONDS))
        f.assertNoPending()
    }
}
