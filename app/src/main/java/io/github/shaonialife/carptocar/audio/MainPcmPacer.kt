package io.github.shaonialife.carptocar.audio

/** 主路 PCM 的单调发送时钟。只决定实际发送节拍，不改 RTP 采样位置。 */
internal class MainPcmPacer(private val rate: Int) {
    private val packet = AudioSender.SAMPLES_PER_PACKET * 1_000_000_000L
    // 空闲最多积攒两包余量，连同当前包保留正常 4096 B 输入的 2–3 包短突发。
    private val creditNs = 2 * packet / rate
    private var started = false
    private var nextNs = 0L
    private var remainder = 0L

    fun waitNs(now: Long): Long = if (started) (nextNs - now).coerceAtLeast(0) else 0

    /** 每个已尝试写出的包（含零写）扣一次额度。落后超过三包才缩短 10% 间隔。 */
    fun attempted(now: Long, ageNs: Long) {
        if (!started || now - nextNs > creditNs) {
            started = true
            nextNs = now - creditNs
            remainder = 0
        }
        val step = if (ageNs > 3 * packet / rate) 9 else 10
        remainder += step * packet
        nextNs += remainder / (10L * rate)
        remainder %= 10L * rate
    }

    /** 块内位置按对齐后的双声道 PCM16 计时。合法大块的后续样本各有自己的期限。 */
    fun sampleAt(arrived: Long, offset: Int): Long = arrived + (offset / 4) * 1_000_000_000L / rate

    /** 过龄只跳过本块已经错过期限的包，剩余样本沿用原时间基准。 */
    fun expiredBytes(ageNs: Long, limitNs: Long, remaining: Int): Int {
        val late = ageNs - limitNs
        if (late <= 0) return 0
        if (late >= sampleAt(0, remaining)) return remaining
        val packets = (late * rate + packet - 1) / packet
        return minOf(remaining.toLong(), packets * AudioSender.PACKET_BYTES).toInt()
    }
}
