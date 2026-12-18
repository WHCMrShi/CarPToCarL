package io.github.shaonialife.carptocar.audio

/** 只统计时序、写入结果与残尾长度，不读取 PCM 内容。每 30 秒或退役时生成一行。 */
internal class AudioContinuityWindow {
    private var started: Long? = null
    private var lastInput: Long? = null
    private var lastOutput: Long? = null
    private var feeds = 0L
    private var accepted = 0L
    private var packets = 0L
    private var udpZeroWrites = 0L
    private var lastWriteAt = 0L
    private var silence = 0L
    private var pcmSilenceStarts = 0L
    private var pcmTailStarts = 0L
    private var pcmTailBytes = 0L
    private var pcmTailMaxBytes = 0
    private var pcmTailPadded = 0L
    private var pcmTailDiscarded = 0L
    private var pcmPaceWait = 0L
    private var pcmSampleAge = 0L
    private var pcmExpired = 0L
    private var pcmYielded = 0L
    private var pcmBurst = 0
    private var pcmBurstMax = 0
    private var inputGap = 0L
    private var outputGap = 0L
    private var sendTime = 0L

    @Synchronized fun input(now: Long, admitted: Boolean = true) {
        if (started == null) started = now
        lastInput?.let { inputGap = maxOf(inputGap, now - it) }
        lastInput = now; feeds++
        if (admitted) accepted++
    }

    @Synchronized fun silence(firstPcmFill: Boolean = false, tailBytes: Int = 0, retainedBytes: Int = 0) {
        silence++
        if (!firstPcmFill) return
        pcmSilenceStarts++
        if (tailBytes > 0) {
            pcmTailStarts++
            pcmTailBytes += tailBytes
            pcmTailMaxBytes = maxOf(pcmTailMaxBytes, tailBytes)
            pcmTailPadded += retainedBytes
            pcmTailDiscarded += tailBytes - retainedBytes
        }
    }

    @Synchronized fun pcmBlock(waitNs: Long, maxAgeNs: Long, expiredBytes: Int, yieldedBytes: Int) {
        pcmPaceWait += waitNs
        pcmSampleAge = maxOf(pcmSampleAge, maxAgeNs)
        pcmExpired += expiredBytes
        pcmYielded += yieldedBytes
    }

    @Synchronized fun output(now: Long, duration: Long, zeroWrite: Boolean = false, realPcm: Boolean = false) {
        if (started == null) started = now
        lastWriteAt = now
        if (zeroWrite) {
            udpZeroWrites++
            return
        }
        val previous = lastOutput
        if (previous != null) outputGap = maxOf(outputGap, now - previous)
        // 连续成功写出且相邻间隔小于 1 ms，排除静音保活批次。
        pcmBurst = if (!realPcm) 0 else if (previous != null && now - previous < 1_000_000L) pcmBurst + 1 else 1
        pcmBurstMax = maxOf(pcmBurstMax, pcmBurst)
        lastOutput = now; packets++; sendTime = maxOf(sendTime, duration)
    }

    /** 在整块或单次补帧处理完后取快照，零写也能推进报告窗口。 */
    @Synchronized fun summaryIfDue(): String? {
        val start = started ?: return null
        if (packets == 0L && udpZeroWrites == 0L) return null
        return if (lastWriteAt - start >= 30_000_000_000L) summary(lastWriteAt) else null
    }

    @Synchronized fun summary(now: Long): String? {
        if (feeds == 0L && packets == 0L && udpZeroWrites == 0L && silence == 0L) return null
        val text = "AUDIO-DIAG: windowMs=${(now - (started ?: now)) / 1_000_000} realFeeds=$feeds admittedFeeds=$accepted rejectedFeeds=${feeds - accepted} udpPackets=$packets " +
            "inputGapMaxMs=${inputGap / 1_000_000} outputGapMaxMs=${outputGap / 1_000_000} sendMaxUs=${sendTime / 1_000} silenceSubmissions=$silence " +
            "udpZeroWrites=$udpZeroWrites pcmSilenceStarts=$pcmSilenceStarts pcmTailStarts=$pcmTailStarts " +
            "pcmTailBytes=$pcmTailBytes pcmTailMaxBytes=$pcmTailMaxBytes " +
            "pcmTailPaddedBytes=$pcmTailPadded pcmTailDiscardedBytes=$pcmTailDiscarded " +
            "pcmWaitMs=${pcmPaceWait / 1_000_000} pcmSampleAgeMaxMs=${pcmSampleAge / 1_000_000} " +
            "pcmExpiredBytes=$pcmExpired pcmYieldedBytes=$pcmYielded pcmBurstMax=$pcmBurstMax"
        feeds = 0; packets = 0; silence = 0; inputGap = 0; outputGap = 0; sendTime = 0
        udpZeroWrites = 0; pcmSilenceStarts = 0; pcmTailStarts = 0; pcmTailBytes = 0; pcmTailMaxBytes = 0
        pcmTailPadded = 0; pcmTailDiscarded = 0; pcmPaceWait = 0; pcmSampleAge = 0
        pcmExpired = 0; pcmYielded = 0; pcmBurstMax = 0
        accepted = 0
        started = now
        return text
    }
}
