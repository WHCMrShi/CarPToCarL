package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.video.AnnexBNals
import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind
import io.github.shaonialife.carptocar.video.VideoIngressQueue

/** 收帧线程只累加。发送线程在首帧和每个窗口末取差值，不跨线程清零。 */
internal class ReceivedPictures {
    private var bytes = 0
    private var keys = 0
    @Volatile private var frames = 0
    private var startFrames = 0
    private var startKeys = 0
    private var startBytes = 0

    fun record(kind: FrameKind, size: Int) {
        if (!kind.isPicture) return
        bytes += size
        if (kind == FrameKind.IDR) keys++
        frames++
    }

    inline fun snapshot(consume: (Int, Int, Int) -> Unit) {
        val count = frames
        val idrs = keys
        val size = bytes
        consume(count - startFrames, idrs - startKeys, size - startBytes)
        startFrames = count
        startKeys = idrs
        startBytes = size
    }
}

/** 尚未接屏时只留最新可完整入队的参考链。元数据不能刷新末张画面的年龄。 */
internal class CarLifeVideoGop {
    val frames = ArrayDeque<ByteArray>()
    var bytes = 0
        private set
    var source: Any? = null
        private set
    var firstAt = 0L
        private set
    var lastAt = 0L
        private set

    fun clear() {
        frames.clear()
        source = null
        firstAt = 0L
        lastAt = 0L
        bytes = 0
    }

    fun add(data: ByteArray, kind: FrameKind, owner: Any, now: Long) {
        if (kind == FrameKind.METADATA) return
        if (kind != FrameKind.DELTA || source !== owner) clear()
        if (kind == FrameKind.IDR) {
            source = owner
            firstAt = now
        } else if (frames.isEmpty()) return
        // 为交接后的第一帧留位。超限只作废图像，已见同源 IDR 的事实仍在，不触发晚到源接管。
        if (frames.size >= VideoIngressQueue.MAX_FRAMES - 1 || data.size > VideoIngressQueue.MAX_BYTES - bytes) {
            frames.clear()
            bytes = 0
            return
        }
        frames.addLast(data)
        bytes += data.size
        lastAt = now
    }
}

/** 每个视频读口单独维护参数。重开同一 HU 的 8240 也必须等新参数和 IDR。 */
internal class CarLifeVideoFrames {
    private var sps: ByteArray? = null
    private var waitingIdr = true
    @Volatile var config: ByteArray? = null
        private set

    /** 普通 P 帧不建 NAL 列表。前缀、参数和 IDR 复用发送端的 Annex B 解析。 */
    inline fun inspect(data: ByteArray, deliver: (ByteArray, FrameKind, Boolean) -> Unit) {
        val body = when {
            data.size < 3 || data[0] != 0.toByte() || data[1] != 0.toByte() -> 0
            data[2] == 1.toByte() -> 3
            data.size >= 4 && data[2] == 0.toByte() && data[3] == 1.toByte() -> 4
            else -> 0
        }
        if (body + 1 < data.size && (data[body].toInt() and 0x1f) in 1..4) {
            deliver(data, if (waitingIdr) FrameKind.MISSING_REFERENCE else FrameKind.DELTA, false)
            return
        }
        val nals = AnnexBNals.split(data)
        val sequence = nals.firstOrNull { (it[0].toInt() and 31) == 7 }
        val picture = nals.firstOrNull { (it[0].toInt() and 31) == 8 }
        val idr = nals.firstOrNull { (it[0].toInt() and 31) == 5 }
        if (sequence != null) {
            // 新 SPS 不得配上一轮的 PPS。仅保存参数本身，避免带入 SEI 或图像。
            sps = if (sequence.size >= 5) START + sequence.copyBytes() else null
        }
        if (sequence != null || picture != null) {
            val next = if (picture != null && picture.size >= 2) sps?.let { it + START + picture.copyBytes() } else null
            if (next == null || !next.contentEquals(config)) waitingIdr = true
            config = next
        }
        val parameters = config
        if (idr != null && idr.size >= 2 && parameters != null) {
            val frame = if (sequence != null && picture != null) data else {
                // 保持 AUD 在最前，当前包已有 PPS 时只补 SPS。
                val first = nals.first()
                val afterAud = if ((first[0].toInt() and 31) == 9) first.offset + first.size else 0
                val missing = if (picture == null) parameters else requireNotNull(sps)
                insertParameters(data, afterAud, missing, body == 0)
            }
            waitingIdr = false
            deliver(frame, FrameKind.IDR, sequence != null)
        } else {
            // 缺参数的 IDR 已断开参考链，不能让后续 P 帧借用发送端上一次的配置。
            if (idr != null) waitingIdr = true
            val delta = nals.any { it.size >= 2 && (it[0].toInt() and 31) in 1..4 }
            val kind = when {
                waitingIdr && (delta || (idr != null && idr.size >= 2)) -> FrameKind.MISSING_REFERENCE
                waitingIdr -> FrameKind.NO_PICTURE
                delta -> FrameKind.DELTA
                else -> FrameKind.METADATA
            }
            deliver(data, kind, sequence != null)
        }
    }

    private fun insertParameters(data: ByteArray, at: Int, missing: ByteArray, raw: Boolean): ByteArray {
        if (at == 0 && !raw) return missing + data
        val prefix = if (raw) START.size else 0
        val result = ByteArray(data.size + missing.size + prefix)
        data.copyInto(result, 0, 0, at)
        missing.copyInto(result, at)
        if (raw) START.copyInto(result, at + missing.size)
        data.copyInto(result, at + missing.size + prefix, at)
        return result
    }

    companion object {
        private val START = byteArrayOf(0, 0, 0, 1)
    }
}
