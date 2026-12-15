package io.github.shaonialife.carptocar.video

/** Owns frame bytes; overload discards dependent P frames until a fresh IDR. */
internal class VideoIngressQueue(
    private val consume: (Frame) -> Unit,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::nanoTime,
    private val maxBytes: Int = 4 * 1024 * 1024,
    private val maxFrames: Int = 32,
    private val maxAgeNs: Long = 250_000_000L,
) : AutoCloseable {
    data class Frame(val data: ByteArray, val idr: Boolean, val timestamp: Long?, val at: Long, val epoch: Long, val owner: Any, val sourceGeneration: Long = 0L)
    private val identity = Any()
    private val lock = Object()
    private val frames = ArrayDeque<Frame>()
    private var bytes = 0
    private var epoch = 0L
    private var waitingIdr = true
    private var closed = false
    private var dropped = 0L
    private enum class Drop { WAIT_IDR, AGE, CAPACITY, RESET, INVALID, CLOSE }
    private val drops = LongArray(Drop.entries.size)
    private var waits = WaitWindow()
    private val worker = Thread({ run() }, "video-source-send").apply { isDaemon = true; start() }

    fun offer(data: ByteArray, idr: Boolean, timestamp: Long?, sourceGeneration: Long = 0L): Boolean = synchronized(lock) {
        if (closed) return false
        val now = clock()
        if (data.isEmpty() || data.size > maxBytes) {
            val reason = if (data.isEmpty()) Drop.INVALID else Drop.CAPACITY
            resetLocked(reason)
            dropLocked(reason, 1)
            return false
        }
        if (frames.isNotEmpty()) {
            when {
                bytes + data.size > maxBytes || frames.size >= maxFrames -> resetLocked(Drop.CAPACITY)
                now - frames.first().at > maxAgeNs -> resetLocked(Drop.AGE)
            }
        }
        if (waitingIdr && !idr) { dropLocked(Drop.WAIT_IDR, 1); return false }
        if (idr) waitingIdr = false
        frames += Frame(data.copyOf(), idr, timestamp, now, epoch, identity, sourceGeneration)
        bytes += data.size
        lock.notifyAll()
        true
    }

    fun reset() = synchronized(lock) { resetLocked(Drop.RESET) }

    private fun dropLocked(reason: Drop, count: Int) {
        dropped += count
        drops[reason.ordinal] += count.toLong()
    }

    private fun resetLocked(reason: Drop) {
        // 归因到触发清队的原因。清队后被挡下的非 IDR 另计，不重复计算。
        dropLocked(reason, frames.size)
        frames.clear(); bytes = 0; waitingIdr = true; epoch++
    }

    fun isCurrent(frame: Frame): Boolean = synchronized(lock) { !closed && frame.owner === identity && frame.epoch == epoch }

    /** 丢弃与 dropped 同为队列生命周期累计值，排队分布只统计两次快照之间正常出队的帧。 */
    fun describe(now: Long): String {
        val window: WaitWindow
        val status: String
        synchronized(lock) {
            window = waits
            waits = WaitWindow()
            val oldest = frames.firstOrNull()?.let { (now - it.at).coerceAtLeast(0) / 1_000_000 } ?: 0
            status = "pending=${frames.size},bytes=$bytes,oldestMs=$oldest,dropped=$dropped,waitingIdr=$waitingIdr,epoch=$epoch" +
                ",dropWaitIdr=${drops[Drop.WAIT_IDR.ordinal]},dropAge=${drops[Drop.AGE.ordinal]}" +
                ",dropCapacity=${drops[Drop.CAPACITY.ordinal]},dropReset=${drops[Drop.RESET.ordinal]}" +
                ",dropInvalid=${drops[Drop.INVALID.ordinal]},dropClose=${drops[Drop.CLOSE.ordinal]}"
        }
        return "$status,${window.describe()}"
    }

    private fun take(): Frame? = synchronized(lock) {
        while (true) {
            while (!closed && frames.isEmpty()) lock.wait()
            if (closed) return null
            val now = clock()
            if (now - frames.first().at > maxAgeNs) {
                resetLocked(Drop.AGE); continue
            }
            val frame = frames.removeFirst()
            bytes -= frame.data.size
            waits.record(now - frame.at)
            return frame
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    private fun run() {
        try {
            while (true) {
                val frame = take() ?: return
                if (isCurrent(frame)) consume(frame)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            log("VIDEO-QUEUE: worker failed ${error.javaClass.simpleName}: ${error.message}")
        } finally { close() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            resetLocked(Drop.CLOSE)
            lock.notifyAll()
        }
        if (worker !== Thread.currentThread()) worker.interrupt()
        // 短会话可能在首个 VIDEO-PATH 窗口之前结束。关停清队不算作传输过载。
        log("VIDEO-QUEUE: final=true ${describe(clock())}")
    }

    /** 只计本机入队至出队的单调时间。桶上界仅用于统计，不参与放行或恢复。 */
    private class WaitWindow {
        private val counts = LongArray(LIMITS_US.size)
        private var samples = 0L
        private var maxUs = 0L

        fun record(ns: Long) {
            val us = if (ns > 0) (ns - 1) / 1_000 + 1 else 0L
            var index = 0
            while (us > LIMITS_US[index]) index++
            counts[index]++
            samples++
            maxUs = maxOf(maxUs, us)
        }

        private fun upperUs(percent: Int): Long {
            val rank = (samples * percent + 99) / 100
            var seen = 0L
            for (i in counts.indices) {
                seen += counts[i]
                if (seen >= rank) return minOf(LIMITS_US[i], maxUs)
            }
            return maxUs
        }

        fun describe(): String = if (samples == 0L) "localWaitN=0" else
            "localWaitN=$samples,localWaitUs(p50<=/p95<=/p99<=/max)=${upperUs(50)}/${upperUs(95)}/${upperUs(99)}/$maxUs"

        companion object {
            private val LIMITS_US = longArrayOf(
                0, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000, 150_000, 200_000, 250_000, Long.MAX_VALUE,
            )
        }
    }
}
