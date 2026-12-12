package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.iap2.CarPlayNowPlaying
import io.github.shaonialife.carptocar.iap2.Iap2Csm
import io.github.shaonialife.carptocar.iap2.Iap2LinkEngine
import io.github.shaonialife.carptocar.iap2.Iap2NowPlaying
import io.github.shaonialife.carptocar.iap2.MfiLengthMemory
import io.github.shaonialife.carptocar.iap2.CommunicationsUpdate
import io.github.shaonialife.carptocar.iap2.Q4CallUpdate
import io.github.shaonialife.carptocar.iap2.Q4LiveCalls
import io.github.shaonialife.carptocar.iap2.Q4PhoneSnapshot
import io.github.shaonialife.carptocar.iap2.Q4PhoneSource
import io.github.shaonialife.carptocar.media.ArtworkRepository
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MIB3 Wi-Fi iAP2 握手（VirtualIap2Link 服务端 × 裸引擎扮演车机客户端）。
 *
 * 时序即 AADisplay 以 Frida 抓到的真机行为：手机 arm（发一次 detect）→ 车机 SYN →
 * 手机 SYN|ACK →（链路 NORMAL）手机 0x1D00 → 车机 0x1D01 → 手机 0x1D02+0xAA00 →
 * （0xAA06 → 0xAA00）→ 0xAA01 → 手机 0xAA02 挑战 **20B** → 车机 0xAA03 → 手机
 * 0xAA05 + 突发 → 车机订阅正在播放（0x5000）→ 手机更新（0x5001）。
 */

/**
 * 按链路帧头拆分（FF5A + u16 长度 + 9B 头）：引擎一次 takeOutput 可能拼多帧，
 * marker（6B，非 FF5A）跳过。
 */
private fun splitLinkFrames(chunk: ByteArray): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    var off = 0
    while (off + 9 <= chunk.size) {
        if (chunk[off] != 0xFF.toByte() || chunk[off + 1] != 0x5A.toByte()) {
            off += 1
            continue
        }
        // 长度字段 = 整帧长度（含 9B 头），非载荷长
        val frameLen = ((chunk[off + 2].toInt() and 0xFF) shl 8) or (chunk[off + 3].toInt() and 0xFF)
        // 帧结构：9B 头（含头校验）+ 载荷 + 1B 尾部载荷校验（len=整帧长度）；
        // 裸 ACK/回显帧无载荷（整帧恰 9B）——跳过而非中断，同块其后的数据帧照常解析
        if (frameLen < 9 || off + frameLen > chunk.size) break
        if (frameLen > 9) out.add(chunk.copyOfRange(off + 9, off + frameLen - 1))
        off += frameLen
    }
    return out
}

class VirtualIap2LinkTest {
    @org.junit.Before fun resetSharedAccessoryDeclaration() {
        io.github.shaonialife.carptocar.iap2.AccessoryDeclaration.reset()
    }

    private class Harness(
        private val legacyFileSession: Boolean = false,
        respondToFirstMarker: Boolean = false,
        log: (String) -> Unit = {},
    ) {
        private var legacySynSent = false
        val controlSent = ArrayList<ByteArray>()
        val allControl = ArrayList<ByteArray>()
        val eventSent = ArrayList<ByteArray>()
        val car = Iap2LinkEngine()
        var nowPlaying: CarPlayNowPlaying? = null
        var authenticationFailures = 0
        var authenticationCompletions = 0
        val link =
            VirtualIap2Link(
                log = log,
                sendEventIap = {
                    eventSent.add(it)
                    true
                },
                sendControlIap = {
                    controlSent.add(it)
                    allControl.add(it)
                },
                // 关闭节拍线程：测试内确定性驱动（无重传干扰）
                alive = { false },
                nowMillis = { clock },
                nowPlayingProvider = { nowPlaying },
                respondToFirstMarker = respondToFirstMarker,
                onAuthenticationFailure = { authenticationFailures++ },
                onAuthenticationComplete = { authenticationCompletions++ },
            )
        var clock = 0L
        var now = 1L

        /** 手动驱动一次节拍：空字节对链路引擎是 no-op，只会跑一遍 drainLocked。 */
        fun tick() = link.onCarBytes(ByteArray(0))

        /** 车机→手机：喂字节并冲刷链路出站。 */
        fun carToLink() {
            val out = car.takeOutput()
            if (legacyFileSession && !legacySynSent && out.isNotEmpty()) {
                // 同一接收端状态机，在线上声明文件 v1；同时修正 SYN 的载荷校验和。
                val marker = Iap2LinkEngine.MARKER
                val offset = if (out.take(marker.size) == marker.toList()) marker.size else 0
                check(out[offset] == 0xff.toByte() && out[offset + 1] == 0x5a.toByte())
                check(out[offset + 4].toInt() and 0x80 != 0)
                check(out[out.size - 4] == 12.toByte() && out[out.size - 3] == 1.toByte() && out[out.size - 2] == 2.toByte())
                out[out.size - 2] = 1
                out[out.size - 1] = (out.last().toInt() + 1).toByte()
                legacySynSent = true
            }
            if (out.isNotEmpty()) link.onCarBytes(out)
        }

        /** 手机→车机：把控制通道出站字节喂回车机引擎。 */
        fun linkToCar() {
            while (controlSent.isNotEmpty()) {
                val batch = controlSent.toList()
                controlSent.clear()
                batch.forEach { car.feed(it, now) }
            }
        }

        fun exchange() {
            carToLink()
            linkToCar()
            now += 600
            clock += 600
            // 车机侧驱动计时器：采纳对端表后按超时机制补裸 ACK（真机行为同此——
            // BT 日志里我们的 SYN|ACK 之后车机立即回 ACK）
            car.advanceTime(now)
            linkToCar()
        }

        fun exchangeUntilNormal(rounds: Int = 8) {
            repeat(rounds) {
                exchange()
                if (car.state == Iap2LinkEngine.State.NORMAL) return
            }
        }

        /** 车机发一条 CSM，返回手机随后经控制通道发出的 CSM 消息号序列。 */
        fun carSends(
            messageId: Int,
            body: ByteArray = ByteArray(0),
        ): List<Int> {
            val before = controlFrames().size
            assertTrue(car.sendControl(Iap2Csm.encode(messageId, body), now))
            exchange()
            val ids = controlFrames().drop(before).map { it.second }
            return ids
        }

        /** 控制通道出站 →（链路帧拆分）→ 完整 CSM 帧字节与其消息号。
         *  每个链路帧载荷恰好一条 CSM：必须逐帧新建 Parser——SYN|ACK 的 LSP 载荷
         *  不是 CSM，共用有状态解析器会污染后续帧的边界。 */
        fun controlFrames(): List<Pair<ByteArray, Int>> {
            val out = ArrayList<Pair<ByteArray, Int>>()
            for (chunk in allControl) {
                splitLinkFrames(chunk).forEach { payload ->
                    Iap2Csm.Parser().offer(payload).forEach { frame ->
                        out.add(payload to frame.messageId)
                    }
                }
            }
            return out
        }

        /** 最近一条指定消息号的完整 CSM 帧字节（Frida 常量逐字节比对用）。 */
        fun lastRawFrameOf(messageId: Int): ByteArray? = controlFrames().lastOrNull { it.second == messageId }?.first

        /** 已发 0xAA02 挑战的长度序列（param 0 长度；多条时按出现顺序）。 */
        fun challengeLengths(): List<Int> =
            controlFrames()
                .filter { it.second == 0xAA02 }
                .map { (raw, _) ->
                    Iap2Csm
                        .parseParams(raw.copyOfRange(6, raw.size))
                        .first()
                        .value.size
                }
    }

