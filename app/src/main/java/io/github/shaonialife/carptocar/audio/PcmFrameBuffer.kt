package io.github.shaonialife.carptocar.audio

internal fun interface PcmFrameConsumer {
    fun emit(source: ByteArray, offset: Int): Boolean
}

/** 调用方串行访问。完整帧借用输入，只有不足一帧的尾部被复制；emit 必须同步消费。 */
internal class PcmFrameBuffer(private val frameBytes: Int) {
    init { require(frameBytes > 0) }
    private val tail = ByteArray(frameBytes)
    private var filled = 0
    val pendingBytes: Int get() = filled

    fun clear() { filled = 0 }

    /** Borrow the padded tail for this fill only. Never play part of a stereo sample. */
    fun drainPadded(validBytes: Int): ByteArray {
        require(validBytes in 0..filled)
        tail.fill(0, validBytes)
        clear()
        return tail
    }

    fun feed(source: ByteArray, size: Int, emit: PcmFrameConsumer) = feed(source, 0, size, emit)

    fun feed(source: ByteArray, start: Int, size: Int, emit: PcmFrameConsumer) {
        require(start in 0..source.size && size in 0..source.size - start)
        var offset = start
        val end = start + size
        if (filled > 0) {
            val count = minOf(frameBytes - filled, size)
            source.copyInto(tail, filled, offset, offset + count)
            filled += count
            offset += count
            if (filled < frameBytes) return
            filled = 0
            if (!emit.emit(tail, 0)) { clear(); return }
        }
        while (end - offset >= frameBytes) {
            if (!emit.emit(source, offset)) { clear(); return }
            offset += frameBytes
        }
        filled = end - offset
        if (filled > 0) source.copyInto(tail, 0, offset, end)
    }
}
