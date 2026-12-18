package io.github.shaonialife.carptocar.audio

/** 输入缓冲区可能借自 9241 读线程，只有有效区间属于当前包。 */
internal fun ByteArray.hasPcmSignal(length: Int = size): Boolean {
    for (i in 0 until length) if (this[i] != 0.toByte()) return true
    return false
}

internal interface NavigationPcm {
    val pcmAtNs: Long
    val hasSignal: Boolean
}

/** 仅在队满时调用。反向找到当前段的边界，保留其余包的 FIFO 次序。 */
internal inline fun <T> ArrayDeque<T>.evictNavigationPcm(
    incomingSignal: Boolean,
    cutoffNs: Long,
    candidate: (T) -> NavigationPcm?,
): T? {
    var expired = -1
    var silent = -1
    for (i in lastIndex downTo 0) {
        val pcm = candidate(this[i]) ?: break
        if (pcm.pcmAtNs < cutoffNs) expired = i
        else if (incomingSignal && !pcm.hasSignal) silent = i
    }
    val index = if (expired >= 0) expired else silent
    return if (index >= 0) removeAt(index) else null
}

internal enum class NavigationSilence { KEEP, TRIM, END }

// 满队列回环中，按理想节拍贴着过龄线发送仍会误丢末字。仅在可让位的静音前预留约 22 ms。
private const val SIGNAL_MARGIN_FRAMES = 3

/**
 * 当前包是全零。按正常节拍估算后续包的最早写入时刻，尚可挽救的非零包优先。
 * 仅检查当前段。没有后续语音时才应用尾部上限，不抹掉已排队的正常句间停顿。
 */
internal inline fun <T> ArrayDeque<T>.navigationSilence(
    cutoffNs: Long,
    frameNs: Long,
    tailLimitReached: Boolean,
    candidate: (T) -> NavigationPcm?,
): NavigationSilence {
    var pending = false
    var cutoff = cutoffNs
    for (i in indices) {
        val next = candidate(this[i]) ?: break
        if (next.pcmAtNs < cutoffNs) continue
        cutoff += frameNs
        if (next.hasSignal) {
            if (next.pcmAtNs < cutoff + SIGNAL_MARGIN_FRAMES * frameNs) return NavigationSilence.TRIM
            pending = true
        }
    }
    return if (!pending && tailLimitReached) NavigationSilence.END else NavigationSilence.KEEP
}