    @Test fun artworkSubscriptionTransfersExactBytesAndStopsOnUnsubscribe() {
        artworkTransfer(false)
    }

    @Test fun legacyArtworkSubscriptionTransfersExactBytesAndStopsOnUnsubscribe() {
        artworkTransfer(true)
    }

    private fun ArtworkRepository.loadedArtwork(bytes: ByteArray) =
        source("track", 1) { bytes }.also { source ->
            val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
            while (!source.request().complete && System.nanoTime() < end) Thread.sleep(5)
            assertTrue(source.request().image != null)
        }

    private fun Harness.artworkId(): Byte {
        val media = Iap2Csm.parseParams(lastRawFrameOf(0x5001)!!.drop(6).toByteArray()).single { it.id == 0 }
        return Iap2Csm.parseParams(media.value).single { it.id == 26 }.value.single()
    }

    private fun artworkTransfer(legacy: Boolean) {
        val h = Harness(legacy)
        ArtworkRepository().use { repo ->
            val expected = ByteArray(3000) { it.toByte() }.also {
                it[0] = 0xff.toByte(); it[1] = 0xd8.toByte(); it[2] = 0xff.toByte()
            }
            val source = repo.loadedArtwork(expected)
            try {
                h.link.armMib3(); h.car.start(0); h.exchangeUntilNormal()
                h.carSends(0x1D01, Iap2Csm.string(0, "Audi"))
                h.nowPlaying = CarPlayNowPlaying("song", "artist", "album", 180000, 2, 1000,
                    appName = "player", artworkSource = source)
                h.carSends(0x5000, Iap2Csm.group(0, Iap2Csm.param(26, ByteArray(0))))
                val id = h.artworkId()
                val data = java.io.ByteArrayOutputStream()
                var finished = false
                repeat(16) {
                    while (true) {
                        val event = h.car.pollEvent() ?: break
                        if (event is Iap2LinkEngine.Event.FileTransfer) {
                            val bytes = event.bytes
                            assertEquals(id, bytes[0])
                            if (bytes[1].toInt() == 4) {
                                assertEquals(if (legacy) 10 else 12, bytes.size)
                                assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 1), h.now))
                            } else {
                                data.write(bytes, 2, bytes.size - 2)
                                if (bytes[1].toInt() and 0x40 != 0) {
                                    finished = true
                                    assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 5), h.now))
                                }
                            }
                        }
                    }
                    h.exchange()
                }
                assertTrue(finished)
                org.junit.Assert.assertArrayEquals(expected, data.toByteArray())
                h.carSends(0x5002)
                val count = h.allControl.size
                h.link.pushNowPlaying(); h.link.onCarBytes(ByteArray(0)); h.exchange()
                assertEquals(count, h.allControl.size)
            } finally { h.link.close() }
        }
    }

    @Test fun artworkSuccessIsConsumedBeforePendingWifiRefreshWithoutCancel() {
        val h = Harness(legacyFileSession = true)
        fun onlyFile() = generateSequence { h.car.pollEvent() }
            .filterIsInstance<Iap2LinkEngine.Event.FileTransfer>().single().bytes

        h.link.use {
            ArtworkRepository().use { repo ->
                val source = repo.loadedArtwork(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))
                h.readyForSubscriptions()
                h.nowPlaying = song("无封面")
                h.carSends(0x5000, Iap2Csm.group(0, Iap2Csm.param(26, ByteArray(0))))
                val id = h.artworkId()
                assertEquals(4, onlyFile()[1].toInt())
                assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 1), h.now))
                h.exchange()
                org.junit.Assert.assertArrayEquals(byteArrayOf(id, 0xc0.toByte()), onlyFile())

                // 空图 SUCCESS 和新封面刷新进入同一轮 drain；下一条文件帧应直接是新图 SETUP。
                assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 5), h.now))
                h.nowPlaying = song("新封面").copy(artworkSource = source)
                h.link.pushNowPlaying()
                h.exchange()
                val next = onlyFile()
                assertEquals(4, next[1].toInt())
                assertNotEquals(id, next[0])
                assertEquals(h.artworkId(), next[0])
            }
        }
    }

    @Test fun confirmedEndClearsTextPositionAndCoverOnceOverWifi() {
        val h = Harness(legacyFileSession = true)
        fun files() = generateSequence { h.car.pollEvent() }
            .filterIsInstance<Iap2LinkEngine.Event.FileTransfer>().map { it.bytes }.toList()
        fun refresh() { h.link.pushNowPlaying(); h.tick(); h.exchange() }
        h.link.use {
            ArtworkRepository().use { repo ->
                h.readyForSubscriptions()
                val cover = repo.loadedArtwork(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))
                h.nowPlaying = song("歌曲", 12000).copy(artworkSource = cover)
                h.carSends(0x5000, Iap2Csm.group(0, Iap2Csm.param(26, ByteArray(0))))
                val id = files().single()[0]
                assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 1), h.now))
                h.exchange()
                assertEquals(0xc0.toByte(), files().single()[1])
                assertTrue(h.car.sendFileTransfer(byteArrayOf(id, 5), h.now))
                h.exchange()
                h.nowPlaying = null // 暂不可读
                refresh()
                assertEquals(1, h.controlFrames().count { it.second == 0x5001 })
                assertTrue(files().isEmpty())

                h.nowPlaying = Iap2NowPlaying.IDLE
                refresh()
                val groups = Iap2Csm.parseParams(h.lastRawFrameOf(0x5001)!!.drop(6).toByteArray())
                fun field(group: Int, key: Int) =
                    Iap2Csm.parseParams(groups.single { it.id == group }.value).single { it.id == key }.value
                for (key in listOf(1, 6, 12)) assertEquals(listOf<Byte>(0), field(0, key).toList())
                assertEquals(0, java.nio.ByteBuffer.wrap(field(0, 4)).int)
                assertEquals(0, java.nio.ByteBuffer.wrap(field(1, 1)).int)
                assertEquals(0, field(1, 0).single().toInt())
                val empty = h.artworkId()
                assertNotEquals(id, empty)
                org.junit.Assert.assertArrayEquals(byteArrayOf(empty, 4) + ByteArray(8), files().single())
                assertTrue(h.car.sendFileTransfer(byteArrayOf(empty, 1), h.now))
                h.exchange()
                org.junit.Assert.assertArrayEquals(byteArrayOf(empty, 0xc0.toByte()), files().single())
                assertTrue(h.car.sendFileTransfer(byteArrayOf(empty, 5), h.now))
                h.exchange()
                refresh()
                assertEquals(2, h.controlFrames().count { it.second == 0x5001 })
                assertTrue(files().isEmpty())
            }
        }
    }

    @Test fun stopWhileWaitingForStartSendsCancelOverWifiFileSession() {
        val h = Harness()
        try {
            h.link.armMib3(); h.car.start(0); h.exchangeUntilNormal()
            h.carSends(0x1D01, Iap2Csm.string(0, "Audi"))
            h.nowPlaying = CarPlayNowPlaying("song", "artist", "album", 180000, 2, 1000, appName = "player")
            h.carSends(0x5000, Iap2Csm.group(0, Iap2Csm.param(26, ByteArray(0))))
            val setup = generateSequence { h.car.pollEvent() }.filterIsInstance<Iap2LinkEngine.Event.FileTransfer>().single().bytes
            assertEquals(4, setup[1].toInt())
            h.carSends(0x5002)
            val cancel = generateSequence { h.car.pollEvent() }.filterIsInstance<Iap2LinkEngine.Event.FileTransfer>().single().bytes
            org.junit.Assert.assertArrayEquals(byteArrayOf(setup[0], 2), cancel)
            h.exchange()
            assertTrue(generateSequence { h.car.pollEvent() }.none { it is Iap2LinkEngine.Event.FileTransfer })
        } finally { h.link.close() }
    }

    @Test
    fun mediaCallbackDoesNotWaitForVirtualLinkLock() {
        val h = Harness()
        val field = VirtualIap2Link::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val done = java.util.concurrent.CountDownLatch(1)
        var caller: Thread? = null
        try {
            synchronized(checkNotNull(field.get(h.link))) {
                caller = Thread { repeat(1000) { h.link.pushNowPlaying(newTurn = it == 0) }; done.countDown() }.apply { start() }
                assertTrue(done.await(1, java.util.concurrent.TimeUnit.SECONDS))
            }
        } finally { h.link.close(); caller?.join(3000) }
    }

    @Test
    fun progressPauseSeekStopAndResubscribeUseRealCsmPayloads() {
        val h = Harness()
        try {
            h.link.armMib3()
            h.car.start(0)
            h.exchangeUntilNormal()
            h.carSends(0x1D01, Iap2Csm.string(0, "Audi"))
            h.nowPlaying = CarPlayNowPlaying("song", "artist", null, 180_000, 1, 10_000, appName = "player")
            fun count() = h.controlFrames().count { it.second == 0x5001 }
            fun push() {
                h.link.pushNowPlaying()
                h.link.onCarBytes(ByteArray(0)) // 同步驱动 drain，测试不运行 pacer。
                h.exchange()
            }
            push()
            assertEquals(0, count())
            assertEquals(listOf(0x5001), h.carSends(0x5000))
            var expected = 1
            fun assertPlayback(position: Int, status: Int?) {
                val frame = Iap2Csm.Parser().offer(h.lastRawFrameOf(0x5001)!!).single()
                val playback = Iap2Csm.parseParams(frame.body).single { it.id == 1 }
                val params = Iap2Csm.parseParams(playback.value)
                assertEquals(position, java.nio.ByteBuffer.wrap(params.single { it.id == 1 }.value).int)
                if (status == null) assertEquals(12, frame.body.size)
                else assertEquals(status, params.single { it.id == 0 }.value.single().toInt())
            }
            assertPlayback(10_000, 1)
            for ((position, status) in listOf(11_000 to 1, 11_000 to 2, 5_000 to 2, 5_000 to 1)) {
                val elapsedOnly = h.nowPlaying!!.status == status
                h.nowPlaying = h.nowPlaying!!.copy(elapsedMs = position, status = status)
                push()
                assertEquals(++expected, count())
                assertPlayback(position, if (elapsedOnly) null else status)
                push()
                assertEquals(expected, count())
            }
            h.carSends(0x5002)
            h.nowPlaying = h.nowPlaying!!.copy(elapsedMs = 6_000)
            push()
            assertEquals(expected, count())
            h.carSends(0x5000)
            assertEquals(++expected, count())
            assertPlayback(6_000, 1)
            h.link.close()
            h.nowPlaying = h.nowPlaying!!.copy(elapsedMs = 7_000)
            push()
            assertEquals(expected, count())
        } finally {
            h.link.close()
        }
    }

    @Test
    fun mib3ArmSendsExactlyOneDetectOnControlChannel() {
        val h = Harness()
        h.link.armMib3()
        h.link.armMib3()
        assertEquals(listOf(Iap2LinkEngine.MARKER.toList()), h.controlSent.map { it.toList() })
        assertTrue(h.eventSent.isEmpty())
    }

    @Test
    fun preArmMarkerGetsNoReply() {
        val h = Harness()
        h.link.begin()
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertTrue(h.controlSent.isEmpty())
        assertTrue(h.eventSent.isEmpty())
    }

    @Test
    fun q4FirstCompleteMarkerAfterDetectStartsOneControlRound() {
        val h = Harness(respondToFirstMarker = true)
        val marker = Iap2LinkEngine.MARKER
        h.link.begin()
        h.link.onCarBytes(marker)
        assertTrue(h.controlSent.isEmpty())
        h.link.armMib3()
        h.link.onCarBytes(marker.copyOf(5))
        h.link.onCarBytes(marker + byteArrayOf(0))
        repeat(2) { h.link.onCarBytes(marker.copyOf().apply { this[lastIndex] = 0 }) }
        assertEquals(listOf(marker.toList()), h.controlSent.map { it.toList() })

        h.link.onCarBytes(marker.copyOf())
        assertEquals(2, h.controlSent.size)
        val round = h.controlSent.last()
        assertTrue(round.copyOfRange(0, marker.size).contentEquals(marker))
        assertEquals(0x80, round[marker.size + 4].toInt() and 0xc0)
        h.link.onCarBytes(marker)
        assertEquals(2, h.controlSent.size)
        assertTrue(h.eventSent.isEmpty())

        // 用对端引擎验证完整 SYN 和原会话表能完成协商并启动控制会话。
        h.car.enterNegotiating()
        h.linkToCar()
        h.carToLink()
        assertEquals(Iap2LinkEngine.State.NORMAL, h.car.state)
        assertEquals(listOf(0x1D00), h.controlFrames().map { it.second })
    }

    @Test
    fun q4MarkerDoesNotRestartAnAlreadySynchronizedLink() {
        val h = Harness(respondToFirstMarker = true)
        h.link.armMib3()
        h.car.start(0) // marker 与 SYN 同块到达，直接走原来的响应方路径。
        h.exchangeUntilNormal()
        assertEquals(Iap2LinkEngine.State.NORMAL, h.car.state)
        assertEquals(listOf(0x1D00), h.controlFrames().map { it.second })
        val before = h.allControl.size
        repeat(2) {
            h.clock += VirtualIap2Link.CONTROL_SYN_ROUND_MILLIS
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
        }
        assertEquals(before, h.allControl.size)
    }

    @Test
    fun q4LateMarkerWhileAwaitingFinalAckDoesNotRestartNegotiation() {
        val h = Harness(respondToFirstMarker = true)
        h.link.armMib3()
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        h.car.start(0)
        h.carToLink()
        val echo = h.controlSent.last()
        assertEquals(0xc0, echo[4].toInt() and 0xc0)
        val before = h.controlSent.size
        h.clock += VirtualIap2Link.CONTROL_SYN_ROUND_MILLIS
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertEquals(before, h.controlSent.size)
    }

    @Test
    fun q4FirstMarkerUsesExistingRetryIntervalAndRoundLimit() {
        val h = Harness(respondToFirstMarker = true)
        h.link.armMib3()
        repeat(VirtualIap2Link.MAX_CONTROL_SYN_ROUNDS) { round ->
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
            h.clock += VirtualIap2Link.CONTROL_SYN_ROUND_MILLIS - 1
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
            assertEquals(2 + round, h.controlSent.size)
            h.clock++
        }
        repeat(2) {
            h.link.onCarBytes(Iap2LinkEngine.MARKER)
            h.clock += VirtualIap2Link.CONTROL_SYN_ROUND_MILLIS
        }
        assertEquals(1 + VirtualIap2Link.MAX_CONTROL_SYN_ROUNDS, h.controlSent.size)
    }

    /**
     * Honda HFT（2026-10-20 实测）：车机在事件通道上 1Hz 反复发 marker，说明它卡在
     * 探测态、在等**我们**的会话表。连着第 2 个 marker 起必须升级为「marker + 本表
     * 同步包」，且**只能走控制通道**——出站写在事件通道上车机不读（r6 踩过的坑）。
     */
    @Test
    fun repeatedMarkersUpgradeToControlChannelHandshake() {
        val h = Harness()
        h.link.armMib3()
        val detect = h.controlSent.size
        // 第 1 个：还不判定（MIB3 会再发一次探测重发）
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertEquals("首个 marker 不应额外发字节", detect, h.controlSent.size)
        // 第 2 个：升级为 marker + 同步包
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        val sent = h.controlSent.drop(detect)
        assertTrue("重复 marker 后必须补发协商字节", sent.isNotEmpty())
        val payload = sent.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
        assertTrue(
            "补发的第一批必须含 marker（FF 55）",
            payload.size >= 6 && payload[0] == 0xFF.toByte() && payload[1] == 0x55.toByte(),
        )
        assertTrue(
            "marker 之后必须紧跟 FF5A 会话表（车机等的就是它）",
            payload.size >= 12 && payload[6] == 0xFF.toByte() && payload[7] == 0x5A.toByte(),
        )
        assertTrue(
            "会话表必须带 SYN 位（0x80）",
            (payload[10].toInt() and 0x80) != 0,
        )
        assertTrue("出站绝不能落到事件通道", h.eventSent.isEmpty())
    }

    @Test
    fun fullMib3HandshakeWithBurstAndSubscriptions() {
        val h = Harness()
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        assertEquals(Iap2LinkEngine.State.NORMAL, h.car.state)
        // detect(1) + SYN|ACK + 0x1D00 已走控制通道；车机已收到 0x1D00
        assertTrue(h.controlFrames().map { it.second }.contains(0x1D00))

        // 0x1D01 → 0x1D02 + 0xAA00
        assertEquals(
            listOf(0x1D02, 0xAA00),
            h.carSends(0x1D01, Iap2Csm.string(0, "Audi_MMI_0000") + Iap2Csm.string(1, "AUDI 0000")),
        )

        // 0xAA06（auth serial）→ 再发 0xAA00
        assertEquals(listOf(0xAA00), h.carSends(0xAA06, Iap2Csm.string(0, "serial")))

        // 0xAA01（证书）→ 0xAA02 挑战 20B（本 Q4 构建两条路径固定长度）
        val challengeFrames = h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(0xAA02), challengeFrames)
        val challengeBody =
            h
                .lastRawFrameOf(0xAA02)!!
                .copyOfRange(6, h.lastRawFrameOf(0xAA02)!!.size)
                .let { Iap2Csm.parseParams(it).first() }
        assertEquals(20, challengeBody.value.size)

        // 签名应答后只发送认证成功、会话标识、语言、时间和设备信息。
        assertEquals(
            listOf(0xAA05, 0x4E0C, 0x4E0A, 0x4E0B, 0x4E09),
            h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96))),
        )

        assertEquals(listOf(0x5001), h.carSends(0x5000))
    }

    @Test
    fun nowPlayingIdleReplyIsTheFridaConstantVerbatim() {
        val h = Harness()
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "x"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        h.carSends(0x5000)
        // 逐字节等于 Frida 抓包常量——字段布局只存在于真机行为里，重新编码极易走样
        assertEquals(
            VirtualIap2Link.MIB3_NOW_PLAYING_UPDATE_IDLE.toList(),
            h.lastRawFrameOf(0x5001)!!.toList(),
        )
    }

    @Test
    fun ignoredPhoneListsVehicleAndLocationMessagesLeaveMediaAndNavigationWorking() {
        val logs = mutableListOf<String>()
        val h = Harness(log = logs::add)
        try {
            h.readyForSubscriptions()
            logs.clear()
            assertTrue(h.carSends(0x415A).isEmpty())
            assertTrue(h.carSends(0x415D).isEmpty())
            val fields = Iap2Csm.param(0, byteArrayOf())
            val recentsAndFavorites = Iap2Csm.group(1, fields) + Iap2Csm.group(6, fields)
            assertTrue(h.carSends(0x4170, recentsAndFavorites).isEmpty())
            assertTrue(h.carSends(0xA101, Iap2Csm.u8(6, 1)).isEmpty())
            assertTrue(h.carSends(0xFFFB, Iap2Csm.string(0, "sample")).isEmpty())
            assertTrue("Unexpected logs: $logs", logs.isEmpty())
            assertEquals(listOf(0x5001), h.carSends(0x5000))
            assertEquals(listOf(0x5201), h.carSends(0x5200))
            val guidance = Iap2Csm.Parser().offer(checkNotNull(h.lastRawFrameOf(0x5201))).single()
            assertTrue(guidance.body.isEmpty())
        } finally {
            h.link.close()
        }
    }

    @Test
    fun steeringWheelControlsUseReportedCallIdAndWaitForPhoneState() {
        val logs = mutableListOf<String>()
        val h = Harness(log = logs::add)
        val calls = Q4LiveCalls(emptySet())
        val dispatched = mutableListOf<Q4LiveCalls.Action>()
        lateinit var push: (Q4PhoneSnapshot) -> Unit
        h.link.attachPhoneSource(object : Q4PhoneSource {
            override fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable {
                push = publish
                return AutoCloseable {}
            }

            override fun control(callId: String, answer: Boolean) {
                calls.target(callId, answer)?.let { dispatched.add(it.action) }
            }
        })
        fun state(value: Int) {
            push(Q4PhoneSnapshot(calls = calls.phoneState(value)))
            h.tick()
            h.exchange()
        }
        fun lastId(): String {
            val frame = Iap2Csm.Parser().offer(h.lastRawFrameOf(0x4155)!!).single()
            return Iap2Csm.parseParams(frame.body).single { it.id == 4 }.value.decodeToString().trimEnd('\u0000')
        }
        fun button(id: Int, action: Int, callId: String) {
            assertTrue(h.carSends(id, Iap2Csm.u8(0, action) + Iap2Csm.string(1, callId)).isEmpty())
        }
        try {
            h.readyForSubscriptions()
            h.carSends(0x4154, Iap2Csm.param(2, byteArrayOf()) + Iap2Csm.param(4, byteArrayOf()))
            state(android.telephony.TelephonyManager.CALL_STATE_RINGING)
            val first = lastId()
            button(0x415C, 0, first)
            state(android.telephony.TelephonyManager.CALL_STATE_IDLE)
            state(android.telephony.TelephonyManager.CALL_STATE_RINGING)
            val second = lastId()
            assertNotEquals(first, second)
            button(0x415C, 0, first)
            button(0x415B, 1, second)
            state(android.telephony.TelephonyManager.CALL_STATE_OFFHOOK)
            assertEquals(second, lastId())
            button(0x415B, 1, second)
            button(0x415C, 1, second) // END_ALL 不属于单路电话键
            button(0x415C, 0, "")
            h.carSends(0x415C, Iap2Csm.string(1, second))
            button(0x415C, 0, second)
            h.carSends(0x4156)
            button(0x415C, 0, second)
            assertEquals(listOf(Q4LiveCalls.Action.DECLINE, Q4LiveCalls.Action.ANSWER, Q4LiveCalls.Action.HANG_UP), dispatched)
            assertTrue(logs.none { it.contains(first) || it.contains(second) || it.contains("rx 0x415b ") || it.contains("rx 0x415c ") })
        } finally {
            h.link.close()
        }
    }

    @Test
    fun q4PhoneSubscriptionsSendChangesStopIndependentlyAndRetireOnClose() {
        val logs = mutableListOf<String>()
        val h = Harness(log = logs::add)
        val feeds = mutableListOf<(Q4PhoneSnapshot) -> Unit>()
        var stopped = 0
        h.link.attachPhoneSource(object : Q4PhoneSource {
            override fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable {
                feeds.add(publish)
                return AutoCloseable { stopped++ }
            }
            override fun control(callId: String, answer: Boolean) = error("unexpected control")
        })
        val request = listOf(0, 1, 2, 3, 4, 8, 9, 10, 12)
            .fold(byteArrayOf()) { body, id -> body + Iap2Csm.param(id, byteArrayOf()) }
        val call = Q4CallUpdate(UUID.randomUUID(), Q4CallUpdate.State.RINGING, name = "SampleCaller")
        val radio = CommunicationsUpdate(cellular = true, signalLevel = 3, registration = CommunicationsUpdate.Registration.HOME)
        fun push(vararg calls: Q4CallUpdate, status: CommunicationsUpdate = radio): List<Int> {
            val before = h.controlFrames().size
            feeds.last()(Q4PhoneSnapshot(status, calls.toList()))
            h.tick()
            h.exchange()
            return h.controlFrames().drop(before).map { it.second }
        }
        try {
            h.readyForSubscriptions()
            assertTrue(feeds.isEmpty())
            assertTrue(h.carSends(0x4157, Iap2Csm.param(0, byteArrayOf())).isEmpty())
            assertEquals(listOf(0x4158), push())
            assertTrue(h.carSends(0x4154, request).isEmpty())
            feeds.first()(Q4PhoneSnapshot(radio, listOf(call)))
            assertEquals(listOf(0x4158), push()) // 旧来源迟到的通话不能串入新订阅
            assertEquals(listOf(0x4155), push(call))
            assertTrue(push(call).isEmpty())
            assertEquals(listOf(0x4155), h.carSends(0x4154, request))
            assertEquals(listOf(0x4155, 0x4158), push(call.copy(state = Q4CallUpdate.State.ACTIVE), status = radio.copy(signalLevel = 2)))
            assertTrue(h.carSends(0x4159).isEmpty())
            assertTrue(push(call.copy(name = "长".repeat(30000))).isEmpty())
            assertTrue(logs.any { it.contains("跳过超长 0x4155") })
            assertEquals(listOf(0x4155), push())
            val ended = Iap2Csm.Parser().offer(h.lastRawFrameOf(0x4155)!!).single()
            val fields = Iap2Csm.parseParams(ended.body).associateBy { it.id }
            assertEquals(0, fields.getValue(2).value.single().toInt())
            assertEquals(call.uuid.toString(), fields.getValue(4).value.decodeToString().trimEnd('\u0000'))
            assertTrue(h.carSends(0x4156).isEmpty())
            assertEquals(feeds.size, stopped)
            assertTrue(push(call).isEmpty())
            assertTrue(h.carSends(0x4154, request).isEmpty())
            assertTrue(logs.none { it.contains("SampleCaller") || it.contains(call.uuid.toString()) })
        } finally {
            h.link.close()
        }
        assertEquals(feeds.size, stopped)
    }

    /** 走完 MIB3 识别 + MFi，停在「车机即将订阅」之前。 */
    private fun Harness.readyForSubscriptions() {
        link.armMib3()
        car.start(0)
        exchangeUntilNormal()
        carSends(0x1D01, Iap2Csm.string(0, "Audi") + Iap2Csm.string(1, "MMI"))
        carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
    }

    private fun song(
        title: String,
        elapsedMs: Int = 0,
    ) = CarPlayNowPlaying(
        title = title,
        artist = "歌手",
        album = "专辑",
        durationMs = 180_000,
        status = Iap2NowPlaying.STATUS_PLAYING,
        elapsedMs = elapsedMs,
        appName = "CarLife+",
    )

    /**
     * 真机（vivo Android 17 / 通知监听器晚绑定）复现：车机先订阅 0x5000 拿到空态，
     * 歌名稍后才存在且**再也不会有事件**。旧实现永久停在空态；现在由链路节拍自愈。
     */
    @Test
    fun nowPlayingArrivingAfterSubscriptionIsPushedByPoll() {
        val h = Harness()
        h.readyForSubscriptions()
        assertEquals(listOf(0x5001), h.carSends(0x5000))
        assertEquals(
            VirtualIap2Link.MIB3_NOW_PLAYING_UPDATE_IDLE.toList(),
            h.lastRawFrameOf(0x5001)!!.toList(),
        )

        // 歌名晚到，且不触发任何 MediaSession / CarLife 事件
        h.nowPlaying = song("晚到的歌")
        h.clock += 1_500L
        h.tick()
        val updates = h.controlFrames().filter { it.second == 0x5001 }
        assertEquals("订阅空态 + 周期补推应恰好两条 0x5001", 2, updates.size)
        assertTrue(
            "补推必须是带歌名的真帧而非空态常量：${updates.last().first.size}B",
            String(updates.last().first, Charsets.UTF_8).contains("晚到的歌"),
        )

        // 同曲播放进度变化仍应送达仪表，不能以曲名去重吞掉。
        h.nowPlaying = song("晚到的歌", elapsedMs = 9_000)
        h.clock += 1_500L
        h.tick()
        assertEquals("同曲进度变化应更新", 3, h.controlFrames().count { it.second == 0x5001 })

        // 换歌（逐行歌词写进 title 同理）→ 再推一次
        h.nowPlaying = song("下一首")
        h.clock += 1_500L
        h.tick()
        assertEquals("换歌应再推一次", 4, h.controlFrames().count { it.second == 0x5001 })
    }

    /** 周期补推只在车机订阅过 0x5000 之后生效，避免改变既有会话形态。 */
    @Test
    fun nowPlayingPollRequiresSubscription() {
        val h = Harness()
        h.readyForSubscriptions()
        h.nowPlaying = song("未订阅的歌")
        h.clock += 1_500L * 2
        h.tick()
        assertEquals(
            "车机没订阅 0x5000 时不该主动发 0x5001",
            0,
            h.controlFrames().count { it.second == 0x5001 },
        )

    }

    @Test
    fun coldRejectionRetriesTwentyBytesAndDuplicateReplyIsIgnored() {
        val identity = "ColdCar ColdModel ColdMfr tunnel"
        MfiLengthMemory.recordSuccess(null, identity, 20)
        val h = Harness()
        h.link.armMib3(); h.car.start(0); h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "ColdCar") + Iap2Csm.string(1, "ColdModel") + Iap2Csm.string(2, "ColdMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA04)
        assertEquals(listOf(20, 20), h.challengeLengths())
        val challenges = h.controlFrames().filter { it.second == 0xAA02 }
        assertTrue(challenges[0].first.contentEquals(challenges[1].first))
        assertEquals(20, MfiLengthMemory.load(null, identity).succeeded)
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertTrue(h.link.controlSessionReady)
        val before = h.controlFrames().count { it.second == 0xAA05 }
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertEquals(before, h.controlFrames().count { it.second == 0xAA05 })
        assertEquals(1, h.authenticationCompletions)
        assertEquals(20, MfiLengthMemory.load(null, identity).succeeded)
    }

    @Test
    fun repeatedColdRejectionRetiresTunnelAndIgnoresLateResponse() {
        val identity = "FailCar FailModel FailMfr tunnel"
        MfiLengthMemory.recordSuccess(null, identity, 20)
        val h = Harness()
        h.link.armMib3(); h.car.start(0); h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "FailCar") + Iap2Csm.string(1, "FailModel") + Iap2Csm.string(2, "FailMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.carSends(0xAA04); h.carSends(0xAA04)
        assertEquals(listOf(20, 20), h.challengeLengths())
        assertTrue(!h.link.controlSessionReady)
        assertEquals(1, h.authenticationFailures)
        assertTrue(h.controlFrames().none { it.second == 0xAA05 })
        val before = h.controlFrames().size
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        h.clock += 30_000; h.tick()
        assertEquals(before, h.controlFrames().size)
        assertEquals(MfiLengthMemory.Entry(succeeded = 20), MfiLengthMemory.load(null, identity))
    }

    @Test
    fun coldSilenceStopsAfterTwoTwentyByteSendsWithoutFalseSuccess() {
        val h = Harness()
        h.link.armMib3(); h.car.start(0); h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "TimeoutCar"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        h.clock += 7_000; h.tick()
        h.clock += 7_000; h.tick()
        h.clock += 30_000; h.tick()
        assertEquals(1, h.authenticationFailures)
        assertEquals(listOf(20, 20), h.challengeLengths())
        assertTrue(!h.link.controlSessionReady)
        assertEquals(1, h.authenticationFailures)
        assertTrue(h.controlFrames().none { it.second == 0xAA05 })
    }

    @Test
    fun tunnelMfiStaysTwentyBytesDespiteOldOtherLengthMemory() {
        // 与其它测试不同身份，避免进程内记忆串扰
        val identity = "MemCar MemModel MemMfr tunnel"
        MfiLengthMemory.recordSuccess(null, identity, 32)
        val h = Harness()
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "MemCar") + Iap2Csm.string(1, "MemModel") + Iap2Csm.string(2, "MemMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        // Q4 固定 20B，历史其他长度记忆不参与选择。
        assertEquals(listOf(20), h.challengeLengths())
    }

    @Test
    fun silentChallengeRetriesSameTwentyBytePayloadWithinSession() {
        val h = Harness()
        h.link.armMib3()
        h.car.start(0)
        h.exchangeUntilNormal()
        h.carSends(0x1D01, Iap2Csm.string(0, "SilCar") + Iap2Csm.string(1, "SilMfr"))
        h.carSends(0xAA01, Iap2Csm.param(0, ByteArray(642)))
        assertEquals(listOf(20), h.challengeLengths())
        // 冷启动静默：越过 6s 后只重传同一份 20B，不切换到其他长度。
        h.clock += 7_000
        h.link.onCarBytes(Iap2LinkEngine.MARKER)
        assertEquals(listOf(20, 20), h.challengeLengths())
        val challenges = h.controlFrames().filter { it.second == 0xAA02 }
        assertTrue(challenges[0].first.contentEquals(challenges[1].first))
        // 首次或重传的应答都归属同一逻辑挑战 → 0xAA05 + 突发照常
        val after = h.controlFrames().size
        h.carSends(0xAA03, Iap2Csm.param(0, ByteArray(96)))
        assertTrue(
            "frames=${h.controlFrames().drop(after).map { it.second }}",
            h
                .controlFrames()
                .drop(after)
                .map { it.second }
                .containsAll(listOf(0xAA05, 0x4E0C, 0x4E09)),
        )
    }

    /**
     * 0x6802 取参数：本田 HFT 实测帧 `00 06 00 00 00 03 | 00 05 00 01 04`。
     *
     * param 0 恒为 `00 03`（报告类型），param 1 才是 HID 报文（0x04 = 下一首）。
     * 旧实现取「第一个短参数」→ 永远拿到 00 03 → 位图全 0 → 按键点不出动作。
     */
    @Test
    fun hidReportComesFromParamOneNotParamZero() {
        // 单行书写：ktlint 对该规则要求「多行则一参数一行」，单行更贴近原始帧的可读形式
        val body = byteArrayOf(0x00, 0x06, 0x00, 0x00, 0x00, 0x03, 0x00, 0x05, 0x00, 0x01, 0x04)
        val report = VirtualIap2Link.hidReportFromParams(Iap2Csm.parseParams(body))
        assertEquals(listOf<Byte>(0x04), report?.toList())
    }

    @Test
    fun hidReportFallsBackToLastShortParamWhenOnlyOneGiven() {
        val body = byteArrayOf(0x00, 0x05, 0x00, 0x00, 0x08)
        val report = VirtualIap2Link.hidReportFromParams(Iap2Csm.parseParams(body))
        assertEquals(listOf<Byte>(0x08), report?.toList())
    }
}
