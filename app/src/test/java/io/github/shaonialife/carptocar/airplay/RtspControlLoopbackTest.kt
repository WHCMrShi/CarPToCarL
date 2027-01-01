package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.activateScreen
import io.github.shaonialife.carptocar.airplay.AirPlayClient.RecordResult
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspControlLoopbackTest {
    private class Fixture(requestClock: () -> Long = { System.nanoTime() / 1_000_000 }) : AutoCloseable {
        @Volatile var navigating = false
        @Volatile var onLog: ((String) -> Unit)? = null
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val logs = ConcurrentLinkedQueue<String>()
        val feedbackExit = CountDownLatch(1)
        val client = AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null, listOf("127.0.0.1")),
            {
                logs.add(it)
                if (it.startsWith("CONNECT-DIAG: feedback ended")) feedbackExit.countDown()
                onLog?.invoke(it)
            },
            requestClock = requestClock,
            navigationSource = { navigating },
        )
        val calls = Executors.newFixedThreadPool(2)
        val peer = run {
            check(client.reconnect(2_000))
            server.accept().apply { soTimeout = 3_000 }
        }
        private val input = peer.getInputStream().buffered()

        fun controlSocket(): Socket =
            field("socket") as Socket

        fun field(name: String): Any? =
            AirPlayClient::class.java.getDeclaredField(name).apply { isAccessible = true }.get(client)

        fun reconnect(): Socket {
            check(client.reconnect(2_000))
            return server.accept().apply { soTimeout = 3_000 }
        }

        fun readCSeq(method: String, input: InputStream = this.input, onBody: (ByteArray) -> Unit = {}): Int {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = input.read()
                check(byte >= 0) { "unexpected EOF" }
                head.append(byte.toChar())
            }
            val text = head.toString()
            assertTrue(text.startsWith("$method "))
            val length = text.substringAfter("Content-Length: ").substringBefore("\r").toInt()
            val body = input.readNBytes(length)
            assertEquals(length, body.size)
            onBody(body)
            return text.substringAfter("CSeq: ").substringBefore("\r").toInt()
        }

        fun respond(cseq: Int, status: String, marker: String, body: ByteArray = byteArrayOf()) {
            val text = "RTSP/1.0 $status\r\nCSeq: $cseq\r\nX-Probe: $marker\r\nContent-Length: ${body.size}\r\n\r\n"
            peer.getOutputStream().write(text.toByteArray() + body)
        }

        fun negotiateScreen(secret: ByteArray? = null): AirPlayClient.ScreenStreamInfo {
            val setup = calls.submit<AirPlayClient.ScreenStreamInfo?> { client.runScreenStream(secret, "display") }
            val id = acceptScreen(7100)
            return checkNotNull(setup.get(3, TimeUnit.SECONDS)).also { assertEquals(id, it.streamConnectionId) }
        }

        fun acceptScreen(port: Long): Long {
            var id = 0L
            val seq = readCSeq("SETUP /") { body ->
                val root = BinaryPlist.parse(body) as Map<*, *>
                val stream = (root["streams"] as List<*>).single() as Map<*, *>
                assertEquals(110L, stream["type"])
                assertEquals("display", stream["uuid"])
                id = stream["streamConnectionID"] as Long
                assertTrue(id > 0)
            }
            val screen = mapOf("type" to 110L, "streamConnectionID" to id, "dataPort" to port)
            respond(seq, "200 OK", "screen", BinaryPlist.encode(mapOf("streams" to listOf(screen))))
            return id
        }

        fun readScreenTeardown(): Int = readCSeq("TEARDOWN /") { body ->
            assertEquals(mapOf("streams" to listOf(mapOf("type" to 110L))), BinaryPlist.parse(body))
        }

        fun assertFeedbackStillWorks() {
            client.startFeedbackLoop()
            respond(readCSeq("POST /feedback"), "200 OK", "live")
            assertTrue(client.controlConnectionAlive)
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

    @Test fun navigationUsesFirstModesWhenAlreadyActiveAndPushesOnlyLaterChanges() {
        for (carLifeFirst in listOf(true, false)) Fixture().use { f ->
            f.navigating = carLifeFirst
            fun readOwner(expected: Long) {
                val seq = f.readCSeq("POST") { body ->
                    val command = BinaryPlist.parse(body) as Map<*, *>
                    assertEquals("modesChanged", command["type"])
                    val params = command["params"] as Map<*, *>
                    val apps = (params["appStates"] as List<*>).filterIsInstance<Map<*, *>>()
                    assertEquals(expected, apps.single { it["appStateID"] == 3L }["entity"])
                }
                f.respond(seq, "200 OK", "navigation")
            }
            f.client.onNavigationChanged()
            val first = f.calls.submit<Boolean> { f.client.assertModes() }
            readOwner(if (carLifeFirst) 1L else 0L)
            assertTrue(first.get(3, TimeUnit.SECONDS))
            if (!carLifeFirst) {
                f.navigating = true
                f.client.onNavigationChanged()
                readOwner(1L)
            }
            f.client.onNavigationChanged()
            f.navigating = false
            f.client.onNavigationChanged()
            readOwner(0L)
        }
    }

    @Test fun lateControlRefreshesModesAndOnlyRetriesARejectedScreen() {
        for (initialAccepted in listOf(true, false)) Fixture().use { f ->
            val result = f.calls.submit<Boolean> {
                activateScreen(
                    controlReadyAtStart = false,
                    record = { f.client.record(it) },
                    awaitControl = { true },
                    assertModes = { f.client.assertModes() },
                    declareInput = {},
                )
            }
            f.respond(f.readCSeq("RECORD /"), if (initialAccepted) "200 OK" else "455 Not Ready", "initial")
            val modes = f.readCSeq("POST /command") {
                assertEquals("modesChanged", (BinaryPlist.parse(it) as Map<*, *>)["type"])
            }
            f.respond(modes, "200 OK", "modes")
            if (!initialAccepted) f.respond(f.readCSeq("RECORD /"), "200 OK", "iap2-ready")
            assertTrue(result.get(3, TimeUnit.SECONDS))
            f.assertFeedbackStillWorks()
        }
    }

    @Test fun missingRecordResponseDoesNotResendOrTreatALateSuccessAsAnotherReply() = Fixture().use { f ->
        val result = f.calls.submit<Boolean> {
            activateScreen(
                controlReadyAtStart = false,
                record = { f.client.record(it, timeoutMillis = 100) },
                awaitControl = { true },
                assertModes = { error("unconfirmed activation") },
                declareInput = { error("unconfirmed activation") },
            )
        }
        val original = f.readCSeq("RECORD /")
        assertFalse(result.get(3, TimeUnit.SECONDS))
        f.assertNoPending()
        f.respond(original, "200 OK", "late")
        f.assertFeedbackStillWorks()
    }

    @Test fun completedRequestsDoNotAccumulateResponseHeaders() = Fixture().use { f ->
        val records = f.calls.submit<Boolean> { (1..500).all { f.client.record() == RecordResult.ACCEPTED } }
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
        val other = f.calls.submit<Boolean> { f.client.runScreenStream(null, "other") == null }
        val second = f.readCSeq("SETUP")
        f.respond(second, "403 Forbidden", "other")
        f.respond(first, "400 Bad Request", "screen")
        assertTrue(other.get(3, TimeUnit.SECONDS))
        assertTrue(screen.get(3, TimeUnit.SECONDS))
        assertTrue(f.logs.single { it.startsWith("AIRPLAY: 流协商应答 [RTSP/1.0 403") }.contains("X-Probe: other"))
        assertTrue(f.logs.single { it.startsWith("AIRPLAY: 流协商应答 [RTSP/1.0 400") }.contains("X-Probe: screen"))
        f.assertNoPending()
    }

    @Test fun onlyFailedScreenIsReplacedOnItsOriginalControlSocket() = Fixture().use { f ->
        val owner = f.controlSocket()
        val key = ByteArray(32)
        val old = f.negotiateScreen(key)
        val recovery = f.calls.submit<AirPlayClient.ScreenStreamInfo?> {
            f.client.recoverScreenStream(old, key, "display") { true }
        }
        val teardown = f.readScreenTeardown()
        assertNull(f.client.recoverScreenStream(old, key, "display") { true })
        f.respond(teardown, "200 OK", "released")
        val newId = f.acceptScreen(7200)
        val next = checkNotNull(recovery.get(3, TimeUnit.SECONDS))
        assertTrue(newId != old.streamConnectionId)
        assertEquals(newId, next.streamConnectionId)
        assertEquals(7200, next.dataPort)
        val newKey = (next.cipher as StreamFrameCipher.ChaCha).key
        assertTrue(newKey.contentEquals(AirPlayStreamKeys.chachaStreamKey(key, newId)))
        assertFalse(newKey.contentEquals((old.cipher as StreamFrameCipher.ChaCha).key))
        assertTrue(f.controlSocket() === owner)
        assertNull(f.client.recoverScreenStream(old, key, "display") { true })
        f.assertFeedbackStillWorks() // No RECORD or other control command in between.
    }

    @Test fun ambiguousOrRejectedScreenRecoveryNeverRetriesOrClosesControl() {
        for (stage in listOf("TEARDOWN", "SETUP")) for (timeout in listOf(false, true)) Fixture().use { f ->
            val old = f.negotiateScreen()
            val recovery = f.calls.submit<AirPlayClient.ScreenStreamInfo?> {
                f.client.recoverScreenStream(old, null, "display", timeoutMillis = 250) { true }
            }
            var seq = f.readScreenTeardown()
            if (stage == "SETUP") {
                f.respond(seq, "200 OK", "released")
                seq = f.readCSeq("SETUP /")
            }
            if (!timeout) f.respond(seq, "455 Not 200", "rejected")
            assertNull(recovery.get(3, TimeUnit.SECONDS))
            if (timeout) f.respond(seq, "200 OK", "late")
            assertNull(f.client.recoverScreenStream(old, null, "display") { true })
            f.assertNoPending()
            f.assertFeedbackStillWorks()
        }
    }

    @Test fun cancelledScreenRecoveryCannotSendSetupOrTearDownAReplacement() = Fixture().use { f ->
        val old = f.negotiateScreen()
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val recovery = f.calls.submit<AirPlayClient.ScreenStreamInfo?> {
            f.client.recoverScreenStream(old, null, "display", current = current::get)
        }
        val seq = f.readScreenTeardown()
        current.set(false)
        f.respond(seq, "200 OK", "released")
        assertNull(recovery.get(3, TimeUnit.SECONDS))
        f.assertFeedbackStillWorks()
        f.client.close()
        f.reconnect().use { replacement ->
            assertNull(f.client.recoverScreenStream(old, null, "display") { true })
            f.client.startFeedbackLoop()
            assertTrue(f.readCSeq("POST /feedback", replacement.getInputStream().buffered()) > 0)
        }
    }

    @Test fun q4DeclaresInputModeOncePerPhaseUsingTheFirstValidDevice() = Fixture().use { f ->
        ServerSocket(0, 1, f.peer.localAddress).use { events ->
            val setup = AirPlayClient.SetupInfo(events.localPort, 0, null, emptyList(), displayUuid = null)
            assertTrue(f.client.connectEventChannel(null, setup))
            events.accept().use { peer ->
                peer.soTimeout = 2_000
                val input = peer.getInputStream().buffered()
                f.client.declareInputMode(emptyList())
                f.client.declareInputMode(listOf("", "0", "1"))
                f.client.declareInputMode(listOf("2", "3"))
                for (uuid in listOf("0", "2")) {
                    f.readCSeq("POST /command", input) { body ->
                        val command = BinaryPlist.parse(body) as Map<*, *>
                        assertEquals("hidSetInputMode", command["type"])
                        assertEquals(mapOf("hidInputMode" to 0L, "uuid" to uuid), command["params"])
                    }
                }
            }
        }
    }

    @Test fun q4PcmUsesFixedFormatsWithoutReceiverNameOrCapabilityLookup() = Fixture().use { f ->
        val negotiation = f.calls.submit {
            val secret = ByteArray(32)
            val main = checkNotNull(f.client.setupQ4MediaAudio(secret))
            assertEquals(7070, main.dataPort)
            assertEquals(0, main.controlPort)
            assertEquals(80L, main.latencyMs)
            val nav = checkNotNull(f.client.setupQ4AlternateAudio(secret))
            assertEquals(7071, nav.dataPort)
            assertEquals(80L, nav.latencyMs)
            assertTrue(f.client.record() == RecordResult.ACCEPTED)
        }
        for (type in listOf(100L, 101L)) {
            var connectionId = 0L
            val cseq = f.readCSeq("SETUP") { body ->
                val request = BinaryPlist.parse(body) as Map<*, *>
                val stream = (request["streams"] as List<*>).single() as Map<*, *>
                connectionId = stream["streamConnectionID"] as Long
                assertTrue(connectionId > 0)
                assertEquals(type, stream["type"])
                assertEquals(80L, stream["audioLatencyMs"])
                assertEquals(if (type == 100L) 0x8000L else 0x4000L, stream["audioFormat"])
                if (type == 100L) {
                    assertEquals("media", stream["audioType"])
                    assertEquals(352L, stream["spf"])
                    assertEquals(false, stream["supportsHighAccuracyTimestamps"])
                    assertEquals(false, stream["input"])
                } else {
                    assertFalse(stream.containsKey("audioType"))
                    assertFalse(stream.containsKey("spf"))
                }
            }
            val reply = mapOf("type" to type, "streamConnectionID" to connectionId, "dataPort" to 6970L + type)
            f.respond(cseq, "200 OK", "pcm", BinaryPlist.encode(mapOf("streams" to listOf(reply))))
        }
        f.respond(f.readCSeq("RECORD"), "200 OK", "activation")
        negotiation.get(3, TimeUnit.SECONDS)
        f.assertNoPending()
    }

    @Test fun rejectedMainAndMismatchedAlternateDoNotRetryOrSelectAnotherProfile() = Fixture().use { f ->
        val result = f.calls.submit {
            check(f.client.setupQ4MediaAudio(ByteArray(32)) == null)
            check(f.client.setupQ4AlternateAudio(ByteArray(32)) == null)
            assertTrue(f.client.record() == RecordResult.ACCEPTED)
        }
        f.respond(f.readCSeq("SETUP"), "400 Bad Request", "main")
        val wrongId = mapOf("type" to 101L, "streamConnectionID" to 0L, "dataPort" to 7071L)
        f.respond(f.readCSeq("SETUP"), "200 OK", "alt", BinaryPlist.encode(mapOf("streams" to listOf(wrongId))))
        f.respond(f.readCSeq("RECORD"), "200 OK", "still-open")
        result.get(3, TimeUnit.SECONDS)
        assertTrue(f.client.navigationUnavailableReason!!.contains("未匹配"))
        f.assertNoPending()
    }

    @Test fun closingDuringTheLastFeedbackReplyAlwaysDrainsPendingRequests() {
        repeat(16) {
            Fixture().use { f ->
                f.client.startFeedbackLoop()
                f.respond(f.readCSeq("POST /feedback"), "200 OK", "last")
                f.client.dispose()
                f.assertNoPending()
            }
        }
    }

    @Test fun closeWakesAllPendingRequestsBeforeTheirDeadlines() = Fixture().use { f ->
        val first = f.calls.submit<Boolean> { f.client.record() == RecordResult.ACCEPTED }
        f.readCSeq("RECORD")
        val second = f.calls.submit<Boolean> { f.client.record() == RecordResult.ACCEPTED }
        f.readCSeq("RECORD")
        f.client.close()
        assertFalse(first.get(3, TimeUnit.SECONDS))
        assertFalse(second.get(3, TimeUnit.SECONDS))
        f.assertNoPending()
    }

    @Test fun endpointAnnouncementsNeverCloseAnIdleOrBusyControlConnection() = Fixture().use { f ->
        val owner = f.controlSocket()
        val endpoint = f.client.currentEndpoint
        assertTrue(f.client.updateEndpoint(endpoint.copy(airPlayPort = 7001), "idle"))
        assertTrue(f.client.controlConnectionAlive)
        val response = f.calls.submit<Boolean> { f.client.record() == RecordResult.ACCEPTED }
        val seq = f.readCSeq("RECORD /")
        assertTrue(f.client.updateEndpoint(endpoint.copy(airPlayPort = 7002), "busy"))
        f.respond(seq, "200 OK", "recorded")
        assertTrue(response.get(3, TimeUnit.SECONDS))
        assertTrue(f.controlSocket() === owner)
        assertEquals(7002, f.client.currentEndpoint.airPlayPort)
    }

    @Test fun isolatedFeedbackTimeoutRecoversOnTheSameSocket() = Fixture().use { f ->
        val owner = f.controlSocket()
        val reasons = ConcurrentLinkedQueue<String>()
        f.client.onControlTerminated = { reasons.add(it) }
        f.client.startFeedbackLoop(intervalMillis = 250)
        val seq = f.readCSeq("POST /feedback")
        val retry = f.readCSeq("POST /feedback")
        assertEquals(seq + 1, retry)
        f.respond(seq, "410 Gone", "late")
        f.respond(retry, "200 OK", "recovered")
        assertEquals(retry + 1, f.readCSeq("POST /feedback"))
        assertFalse(f.logs.any { it.contains("feedback #1 [RTSP/1.0 410") })
        assertTrue(f.logs.any { it.contains("feedback #1 [RTSP/1.0 200 OK]") })
        assertTrue(f.controlSocket() === owner)
        assertTrue(reasons.isEmpty())
    }

    @Test fun consecutiveLateRepliesKeepControlAliveWithoutCompletingTheNextRequest() = Fixture().use { f ->
        val owner = f.controlSocket()
        f.client.startFeedbackLoop(intervalMillis = 200)
        var previous = f.readCSeq("POST /feedback")
        repeat(3) {
            val next = f.readCSeq("POST /feedback")
            f.respond(previous, "410 Gone", "late")
            previous = next
        }
        f.respond(previous, "200 OK", "current")
        assertEquals(previous + 1, f.readCSeq("POST /feedback"))
        assertTrue(f.controlSocket() === owner)
        assertTrue(f.logs.any { it.contains("feedback #1 [RTSP/1.0 200 OK]") })
        assertFalse(f.logs.any { it.contains("feedback #1 [RTSP/1.0 410") })
    }

    @Test fun feedbackWriteFailureReportsStageWithoutLoggingExceptionText() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        val ended = CountDownLatch(1)
        f.client.onControlTerminated = { reasons.add(it); ended.countDown() }
        f.controlSocket().shutdownOutput()
        f.client.startFeedbackLoop()
        assertTrue(f.feedbackExit.await(3, TimeUnit.SECONDS))
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        val diagnostic = f.logs.single { it.startsWith("CONNECT-DIAG: feedback ended") }
        assertTrue(diagnostic.contains("stage=WRITE error=SocketException"))
        assertFalse(diagnostic.contains("shutdown", ignoreCase = true))
        assertEquals(listOf("feedback-write-failed"), reasons.toList())
        assertFalse(f.client.controlConnectionAlive)
        f.assertNoPending()
    }

    // Run the request clock at 20x so the missing replies span more than 10 seconds of phone time.
    @Test fun unansweredFeedbackStaysOnOneSocketAndOnlyPeerEofRetiresIt() = Fixture { System.nanoTime() / 50_000 }.use { f ->
        val reports = ConcurrentLinkedQueue<Pair<String, Boolean>>()
        val ended = CountDownLatch(1)
        val locks = listOf("connectionLock", "closeLock", "rtspWriteLock").map { requireNotNull(f.field(it)) }
        f.client.onControlTerminated = { reason ->
            reports.add(reason to locks.any { Thread.holdsLock(it) })
            ended.countDown()
        }
        val owner = f.controlSocket()
        val started = System.nanoTime()
        repeat(2) { f.client.startFeedbackLoop(intervalMillis = 100) }
        val first = f.readCSeq("POST /feedback")
        val reader = f.field("readerThread") as Thread
        val pending = f.field("pendingResponses") as Map<*, *>
        for (i in 1..10) {
            assertEquals(first + i, f.readCSeq("POST /feedback"))
            assertTrue(pending.size <= 1)
        }
        assertTrue(System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1))
        assertTrue(f.controlSocket() === owner)
        assertTrue(reports.isEmpty())
        assertFalse(f.logs.any { it.contains("feedback retrying") })
        f.peer.shutdownOutput()
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        reader.join(3_000)
        assertEquals(listOf("control-reader-eof" to false), reports.toList())
        assertFalse(f.client.controlConnectionAlive)
        f.assertNoPending()
    }

    @Test fun missingFeedbackDoesNotBlockRecordOnTheSameControlSocket() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        f.client.onControlTerminated = { reasons.add(it) }
        f.client.startFeedbackLoop(intervalMillis = 200)
        f.readCSeq("POST /feedback")
        f.readCSeq("POST /feedback")
        val record = f.calls.submit<Boolean> { f.client.record() == RecordResult.ACCEPTED }
        f.respond(f.readCSeq("RECORD"), "200 OK", "live-control")
        assertTrue(record.get(3, TimeUnit.SECONDS))
        f.readCSeq("POST /feedback")
        f.respond(f.readCSeq("POST /feedback"), "200 OK", "feedback-recovered")
        f.readCSeq("POST /feedback")
        assertTrue(f.client.controlConnectionAlive)
        assertTrue(reasons.isEmpty())
    }

    @Test fun cancellationAndPeerEofDoNotProduceSpuriousFeedbackFailures() {
        for (eof in listOf(false, true)) Fixture().use { f ->
            val existing = Thread.getAllStackTraces().keys
            val reasons = ConcurrentLinkedQueue<String>()
            f.client.onControlTerminated = { reasons.add(it) }
            f.client.startFeedbackLoop()
            f.readCSeq("POST /feedback")
            val worker = Thread.getAllStackTraces().keys.single { it.name == "airplay-feedback" && it !in existing }
            val reader = f.field("readerThread") as Thread
            val owner = System.identityHashCode(f.controlSocket())
            if (eof) f.peer.shutdownOutput() else f.client.dispose()
            worker.join(3_000)
            reader.join(3_000)
            assertFalse(worker.isAlive)
            assertEquals(eof, f.logs.any { it.contains("control-reader ended reason=EOF") && it.contains("owner=$owner") })
            assertFalse(f.logs.any { it.contains("feedback ended") })
            assertEquals(if (eof) listOf("control-reader-eof") else emptyList<String>(), reasons.toList())
        }
    }

    @Test fun readerIOExceptionNotifiesOnceWithoutWaitingForFeedbackTimeout() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        val ended = CountDownLatch(1)
        f.client.onControlTerminated = {
            reasons.add(it)
            ended.countDown()
        }
        f.controlSocket().soTimeout = 350
        f.client.startFeedbackLoop()
        f.readCSeq("POST /feedback")
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertEquals(listOf("control-reader-io"), reasons.toList())
        assertFalse(f.client.controlConnectionAlive)
        assertFalse(f.logs.any { it.contains("feedback ended") })
        f.assertNoPending()
    }

    @Test fun readerEofBeforeFeedbackRetiresControlWithoutNotifyingSessionOwner() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        f.client.onControlTerminated = { reasons.add(it) }
        val record = f.calls.submit<Boolean> { f.client.record() == RecordResult.ACCEPTED }
        f.readCSeq("RECORD")
        val reader = f.field("readerThread") as Thread
        f.peer.shutdownOutput()
        assertFalse(record.get(3, TimeUnit.SECONDS))
        reader.join(3_000)
        assertFalse(reader.isAlive)
        assertFalse(f.client.controlConnectionAlive)
        assertTrue(reasons.isEmpty())
    }

    @Test fun staleReaderTerminationCannotRetireReplacement() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        val observedEof = CountDownLatch(1)
        val gate = Any()
        f.client.onControlTerminated = { reasons.add(it) }
        f.onLog = { log ->
            if (log.startsWith("CONNECT-DIAG: control-reader ended reason=EOF")) {
                observedEof.countDown()
                synchronized(gate) { Unit }
            }
        }
        f.client.startFeedbackLoop()
        f.readCSeq("POST /feedback")
        val oldReader = f.field("readerThread") as Thread
        val replacement = synchronized(gate) {
            f.peer.shutdownOutput()
            assertTrue(observedEof.await(3, TimeUnit.SECONDS))
            f.client.close()
            f.reconnect()
        }
        replacement.use {
            f.client.startFeedbackLoop()
            f.readCSeq("POST /feedback", it.getInputStream().buffered())
            oldReader.join(3_000)
            assertFalse(oldReader.isAlive)
            assertTrue(f.client.controlConnectionAlive)
            assertTrue(reasons.isEmpty())
        }
    }

    @Test fun feedbackWaitingForWriteCannotSendAfterItsConnectionIsRetired() = Fixture().use { f ->
        val reasons = ConcurrentLinkedQueue<String>()
        f.client.onControlTerminated = { reasons.add(it) }
        val existing = Thread.getAllStackTraces().keys
        val closing = f.calls.submit<Unit> {
            // Starting the reader is blocked behind the same lock as writing requests.
            waitUntil { Thread.getAllStackTraces().keys.any { it.name == "airplay-feedback" && it !in existing && it.state == Thread.State.BLOCKED } }
            f.client.close()
        }
        synchronized(requireNotNull(f.field("rtspWriteLock"))) {
            f.client.startFeedbackLoop()
            waitUntil { !f.client.controlConnectionAlive }
        }
        closing.get(3, TimeUnit.SECONDS)
        try {
            assertEquals(-1, f.peer.getInputStream().read())
        } catch (_: SocketException) {
            // A retired socket can also end with RST.
        }
        f.reconnect().use {
            f.client.startFeedbackLoop()
            assertEquals(1, f.readCSeq("POST /feedback", it.getInputStream().buffered()))
            assertTrue(reasons.isEmpty())
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition())
    }
}
