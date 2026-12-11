package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.iap2.Iap2Csm
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession.CarPlayEndpoint
import io.github.shaonialife.carptocar.net.AirPlayPortSource
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

class AirPlayConnectionDiagnosticsTest {
    @Test fun type130TunnelSilentlySkipsIgnoredMessagesInFragmentedAndMixedPackages() {
        val logs = mutableListOf<String>()
        val endpoint = CarPlayEndpoint("test", "", 0, 0, 7000, null, null, null, listOf("127.0.0.1"))
        val client = AirPlayClient(endpoint, logs::add)
        try {
            Socket().use { socket ->
                val tunnel = client.IapTunnelClient(socket, ByteArray(32))
                val parse = tunnel.javaClass.getDeclaredMethod("parsePackages", ByteArray::class.java)
                    .apply { isAccessible = true }
                fun receive(body: ByteArray) {
                    val packet = ByteBuffer.allocate(32 + body.size)
                    packet.putInt(packet.capacity())
                    packet.position(16)
                    packet.put("comm".encodeToByteArray())
                    packet.position(32)
                    packet.put(body)
                    parse.invoke(tunnel, packet.array())
                }
                val phone = Iap2Csm.encode(0x4171, byteArrayOf(0x12, 0x34, 0x56))
                repeat(24) { receive(phone) }
                val location = Iap2Csm.encode(0xFFFB, byteArrayOf(0x40, 0x40, 0x12))
                receive(location.copyOfRange(0, 7))
                assertTrue(logs.isEmpty())
                receive(location.copyOfRange(7, location.size) + Iap2Csm.encode(0x6802, byteArrayOf(0x78)) + Iap2Csm.encode(0xA101))
                val line = logs.single()
                assertTrue(line.contains("msg #1 id=0x6802"))
                assertTrue(line.endsWith("hex=78"))
            }
        } finally {
            client.dispose()
        }
    }

    private fun connect(client: AirPlayClient): Boolean = AirPlayClient::class.java
        .getDeclaredMethod("ensureConnected", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(client, 1000) as Boolean

    @Test fun successfulSocketReportsActualPortAndItsSource() {
        ServerSocket(0).use { server ->
            val logs = mutableListOf<String>()
            val endpoint = CarPlayEndpoint("test", "", 0, 0, server.localPort, null, null, null,
                listOf("127.0.0.1"), airPlayPortSource = AirPlayPortSource.MDNS)
            val client = AirPlayClient(endpoint, logs::add)
            try {
                assertTrue(connect(client))
                server.accept().use {
                    assertTrue(logs.any { it.contains(":${server.localPort}") && it.contains("portSource=MDNS") })
                }
            } finally { client.dispose() }
        }
    }

    @Test fun refusedSocketReportsCandidateWithoutClaimingWholeServiceIsAbsent() {
        val port = ServerSocket(0).use { it.localPort }
        val logs = mutableListOf<String>()
        val endpoint = CarPlayEndpoint("test", "", 0, 0, port, null, null, null,
            listOf("127.0.0.1"), airPlayPortSource = AirPlayPortSource.FALLBACK)
        val client = AirPlayClient(endpoint, logs::add)
        try {
            assertFalse(connect(client))
            assertTrue(logs.any { it.contains("tcp-failed") && it.contains("port=$port") &&
                it.contains("portSource=FALLBACK") && it.contains("type=ConnectException") })
        } finally { client.dispose() }
    }
}
