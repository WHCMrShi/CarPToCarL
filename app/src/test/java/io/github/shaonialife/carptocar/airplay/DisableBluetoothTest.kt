package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import io.github.shaonialife.carptocar.util.DeviceIdentity
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DisableBluetoothTest {
    private data class Request(val head: String, val body: Map<*, *>) {
        val cseq = head.substringAfter("CSeq: ").substringBefore("\r").toInt()
    }

    private class Fixture : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val calls = Executors.newSingleThreadExecutor()
        val response = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val client = AirPlayClient(
            Iap2SenderSession.CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null, listOf("127.0.0.1")),
            {
                if (it.startsWith("BT-DISABLE: response")) response.countDown()
                if (it.startsWith("BT-DISABLE: request failed")) failed.countDown()
            },
            requestClock = { System.nanoTime() / 1_000_000 },
        )
        private val peer = run {
            check(client.reconnect(2_000))
            server.accept().apply { soTimeout = 3_000 }
        }
        private val input = peer.getInputStream().buffered()
        val registrations = AtomicInteger()
        @Volatile var source: Any? = Any()
        @Volatile var controlReady = true
        @Volatile var current = true

        fun read(): Request {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = input.read()
                check(byte >= 0)
                head.append(byte.toChar())
            }
            val length = head.toString().substringAfter("Content-Length: ").substringBefore("\r").toInt()
            val body = if (length == 0) emptyMap<String, Any>() else BinaryPlist.parse(input.readNBytes(length)) as Map<*, *>
            return Request(head.toString(), body)
        }

        fun reply(request: Request, status: String = "200 OK", body: ByteArray = byteArrayOf()) {
            val head = "RTSP/1.0 $status\r\nCSeq: ${request.cseq}\r\nContent-Length: ${body.size}\r\n\r\n"
            peer.getOutputStream().write(head.toByteArray() + body)
        }

        fun setup(
            phone: String = "AA:BB:CC:11:22:33",
            receiverIds: List<String>? = listOf("10:20:30:40:50:60"),
        ): AirPlayClient.SetupInfo {
            val result = calls.submit<AirPlayClient.SetupInfo?> { client.runSetup { phone } }
            val setup = read()
            assertTrue(setup.head.startsWith("SETUP /setup "))
            assertEquals(phone, setup.body["deviceID"])
            reply(setup, body = BinaryPlist.encode(mapOf("eventPort" to 7001L)))
            val info = read()
            assertTrue(info.head.startsWith("GET /info "))
            val fields = if (receiverIds == null) emptyMap() else mapOf("bluetoothIDs" to receiverIds)
            reply(info, body = BinaryPlist.encode(fields))
            return checkNotNull(result.get(3, TimeUnit.SECONDS))
        }

        fun arm(setup: AirPlayClient.SetupInfo, record: Boolean = true) {
            client.disableBluetoothAfterActivation(
                setup, record,
                source = { source?.let { captured -> { source === captured } } },
                workCurrent = { current },
                beforeSend = { registrations.incrementAndGet() },
                enabled = true,
                iap2Ready = { controlReady },
            )
        }

        fun assertSilent() {
            peer.soTimeout = 150
            assertThrows(SocketTimeoutException::class.java) { input.read() }
            peer.soTimeout = 3_000
        }

        fun untilCommand(): Request {
            repeat(10) {
                val next = read()
                if (next.head.startsWith("POST /command ")) return next
                assertTrue(next.head.startsWith("POST /feedback "))
                reply(next)
            }
            error("No disableBluetooth on control connection")
        }

        override fun close() {
            client.dispose()
            calls.shutdownNow()
            peer.close()
            server.close()
        }
    }

    @Test fun defaultKeepsFeedbackWithoutBluetoothHandoffForBothStartupOrders() {
        for (carPlayFirst in listOf(false, true)) Fixture().use { f ->
            val setup = f.setup()
            if (carPlayFirst) f.source = null
            f.client.disableBluetoothAfterActivation(
                setup, recordSucceeded = true,
                source = { f.source?.let { captured -> { f.source === captured } } },
                workCurrent = { true },
                beforeSend = { f.registrations.incrementAndGet() },
                iap2Ready = { true },
            )
            f.assertSilent()
            f.client.startFeedbackLoop(100)
            repeat(4) { index ->
                val request = f.read()
                assertTrue(request.head.startsWith("POST /feedback "))
                f.reply(request)
                if (index == 0 && carPlayFirst) f.source = Any()
            }
            assertEquals(0, f.registrations.get())
            assertFalse(f.client.bluetoothDisableAccepted(setup))
        }
    }

    @Test fun sendsOnlyThePhoneSetupIdOnceAndExpiresAcceptanceOnClose() = Fixture().use { f ->
        val phone = "aa:bb:cc:11:22:33"
        val setup = f.setup(phone)
        f.arm(setup)
        val request = f.read()
        assertTrue(request.head.startsWith("POST /command RTSP/1.0\r\n"))
        assertTrue(request.head.contains("Content-Type: application/x-apple-binary-plist"))
        assertEquals(mapOf("type" to "disableBluetooth", "params" to mapOf("deviceID" to phone)), request.body)
        assertFalse(f.client.bluetoothDisableAccepted(setup))
        f.reply(request)
        assertTrue(f.response.await(3, TimeUnit.SECONDS))
        assertTrue(f.client.bluetoothDisableAccepted(setup))
        repeat(3) { f.arm(setup) }
        f.assertSilent()
        assertEquals(1, f.registrations.get())
        f.client.close()
        assertFalse(f.client.bluetoothDisableAccepted(setup))
    }

    @Test fun missingCapabilityPlaceholderOrRejectedRecordCannotSend() = Fixture().use { f ->
        f.arm(f.setup(receiverIds = null))
        f.arm(f.setup(receiverIds = listOf(DeviceIdentity.PLACEHOLDER_MAC, "unknown")))
        f.arm(f.setup(phone = DeviceIdentity.PLACEHOLDER_MAC))
        f.arm(f.setup(), record = false)
        f.assertSilent()
        assertEquals(0, f.registrations.get())
    }

    @Test fun feedbackHandlesBothStartupOrdersAndCannotAcceptTheCommand() {
        for (carPlayFirst in listOf(true, false)) Fixture().use { f ->
            val setup = f.setup()
            if (carPlayFirst) f.source = null else f.controlReady = false
            f.arm(setup)
            f.assertSilent()
            f.client.startFeedbackLoop(100)
            val first = f.read()
            assertTrue(first.head.startsWith("POST /feedback "))
            f.reply(first)
            assertEquals(0, f.registrations.get())
            f.source = Any()
            f.controlReady = true
            val command = f.untilCommand()
            assertEquals("disableBluetooth", command.body["type"])
            val feedback = f.read()
            assertTrue(feedback.head.startsWith("POST /feedback "))
            f.reply(feedback)
            f.reply(command, "422 Expected 200")
            assertTrue(f.response.await(3, TimeUnit.SECONDS))
            assertFalse(f.client.bluetoothDisableAccepted(setup))
            f.arm(setup)
            repeat(2) {
                val next = f.read()
                assertTrue(next.head.startsWith("POST /feedback "))
                f.reply(next)
            }
            assertEquals(1, f.registrations.get())
        }
    }

    @Test fun queuedSourceReplacementControlLossOrCancellationDoesNotSpendTheAttempt() {
        val changes = listOf<Fixture.() -> Unit>({ source = Any() }, { controlReady = false }, { current = false })
        for (change in changes) Fixture().use { f ->
            val setup = f.setup()
            val lock = AirPlayClient::class.java.getDeclaredField("rtspWriteLock").apply { isAccessible = true }.get(f.client)
            synchronized(checkNotNull(lock)) {
                f.arm(setup)
                f.change()
            }
            f.assertSilent()
            assertEquals(0, f.registrations.get())
            f.controlReady = true
            f.current = true
            f.client.startFeedbackLoop(100)
            f.reply(f.untilCommand())
            assertTrue(f.response.await(3, TimeUnit.SECONDS))
            assertTrue(f.client.bluetoothDisableAccepted(setup))
            assertEquals(1, f.registrations.get())
        }
    }

    @Test fun lateResponseAndOldActivationCannotCrossSetupOnSameSocket() = Fixture().use { f ->
        val old = f.setup()
        f.arm(old)
        val command = f.read()
        val replacement = f.setup("AA:BB:CC:44:55:66")
        f.reply(command)
        f.arm(old)
        f.assertSilent()
        assertFalse(f.client.bluetoothDisableAccepted(old))
        assertFalse(f.client.bluetoothDisableAccepted(replacement))
        f.arm(replacement)
        val next = f.read()
        assertEquals(mapOf("deviceID" to "AA:BB:CC:44:55:66"), next.body["params"])
        f.reply(next)
        assertTrue(f.response.await(3, TimeUnit.SECONDS))
        assertTrue(f.client.bluetoothDisableAccepted(replacement))
        assertFalse(f.client.bluetoothDisableAccepted(old))
    }

    @Test fun missingResponseTimesOutWithoutRetry() = Fixture().use { f ->
        val setup = f.setup()
        f.arm(setup)
        val command = f.read()
        assertTrue(f.failed.await(13, TimeUnit.SECONDS))
        f.reply(command)
        f.arm(setup)
        f.assertSilent()
        assertFalse(f.client.bluetoothDisableAccepted(setup))
        assertEquals(1, f.registrations.get())
    }
}
