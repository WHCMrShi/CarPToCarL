package io.github.shaonialife.carptocar.carlife

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CarLifeTouchRecoveryTest {
    /** 只模拟握手完成状态，避免启动 Android 时钟/真实固定端口；生产故障回调和 stop 原样执行。 */
    private fun connectedClient(log: (String) -> Unit = {}): CarLifeHuClient {
        val client = CarLifeHuClient(log = { if (it.contains("已停止本轮连接")) log(it) }, onVideoFrame = { _, _, _ -> })
        client.connectTouch = { throw IOException("local reconnect unavailable") }
        val field = CarLifeHuClient::class.java.getDeclaredField("running")
        field.isAccessible = true
        (field.get(client) as AtomicBoolean).set(true)
        return client
    }

    private class RecordingOutput : OutputStream() {
        val frames = LinkedBlockingQueue<ByteArray>()

        override fun write(value: Int) {
            error("expected frame write")
        }

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            frames.add(bytes.copyOfRange(offset, offset + length))
        }

        fun next(): ByteArray = checkNotNull(frames.poll(3, TimeUnit.SECONDS))
    }

    private fun publishClient(hu: CarLifeHuClient?) {
        CarLifeHijack::class.java.getDeclaredMethod("setClient", CarLifeHuClient::class.java)
            .apply { isAccessible = true }.invoke(CarLifeHijack, hu)
    }

    private fun withTouchInput(block: (CarLifeHijack, RecordingOutput, Long) -> Unit) {
        val hijack = CarLifeHijack
        fun field(name: String) = hijack.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val running = field("running").get(hijack) as AtomicBoolean
        val previousWidth = field("viewW").getInt(hijack)
        val previousHeight = field("viewH").getInt(hijack)
        check(!running.get() && field("client").get(hijack) == null)
        val hu = connectedClient()
        val out = RecordingOutput()
        try {
            hu.startTouchForwarding(out)
            running.set(true)
            publishClient(hu)
            hijack.setViewSize(1412, 654)
            block(hijack, out, hijack.beginTouchInput())
        } finally {
            running.set(false)
            publishClient(null)
            hijack.setViewSize(previousWidth, previousHeight)
            hu.stop()
        }
    }

    @Test fun eventReaderCanDeliverWhileVideoMonitorIsHeldAndRetirementStillOrdersInput() = withTouchInput { hijack, out, old ->
        fun expect(service: Int, x: Int, y: Int) {
            assertArrayEquals(
                CarLifeProtocol.packCommand(service, CarLifeProtocol.touchPoint(x, y)),
                out.next(),
            )
        }

        val reader = Executors.newSingleThreadExecutor()
        try {
            // 与同步 attach 使用相同监视器。释放前必须由另一线程完成手势并经真实发送队列写出。
            synchronized(hijack) {
                reader.submit {
                    assertTrue(hijack.handleTouch(0, 10, 20, true, old))
                    assertTrue(hijack.handleTouch(0, 30, 40, true, old))
                    assertTrue(hijack.handleTouch(0, 0, 0, false, old))
                }.get(3, TimeUnit.SECONDS)
                expect(CarLifeProtocol.TOUCH_DOWN, 10, 20)
                expect(CarLifeProtocol.TOUCH_MOVE, 30, 40)
                expect(CarLifeProtocol.TOUCH_UP, 0, 0)
            }

            hijack.handleTouch(0, 50, 60, true, old)
            expect(CarLifeProtocol.TOUCH_DOWN, 50, 60)
            val fresh = hijack.beginTouchInput()
            hijack.handleTouch(0, 70, 80, true, old)
            hijack.handleTouch(0, 90, 100, true, fresh)
            hijack.handleTouch(0, 90, 100, false, fresh)
            expect(CarLifeProtocol.TOUCH_UP, 50, 60)
            expect(CarLifeProtocol.TOUCH_DOWN, 90, 100)
            expect(CarLifeProtocol.TOUCH_UP, 90, 100)
        } finally {
            reader.shutdownNow()
            reader.awaitTermination(3, TimeUnit.SECONDS)
        }
    }

    @Test fun heldPrimaryDoesNotBecomeClickOnReplacementSource() = checkSourceChange(releaseDuringGap = false)

    @Test fun releaseInSourceGapAllowsFirstClickOnReplacement() = checkSourceChange(releaseDuringGap = true)

    private fun checkSourceChange(releaseDuringGap: Boolean) = withTouchInput { hijack, oldOut, token ->
        val replacement = connectedClient()
        val nextOut = RecordingOutput()
        fun point(service: Int, x: Int) = CarLifeProtocol.packCommand(service, CarLifeProtocol.touchPoint(x, 20))
        try {
            hijack.handleTouch(0, 10, 20, true, token)
            assertArrayEquals(point(CarLifeProtocol.TOUCH_DOWN, 10), oldOut.next())
            publishClient(null)
            // 次槽的空占位及旧 reader 的 UP 不能提前放行主指。
            hijack.handleTouch(1, 0, 0, false, token)
            hijack.handleTouch(0, 0, 0, false, token + 1)
            if (releaseDuringGap) hijack.handleTouch(0, 0, 0, false, token)

            replacement.startTouchForwarding(nextOut)
            publishClient(replacement)
            if (!releaseDuringGap) {
                hijack.handleTouch(0, 30, 20, true, token)
                hijack.handleTouch(0, 30, 20, false, token)
            }
            hijack.handleTouch(0, 50, 20, true, token)
            hijack.handleTouch(0, 50, 20, false, token)
            assertArrayEquals(point(CarLifeProtocol.TOUCH_DOWN, 50), nextOut.next())
            assertArrayEquals(point(CarLifeProtocol.TOUCH_UP, 50), nextOut.next())
        } finally {
            replacement.stop()
        }
    }

    @Test fun secondSlotCanLandAgainBeforePrimaryRelease() = withTouchInput { hijack, out, token ->
        val act = CarLifeProtocol.TouchAction
        fun expect(action: Int, x: Int, y: Int) {
            assertArrayEquals(
                CarLifeProtocol.packCommand(CarLifeProtocol.TOUCH_ACTION, CarLifeProtocol.touchAction(action, x, y)),
                out.next(),
            )
        }
        hijack.handleTouch(0, 10, 20, true, token)
        assertArrayEquals(
            CarLifeProtocol.packCommand(CarLifeProtocol.TOUCH_DOWN, CarLifeProtocol.touchPoint(10, 20)),
            out.next(),
        )
        for (x in listOf(30, 60)) {
            hijack.handleTouch(1, x, 40, true, token)
            hijack.handleTouch(1, x + 5, 40, true, token)
            hijack.handleTouch(1, 0, 0, false, token)
            expect(act.withPointer(act.POINTER_DOWN, 1), x, 40)
            expect(act.MOVE, x + 5, 40)
            expect(act.withPointer(act.POINTER_UP, 1), x + 5, 40)
        }
        hijack.handleTouch(0, 10, 20, false, token)
        expect(act.UP, 10, 20)
    }

    @Test fun actualFailureCallbackStopsClientSoOwnerCanReplaceItAndNewClicksWork() {
        val failed = CountDownLatch(1)
        val old = connectedClient { failed.countDown() }
        val attempted = AtomicInteger()
        val output = RecordingOutput()
        var replacement: CarLifeHuClient? = null
        try {
            old.startTouchForwarding(
                object : OutputStream() {
                    override fun write(value: Int): Unit = throw IOException("broken touch stream")

                    override fun write(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ) {
                        attempted.incrementAndGet()
                        throw IOException("broken touch stream")
                    }
                },
            )
            old.touchDown(1, 2)
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            // CarLifeHijack 守候循环正是以 isRunning 结束旧轮次；修复前这里一直为 true。
            assertFalse(old.isRunning)
            old.touchUp(1, 2)
            replacement = connectedClient()
            replacement.startTouchForwarding(output)
            replacement.touchDown(50, 60)
            replacement.touchUp(50, 60)
            assertArrayEquals(
                CarLifeProtocol.packCommand(
                    CarLifeProtocol.TOUCH_DOWN,
                    CarLifeProtocol.touchPoint(50, 60),
                ),
                output.next(),
            )
            assertArrayEquals(
                CarLifeProtocol.packCommand(
                    CarLifeProtocol.TOUCH_UP,
                    CarLifeProtocol.touchPoint(50, 60),
                ),
                output.next(),
            )
            assertEquals(1, attempted.get())
            assertTrue(replacement.isRunning)
        } finally {
            old.stop()
            replacement?.stop()
        }
    }

    @Test fun failureWhileRetirementSendsUpAlsoStopsProductionClient() {
        val failed = CountDownLatch(1)
        val downWritten = CountDownLatch(1)
        val client = connectedClient { failed.countDown() }
        try {
            client.startTouchForwarding(
                object : OutputStream() {
                    private var writes = 0

                    override fun write(value: Int) {
                        error("expected frame write")
                    }

                    override fun write(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ) {
                        if (++writes == 1) downWritten.countDown() else throw IOException("failed release")
                    }
                },
            )
            client.touchDown(10, 20)
            assertTrue(downWritten.await(3, TimeUnit.SECONDS))
            client.retireTouchInput()
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            assertFalse(client.isRunning)
        } finally {
            client.stop()
        }
    }

    @Test fun cancelledStartupDoesNotOpenPortsOrPublishRunningState() {
        val client =
            CarLifeHuClient(
                log = { throw AssertionError("startup must stop before connecting") },
                onVideoFrame = { _, _, _ -> },
            )
        assertFalse(client.start { false })
        assertFalse(client.isRunning)
    }
}
