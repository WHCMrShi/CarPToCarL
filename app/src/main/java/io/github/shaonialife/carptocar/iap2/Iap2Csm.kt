package io.github.shaonialife.carptocar.iap2

import io.github.shaonialife.carptocar.util.StreamByteQueue
import java.io.ByteArrayOutputStream

/**
 * iAP2 控制会话（CSM）分帧与 TLV 参数体编解码。
 *
 * 帧：`0x4040 | u16 总长(含头) | u16 消息ID | 体`，大端，无校验和。
 * 参数：`u16 参数总长(含4字节头) | u16 参数ID | 值`，可嵌套（参数值为子参数序列）。
 * 字符串以 NUL 结尾的 UTF-8 传输。
 *
 * CSM 字节流再由链路层 [Iap2LinkPacket]（会话ID 0）分片承载。
 */
object Iap2Csm {
    const val START = 0x4040
    const val HEADER_BYTES = 6
    const val MAX_FRAME_BYTES = 0xFFFF
    private val startBytes = byteArrayOf(0x40, 0x40)

    data class Frame(
        val messageId: Int,
        val body: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Frame && other.messageId == messageId && other.body.contentEquals(body)

        override fun hashCode(): Int = messageId * 31 + body.contentHashCode()
    }

    fun encode(
        messageId: Int,
        body: ByteArray = ByteArray(0),
    ): ByteArray {
        require(messageId in 0..0xFFFF) { "messageId must fit u16" }
        require(body.size <= MAX_FRAME_BYTES - HEADER_BYTES) { "body too large" }
        val out = ByteArray(HEADER_BYTES + body.size)
        writeU16(out, 0, START)
        writeU16(out, 2, out.size)
        writeU16(out, 4, messageId)
        body.copyInto(out, HEADER_BYTES)
        return out
    }

    /** 增量解析器：喂入任意分片的 CSM 字节流，弹出完整帧。 */
    class Parser(private val ignore: (Int) -> Boolean = { false }) {
        private val header = StreamByteQueue(initialCapacity = HEADER_BYTES)
        private var remainingBodyBytes = 0
        private var pendingFrame: Frame? = null

        fun offer(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<Frame> {
            require(offset >= 0 && length >= 0 && offset <= chunk.size - length)
            var cursor = offset
            val end = offset + length
            var frames: MutableList<Frame>? = null
            while (cursor < end) {
                if (remainingBodyBytes == 0) {
                    val count = minOf(HEADER_BYTES - header.size, end - cursor)
                    header.append(chunk, cursor, count)
                    cursor += count
                    if (header.size < HEADER_BYTES) break
                    val start = header.indexOf(startBytes)
                    if (start != 0) {
                        // 帧头可能跨分片；无完整标记时留下最后一个字节。
                        header.discard(if (start < 0) HEADER_BYTES - 1 else start)
                        continue
                    }
                    val frameLength = readU16(header.storage, header.start + 2)
                    if (frameLength < HEADER_BYTES) {
                        header.discard(1)
                        continue
                    }
                    val messageId = readU16(header.storage, header.start + 4)
                    header.discard(HEADER_BYTES)
                    remainingBodyBytes = frameLength - HEADER_BYTES
                    if (!ignore(messageId)) {
                        pendingFrame = Frame(messageId, ByteArray(remainingBodyBytes))
                    }
                }

                // 忽略的正文只推进游标，即使其中有 0x4040 或下一段数据要到下次才到。
                val count = minOf(remainingBodyBytes, end - cursor)
                val frame = pendingFrame
                if (frame != null) {
                    chunk.copyInto(frame.body, frame.body.size - remainingBodyBytes, cursor, cursor + count)
                }
                remainingBodyBytes -= count
                cursor += count
                if (remainingBodyBytes == 0 && frame != null) {
                    if (frames == null) frames = ArrayList()
                    frames.add(frame)
                    pendingFrame = null
                }
            }
            return frames.orEmpty()
        }
    }

    /** 出站批次可能合并 ACK、控制消息和重传。仅控制诊断留存，不改变任何线上字节。 */
    internal fun containsPhoneUpdate(batch: ByteArray): Boolean {
        var offset = 0
        while (offset + 4 <= batch.size) {
            if (readU16(batch, offset) == Iap2LinkPacket.START_SYN) {
                offset += Iap2LinkEngine.MARKER.size
                continue
            }
            val length = readU16(batch, offset + 2)
            if (length < Iap2LinkEngine.HEADER_BYTES || offset + length > batch.size) break
            val body = offset + Iap2LinkEngine.HEADER_BYTES
            if (body + HEADER_BYTES <= offset + length && readU16(batch, body) == START) {
                when (readU16(batch, body + 4)) {
                    Iap2MessageIds.CALL_STATE_UPDATE, Iap2MessageIds.COMMUNICATIONS_UPDATE -> return true
                }
            }
            offset += length
        }
        return false
    }

    // ---- TLV 参数体 ----

    data class Param(
        val id: Int,
        val value: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Param && other.id == id && other.value.contentEquals(value)

        override fun hashCode(): Int = id * 31 + value.contentHashCode()
    }

    fun param(
        id: Int,
        value: ByteArray,
    ): ByteArray {
        require(id in 0..0xFFFF) { "paramId must fit u16" }
        val out = ByteArray(4 + value.size)
        writeU16(out, 0, out.size)
        writeU16(out, 2, id)
        value.copyInto(out, 4)
        return out
    }

    fun u8(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf(value.toByte()))

    fun u16(
        id: Int,
        value: Int,
    ): ByteArray = param(id, byteArrayOf((value ushr 8).toByte(), value.toByte()))

    fun u32(
        id: Int,
        value: Long,
    ): ByteArray =
        param(
            id,
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        )

    fun string(
        id: Int,
        value: String,
    ): ByteArray {
        val nul: Char = 0.toChar()
        require(nul !in value) { "NUL-terminated string must not contain U+0000" }
        return param(id, value.encodeToByteArray() + byteArrayOf(0))
    }

    fun u16List(
        id: Int,
        values: IntArray,
    ): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { index, value ->
            out[index * 2] = (value ushr 8).toByte()
            out[index * 2 + 1] = value.toByte()
        }
        return param(id, out)
    }

    fun group(
        id: Int,
        vararg children: ByteArray,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        children.forEach(output::write)
        return param(id, output.toByteArray())
    }

    fun parseParams(body: ByteArray): List<Param> {
        val params = ArrayList<Param>()
        var offset = 0
        while (offset + 4 <= body.size) {
            val length = readU16(body, offset)
            if (length < 4 || offset + length > body.size) break
            params += Param(readU16(body, offset + 2), body.copyOfRange(offset + 4, offset + length))
            offset += length
        }
        return params
    }

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun writeU16(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }
}

fun Iap2Csm.Param.asString(): String? =
    if (value.isNotEmpty() && value.last() == 0.toByte()) {
        value.copyOf(value.size - 1).decodeToString()
    } else {
        null
    }

fun Iap2Csm.Param.asU16List(): List<Int> {
    require(value.size % 2 == 0) { "u16[] payload has odd length" }
    return List(value.size / 2) {
        ((value[it * 2].toInt() and 0xFF) shl 8) or (value[it * 2 + 1].toInt() and 0xFF)
    }
}
