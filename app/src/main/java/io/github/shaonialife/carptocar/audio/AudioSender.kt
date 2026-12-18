package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.airplay.AirPlayCrypto
import io.github.shaonialife.carptocar.airplay.TimingServer
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CarPlay 主音频发送端（手机 → 车机，RTP over UDP）。
 *
 * 线格式（对照 DiPlay `AudioStream.kt` 解密路径与 catplay `rtp_cipher_chacha.rs`）：
 * ```
 * [RTP 头 12B][ChaCha20-Poly1305 密封的 PCM 负载 + 16B tag][8B LE nonce]
 * ```
 *  - 加密：ChaCha20-Poly1305；AAD = 头 4..12 字节（timestamp+ssrc 的 BE 表示，
 *    catplay 的 "modern AAD"；DiPlay 解密即取同一范围）
 *  - nonce（12B）= 4 字节零 + 尾 8 字节（小端计数，从 0 逐包递增）→ [AirPlayCrypto.nonce64]
 *  - RTP 字段：version=2、PT=流类型（100=PCM 通路 / 102=AAC-LC 通路；
 *    对照 catplay `payload_type = stream_type`）、
 *    SSRC=0（catplay 同款）、timestamp = 累计样本帧数、seq 逐包递增
 *  - **首个音频包置 Marker 位**（规范：RECORD/FLUSH 之后的首包要打标记，接收端据此
 *    切分播放边界；catplay 恒 false，但我们的会话是「RECORD 之后才加入音频流」，
 *    首包标记能帮接收端重新对齐）
 *
 * 旁路：
 *  - **同步包**：[AudioSyncPacket] 每 1 秒发往该流的 `controlPort`，建立 RTP↔NTP 锚点。
 *    （缺了它接收端只能「按到达时刻猜」，严格的实现干脆不排播——2026-10-20 实测）
 *
 * 音频来源：CarLife 引擎通过 [feedPcm] 注入的 PCM。每包 [SAMPLES_PER_PACKET] 样本帧
 * （立体声 16bit = 1408B 负载，UDP 载荷 1444B，保持已有包长）。
 */
class AudioSender(
    private val host: String,
    private val dataPort: Int,
    private val streamKey: ByteArray,
    private val log: (String) -> Unit,
    /** 恢复旧版本保存的手机媒体音量。null = 不做（测试用）。 */
    private val context: android.content.Context? = null,
    /**
     * 采集采样率（Hz）：必须与 SETUP 协商出的格式一致（48k 主选，车机只支持
     * 44.1k 时由 AirPlayClient 协商下发）。默认 48k。
     */
    private val sampleRate: Int = 48_000,
    /** 负载编码：PCM（type=100 通路）或 AAC-LC（type=102 通路）。 */
    private val codec: AudioCodec = AudioCodec.PCM,
    /** RTP 流类型，仅用于日志（PT 与 SETUP 的 type 保持一致）。 */
    private val streamType: Long = 100L,
    /** AAC 帧是否补 ADTS 头（见 [AudioTuning.ADTS]，排查车机解码链用）。 */
    private val adtsFrames: Boolean = false,
    /**
     * 该音频流的控制端口（车机在 SETUP 应答里下发）。>0 时每 [SYNC_INTERVAL_MILLIS]
     * 发一个 [AudioSyncPacket] 建立 RTP↔NTP 锚点；0 = 车机没给（旧车机），只发音频。
     */
    private val controlPort: Int = 0,
) {
    companion object {
        const val CHANNELS = 2

        /**
         * 每包样本帧数 = AirPlay 标准 SPF 352（catplay `MAX_FRAMES_PER_PACKET_PCM`，
         * 真车验证）。48000/352 ≈ 136 包/秒（7.33ms/包）。
         * 2026-10-17 实测：此前用 512 帧（10.67ms/包），奥迪接收端无声音——
         * 与真 iPhone 的包长不一致时接收端可能按固定 SPF 缓冲而丢弃。
         */
        const val SAMPLES_PER_PACKET = 352

        /** 一包负载字节数（16bit 立体声）。 */
        const val PACKET_BYTES = SAMPLES_PER_PACKET * CHANNELS * 2

        /** 同步包发送间隔（规范：每秒一个）。 */
        const val SYNC_INTERVAL_MILLIS = 1_000L

        private const val MAX_AAC_KEEPALIVE_FRAMES_PER_TICK = 16

        /** 一次 `sendSyncOnce` 内最多尝试次数（ICMP 端口不可达时就地补发一次）。 */
        private const val SYNC_SEND_ATTEMPTS = 2

        /**
         * 是否是「车机 controlPort 没监听」引起的 ICMP 端口不可达。
         *
         * Android 抛的是 `SocketException: sendto failed: ECONNREFUSED (Connection refused)`，
         * 部分实现抛 [java.net.PortUnreachableException]，两种都算。这类错误对连接式 UDP
         * **是延后一拍上报的**（本次 send 抛出，说的其实是上一发），所以不能当链路故障。
         */
        internal fun isSyncIcmpRejection(error: Exception): Boolean {
            if (error is java.net.PortUnreachableException) return true
            val message = error.message?.uppercase() ?: return false
            return "ECONNREFUSED" in message || "PORT UNREACHABLE" in message
        }

        private const val RTP_HEADER_LEN = 12
        private const val TAG_SIZE = 16
        private const val NONCE_SIZE = 8

        /** 静音前媒体音量的持久化键（进程被杀也不丢恢复目标）。 */
        private const val KEY_SAVED_VOLUME = "audio_saved_media_volume"

        /** 小端 s16 → 大端 s16（每两字节换序）。CarPlay 线格式要求大端样本。 */
        fun bigEndianS16(source: ByteArray): ByteArray {
            val out = source.copyOf()
            var index = 0
            while (index + 1 < out.size) {
                val tmp = out[index]
                out[index] = out[index + 1]
                out[index + 1] = tmp
                index += 2
            }
            return out
        }
    }

    private val running = AtomicBoolean(false)

    /** stop() 幂等闸门（多条收尾路径都会调 stop）。 */
    private val stopped = AtomicBoolean(false)
    private var socket: DatagramChannel? = null
    private var syncSocket: DatagramSocket? = null
    private var syncThread: Thread? = null

    /** 同步包序号（跨重试连续，避免车机把重发当成乱序丢掉）。 */
    private var syncSequence = 0

    /** 同步包连续失败次数（诊断 + 决定何时重开套接字）。 */
    private var syncFailures = 0

    /** 成功发出的同步包数（收尾汇总用）。 */
    @Volatile private var syncSent = 0L

    /** 被车机 ICMP 端口不可达拒掉、已就地补发成功的次数（= 车机没监听 controlPort）。 */
    @Volatile private var syncIcmpDeferrals = 0L

    /** 首个同步包（X 位=1）是否已成功发出。 */
    private var syncFirstSent = false

    /** AAC-LC 编码器（仅 [AudioCodec.AAC_LC] 时创建）。 */
    private var aacEncoder: AacLcEncoder? = null

    /**
     * RTP 游标（原本是采集循环里的局部变量）。提到字段上是因为**同步包线程**要读
     * 「当前/下一包时间戳」，否则锚点里的时间戳永远对不上真实发出的包。
     */
    @Volatile private var sequence = 0

    @Volatile private var timestamp = 0L

    @Volatile private var nonceCounter = 0L

    /** 首个音频包标记（打完就清）。 */
    private var markerPending = true

    /** 每包/每帧对应的 PCM 字节数（PCM 通路=一包的负载；AAC 通路=一帧的输入）。 */
    private val framePcmBytes: Int
        get() = if (codec == AudioCodec.AAC_LC) AacLcEncoder.pcmBytes(CHANNELS) else PACKET_BYTES

    /** 每包推进的样本数（AAC 一帧 1024，PCM 一包 352）。 */
    private val samplesPerPacket: Long
        get() = if (codec == AudioCodec.AAC_LC) AacLcEncoder.FRAME_SAMPLES.toLong() else SAMPLES_PER_PACKET.toLong()

    /**
     * RTP SSRC：固定 0（catplay `prepare_header` 在真车上即用 0；DiPlay 收端不校验）。
     * 2026-10-17 实测：此前用随机值，奥迪接收端无声音——部分车机按 SSRC 关联 SETUP
     * 声明的流（非 0 视为未知流丢弃）。
     */
    private val ssrc = 0

    /** 推流统计。 */
    private var packetsSent = 0L
    private var bytesSent = 0L

    val isRunning: Boolean get() = running.get()

    /** 静音前的手机媒体音量 index（-1 = 未静音）。 */
    private var mutedOriginalVolume = -1

    private fun restorePhoneMedia() {
        val ctx = context ?: return
        try {
            val manager =
                ctx.getSystemService(android.content.Context.AUDIO_SERVICE)
                    as android.media.AudioManager
            val prefs = ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            val target =
                when {
                    mutedOriginalVolume > 0 -> mutedOriginalVolume
                    else -> prefs.getInt(KEY_SAVED_VOLUME, -1)
                }
            if (target > 0) {
                manager.setStreamVolume(
                    android.media.AudioManager.STREAM_MUSIC,
                    target,
                    0,
                )
                // 回读校验：`setStreamVolume` 被 ROM/勿扰拒绝时**不抛异常**、音量仍是 0。
                // 旧实现在这里无条件写「已恢复」并删掉持久化备份 —— 手机就永久停在静音，
                // 且日志完全看不出失败（下一次静音时 saved 与 current 两个判据双双失效）。
                val after = manager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                if (after == target) {
                    log("AUDIO: 已恢复手机媒体音量（$target）")
                    prefs.edit().remove(KEY_SAVED_VOLUME).apply()
                } else {
                    // 保留备份：下一轮恢复还会再试，用户手动调音量也能被 saved 兜住。
                    log(
                        "AUDIO: ⚠ 恢复手机媒体音量未生效（目标 $target，回读 $after）——" +
                            "备份已保留，请手动按音量键调整",
                    )
                }
            } else {
                log("AUDIO: 无有效原音量记录，手机媒体保持当前值（请按音量键调整）")
                prefs.edit().remove(KEY_SAVED_VOLUME).apply()
            }
        } catch (error: Exception) {
            log("AUDIO: 恢复手机媒体音量失败 - ${error.message}")
        }
        mutedOriginalVolume = -1
    }

    /**
     * 启动**直通模式**音频发送（直接接收 CarLife PCM）。
     *
     * 音频数据由外部通过 [feedPcm] 注入（如 CarLife 引擎的裸 PCM），这里只负责
     * 封包（RTP + ChaCha20 密封）与发送——彻底绕开「本机播放 + 播放捕获」中转，
     * 因此不依赖录屏授权，也少一次系统内混音/重采样往返。
     *
     * 采样率/声道对齐由注入方负责（[feedPcm] 会按 [sampleRate]/[CHANNELS] 重采样），
     * 但 AAC 通路仍走 [AacLcEncoder]（注入的是 PCM，编码照常）。
     */
    fun startPassthrough(): Boolean {
        if (running.get()) return true
        stopped.set(false)
        return try {
            val client = DatagramChannel.open()
            socket = client
            client.configureBlocking(false)
            client.connect(InetSocketAddress(InetAddress.getByName(host), dataPort))

            if (codec == AudioCodec.AAC_LC) {
                val encoder = AacLcEncoder(sampleRate, CHANNELS, wrapAdts = adtsFrames, log = log)
                if (!encoder.start()) {
                    client.close()
                    socket = null
                    return false
                }
                aacEncoder = encoder
            }

            running.set(true)
            // 直通模式不静音手机：音频来源是 CarLife 引擎（它已自行采集并推 PCM），
            // 静音 STREAM_MUSIC 可能破坏引擎的采集源（采集点不确定，不能赌是 REMOTE_SUBMIX）。
            log(
                "AUDIO: 已启动直通模式（外部注入 PCM → $host:$dataPort，" +
                    "通路=t$streamType/${codec.name}，目标 ${sampleRate}Hz 立体声）",
            )
            ingress = AudioIngressQueue(
                consume = ::processPcm,
                log = log,
                failed = { error -> log("AUDIO-DIAG: PCM worker failed=${error.javaClass.simpleName}"); stop() },
            )
            startSyncLoop()
            startSilenceKeepAlive()
            true
        } catch (error: Exception) {
            log("AUDIO: 直通启动失败 - ${error.message}")
            stop()
            false
        }
    }

    /** 直通模式下的帧对齐累积缓冲（把任意大小的注入 PCM 切成固定帧长）。 */
    private val passthroughBuffer = java.io.ByteArrayOutputStream() // AAC 回退路径
    private val pcmFrames = PcmFrameBuffer(PACKET_BYTES)
    private val pacer = MainPcmPacer(sampleRate)
    private var tailAtNs = 0L
    private val pcm441To480 = Pcm441To480()
    private var resampleChannels = 0
    private val pcmPackets by lazy { PcmPacketSealer(streamKey, streamType) }
    private val forwardPcmFrame = PcmFrameConsumer { source, offset ->
        running.get() && dispatchPcm(source, offset, PACKET_BYTES)
    }

    /** 与入口年龄和发送节拍使用同一单调时钟。 */
    private fun nowMs() = System.nanoTime() / 1_000_000L

    @Volatile
    private var lastRealFeedAt = 0L
    private val silencePolicy = SilenceFillPolicy()
    fun beginIdleFill() {
        if (running.get()) silencePolicy.engineStopped()
    }
    fun endIdleFill() { silencePolicy.resumed() }
    private val continuity = AudioContinuityWindow()
    // 由消费线程和保活线程在发送锁下更新，跨统计窗口保留。
    private var inPcmSilence = false
    @Volatile private var ingress: AudioIngressQueue? = null

    private var keepAliveThread: Thread? = null

    /**
     * 静音保活：音频流建立后**不能长时间一个包都不发**。
     *
     * 2026-11-04 奥迪 MIB3 实车（`docs/audi-mib3-ea-tunnel-20261104.md`）：音频流 SETUP
     * 完成后先是 65 秒完全没有 PCM（车机上没人放音乐），第一段音乐（08:27:39，44.1k
     * 立体声、电平 99%）原样编码发出去了，车机一声不响；而同样的音频在重连后的会话里
     * （流一建立 0.4 秒就有包）立刻正常。差别只有「流建立后先静默了多久」。
     *
     * 真 iPhone 的音频流是**连续**的：没声音也一直送静音帧。接收端据此维持解码/播放管线
     * 与 RTP↔NTP 时钟；停一分钟再突然来音频，管线早已被判空闲，包照收不放。
     *
     * 超过 [SilenceFillPolicy.thresholdMs] 且没有真实输入排队时，按实时速率补静音帧。
     * 作用只是维持管线与时钟，用户听不到任何声音（AAC 静音帧十几字节，开销可忽略）。
     * 真实 PCM 一到就立刻停补，避免在音乐中间插入静音帧。
     */
    private fun startSilenceKeepAlive() {
        if (keepAliveThread != null) return
        lastRealFeedAt = nowMs()
        val frameBytes = framePcmBytes
        val frameMillis = 1000.0 * samplesPerPacket / sampleRate
        val pcm = codec == AudioCodec.PCM
        val maxFrames = if (pcm) silencePolicy.maxPcmFrames(sampleRate) else MAX_AAC_KEEPALIVE_FRAMES_PER_TICK
        val silence = ByteArray(frameBytes)
        val thread =
            Thread(
                {
                    var nextFillAt = 0.0
                    var announced = false
                    while (running.get()) {
                        try {
                            Thread.sleep(silencePolicy.tickMs(fillingPcm = pcm && nextFillAt != 0.0))
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (!running.get()) break
                        val now = nowMs()
                        if (now - lastRealFeedAt < silencePolicy.thresholdMs() || ingress?.pending() == true) {
                            nextFillAt = 0.0
                            continue
                        }
                        if (nextFillAt == 0.0) {
                            nextFillAt = now.toDouble()
                            if (!announced) {
                                announced = true
                                log(
                                    "AUDIO-DIAG: silence thresholdMs=${silencePolicy.thresholdMs()} next-tick fill" +
                                        "（避免车机把音频流判空闲，之后第一段音乐被丢）",
                                )
                            }
                        }
                        var guard = 0
                        while (running.get() &&
                            nextFillAt <= now &&
                            guard < maxFrames
                        ) {
                            if (nowMs() - lastRealFeedAt <
                                silencePolicy.thresholdMs() || ingress?.pending() == true
                            ) {
                                break // 真实 PCM 回来了，本拍不再补
                            }
                            val report = synchronized(this) {
                                if (running.get() && ingress?.pending() != true &&
                                    nowMs() - lastRealFeedAt >= silencePolicy.thresholdMs()) {
                                    dispatchSilenceLocked(silence)
                                    continuityReportLocked()
                                } else null
                            }
                            report?.let(log)
                            nextFillAt += frameMillis
                            guard++
                        }
                        // 落后太多就不追了：补的静音没必要和历史对齐，重新从当前时刻起算
                        if (nextFillAt < now) nextFillAt = now.toDouble()
                    }
                },
                "audio-silence-keepalive",
            )
        thread.isDaemon = true
        keepAliveThread = thread
        thread.start()
    }

    private fun dispatchSilenceLocked(silence: ByteArray) {
        val pcm = codec == AudioCodec.PCM
        val first = pcm && !inPcmSilence
        val tail = pcmFrames.pendingBytes
        // 仅第一次真正补静音才切断旧样本。新鲜尾部占用本次补帧额度，不多发一包。
        val keep = if (first && tail > 0 && System.nanoTime() - tailAtNs <= AudioIngressQueue.MEDIA_MAX_AGE_NS) {
            tail - tail % (CHANNELS * 2)
        } else 0
        continuity.silence(first, tail, keep)
        inPcmSilence = pcm
        if (first) {
            pcm441To480.reset()
            if (keep == 0) pcmFrames.clear()
        }
        dispatchPcm(if (keep > 0) pcmFrames.drainPadded(keep) else silence)
    }

    private fun continuityReportLocked(): String? =
        continuity.summaryIfDue()?.let { "$it codec=$codec nextSeq=$sequence nextSample=$timestamp" }

    /**
     * 直通模式下由外部注入一段 PCM（16bit 交织）。
     *
     * 会自动把任意采样率/声道数的输入重采样到 [sampleRate]/[CHANNELS]（立体声），
     * 再按固定帧长（PCM 通路=每包 [SAMPLES_PER_PACKET] 采样、AAC 通路=每帧
     * [AacLcEncoder.FRAME_SAMPLES] 采样）累积切帧后走封包/编码/发送。非直通模式
     * （采集循环在跑）时忽略——两条路径不该同时喂数据。
     *
     * @param srcPcm   输入 PCM（16bit 小端交织）
     * @param size     有效字节数
     * @param srcRate  输入采样率（<=0 时按 [sampleRate] 处理，不重采样）
     * @param srcChannels 输入声道数（1 或 2；其它按 2 处理）
     */
    /**
     * 外部注入 PCM（CarLife 直通）。
     *
     * 媒体与 TTS 可并发提交，输入队列负责复制和串行消费。
     * 组帧、编码与发送工作区的同步由 processPcm 保证，读线程不等待网络发送。
     */
    fun feedPcm(
        srcPcm: ByteArray,
        size: Int,
        srcRate: Int = 0,
        srcChannels: Int = 2,
        speech: Boolean = false,
    ) {
        if (!running.get()) return
        if (size <= 0 || size > srcPcm.size) return
        val admitted = ingress?.offer(srcPcm, size, if (srcRate > 0) srcRate else sampleRate, if (srcChannels == 1) 1 else 2, speech) == true
        if (admitted) {
            lastRealFeedAt = nowMs()
            silencePolicy.resumed() // Real PCM wins even if START was absent or delayed.
        }
        continuity.input(System.nanoTime(), admitted)
    }

    /** 唯一真实音频消费线程；与补静音共用帧/加密状态锁，读线程不等待此锁。 */
    private val stageWindow = io.github.shaonialife.carptocar.util.MediaStageWindow("audio packetSample=first-per-input-block", 50_000_000L)
    private var samplePacket = false
    private var sampledSealNs = 0L
    private var sampledSendNs = 0L

    private fun processPcm(block: AudioIngressQueue.Block, gap: Boolean) {
        val started = System.nanoTime()
        var lockWait: Long
        var paceWait = 0L
        var maxAge = 0L
        var expired = 0
        var yielded = 0
        val limit = if (block.speech) AudioIngressQueue.SPEECH_MAX_AGE_NS else AudioIngressQueue.MEDIA_MAX_AGE_NS
        val aligned = synchronized(this) {
            if (!running.get()) return
            val now = System.nanoTime()
            lockWait = now - started
            samplePacket = true; sampledSealNs = 0; sampledSendNs = 0
            inPcmSilence = false
            // 正常补静音阈值为 300 ms，恢复可能落在尾部已过龄但尚未补静音的空窗。
            val staleTail = pcmFrames.pendingBytes > 0 && now - tailAtNs > AudioIngressQueue.MEDIA_MAX_AGE_NS
            if (staleTail) expired += pcmFrames.pendingBytes
            if (gap || staleTail || block.rate != 44_100 || block.channels != resampleChannels) pcm441To480.reset()
            resampleChannels = block.channels
            if (gap || staleTail) {
                pcmFrames.clear(); passthroughBuffer.reset(); markerPending = true
            }
            val data = alignPcm(block.data, block.data.size, block.rate, block.channels)
            if (codec == AudioCodec.PCM) data else {
                processAacLocked(data)
                null
            }
        }
        // 仍由唯一消费线程同步借用整块。等待时 ingress.inFlight 保持为真，保活不能插队。
        var offset = 0
        while (aligned != null && offset < aligned.size) {
            val waiting = System.nanoTime()
            val delay = synchronized(this) {
                if (!running.get()) return
                val now = System.nanoTime()
                lockWait += now - waiting
                val at = pacer.sampleAt(block.at, offset)
                val age = now - at
                maxAge = maxOf(maxAge, age)
                val remaining = aligned.size - offset
                val pressure = now - block.at > limit && ingress?.evictedWhileBusy() == true
                val skip = if (pressure) remaining else pacer.expiredBytes(age, limit, remaining)
                if (skip > 0) {
                    // 未封包的样本不占用序号、时间戳或 nonce。队列另行统计被淘汰的其他块。
                    val discarded = skip + pcmFrames.pendingBytes
                    if (pressure) yielded += discarded else expired += discarded
                    offset += skip
                    pcmFrames.clear()
                    if (offset == aligned.size) pcm441To480.reset()
                    markerPending = true
                    return@synchronized 0L
                }
                val needed = PACKET_BYTES - pcmFrames.pendingBytes
                if (remaining >= needed) {
                    val wait = pacer.waitNs(now)
                    if (wait > 0) return@synchronized wait
                }
                if (pcmFrames.pendingBytes == 0) tailAtNs = at
                val count = minOf(remaining, needed)
                pcmFrames.feed(aligned, offset, count, forwardPcmFrame)
                offset += count
                if (count == needed) pacer.attempted(System.nanoTime(), age)
                0L
            }
            if (delay > 0) {
                val before = System.nanoTime()
                Thread.sleep(delay / 1_000_000L, (delay % 1_000_000L).toInt())
                paceWait += System.nanoTime() - before
            }
        }
        val report = synchronized(this) {
            samplePacket = false
            if (aligned != null) continuity.pcmBlock(paceWait, maxAge, expired, yielded)
            continuityReportLocked()
        }
        val finished = System.nanoTime()
        stageWindow.record(finished, lockWait, finished - started - lockWait - paceWait,
            sampledSealNs, sampledSendNs, gap || expired > 0 || yielded > 0)?.let(log)
        report?.let(log)
    }

    private fun processAacLocked(resampled: ByteArray) {
        val frameBytes = framePcmBytes
        passthroughBuffer.write(resampled, 0, resampled.size)
        while (passthroughBuffer.size() >= frameBytes) {
            val frame = passthroughBuffer.toByteArray().copyOf(frameBytes)
            val rest = passthroughBuffer.toByteArray()
            passthroughBuffer.reset()
            passthroughBuffer.write(rest, frameBytes, rest.size - frameBytes)
            dispatchPcm(frame)
        }
    }

    /**
     * 把一段 PCM 重采样到 [sampleRate] 立体声，返回新数组；无需处理时返回原输入。
     *
     * PCM 44.1k -> 48k uses continuous linear interpolation; native 48k bypasses it.
     * Other rate/codec combinations retain their existing per-block sample selection.
     */
    private fun alignPcm(
        src: ByteArray,
        size: Int,
        srcRate: Int,
        srcChannels: Int,
    ): ByteArray {
        val inRate = if (srcRate > 0) srcRate else sampleRate
        val inCh = if (srcChannels == 1) 1 else 2

        // 先处理声道：单声道 → 立体声（复制到左右）
        var rateAligned: ByteArray
        var rateChannels = inCh
        if (inCh == 1 && CHANNELS == 2) {
            val monoFrames = size / 2
            val out = ByteArray(monoFrames * 4)
            var i = 0
            var o = 0
            while (i + 1 < size) {
                val lo = src[i]
                val hi = src[i + 1]
                out[o] = lo
                out[o + 1] = hi
                out[o + 2] = lo
                out[o + 3] = hi
                i += 2
                o += 4
            }
            rateAligned = out
            rateChannels = 2
        } else {
            rateAligned = if (size == src.size) src else src.copyOf(size)
        }

        // 采样率一致直接返回
        if (inRate == sampleRate) return rateAligned

        if (codec == AudioCodec.PCM && inRate == 44_100 && sampleRate == 48_000) {
            return pcm441To480.convert(rateAligned)
        }

        // Existing sample selection for other rate/codec combinations.
        val inFrames = rateAligned.size / (rateChannels * 2)
        val outFrames = (inFrames.toLong() * sampleRate / inRate).toInt()
        val out = ByteArray(outFrames * CHANNELS * 2)
        val chBytes = CHANNELS * 2
        val inChBytes = rateChannels * 2
        for (frame in 0 until outFrames) {
            val srcPos = (frame.toLong() * inRate / sampleRate).toInt()
            val srcByte = srcPos * inChBytes
            val dstByte = frame * chBytes
            if (srcByte + inChBytes <= rateAligned.size) {
                System.arraycopy(rateAligned, srcByte, out, dstByte, inChBytes.coerceAtMost(chBytes))
            }
        }
        return out
    }

    /** 将 [feedPcm] 注入的音频封包、编码并发送。 */
    private fun dispatchPcm(pcm: ByteArray, offset: Int = 0, size: Int = pcm.size): Boolean {
        return try {
            if (codec == AudioCodec.PCM) {
                sendPayload(pcm, offset, size).also { if (!it) stop() }
            } else {
                val encoder = aacEncoder ?: return false
                val payloads = encoder.encode(pcm, size)
                val success = payloads.all { sendPayload(it) }
                if (!success) stop()
                success
            }
        } catch (error: Throwable) {
            log("AUDIO: 直通注入异常 - ${error.message}")
            stop()
            false
        }
    }

    /**
     * 停止音频。
     *
     * 收尾路径不止一条（音频发送失败、会话结束回调、手动断开），会重复调用；
     * 必须幂等——否则「已恢复手机媒体音量」会打两遍，且在用户于会话期间手动改过
     * 音量时，第二次恢复会用旧值把它覆盖回去。
     */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        running.set(false)
        ingress?.close()
        ingress = null
        aacEncoder?.stop()
        aacEncoder = null
        runCatching { socket?.close() }
        socket = null
        runCatching { syncSocket?.close() }
        syncSocket = null
        syncThread = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        synchronized(this) {
            pcmFrames.clear()
            inPcmSilence = false
            pcm441To480.reset()
            resampleChannels = 0
            passthroughBuffer.reset()
        }
        continuity.summary(System.nanoTime())?.let { log("$it final=true codec=$codec") }
        stageWindow.finish(System.nanoTime())?.let(log)
        restorePhoneMedia()
        if (syncSent > 0 && syncIcmpDeferrals > 0) {
            log(
                "AUDIO: 同步包共发出 $syncSent 个，其中 $syncIcmpDeferrals 次被车机 controlPort 的 " +
                    "ICMP 拒绝（已就地补发，锚点未丢）",
            )
        }
        log("AUDIO: 已停止（共发 $packetsSent 包 / ${bytesSent / 1024}KB）")
    }

    // ---- 音频同步包（RTP 时间戳 ↔ NTP，每秒一个） ----

    /**
     * 打开同步包套接字（连接式 UDP：连上之后才能收到 ICMP 端口不可达）。
     * 失败返回 null（例如车机下发的 controlPort 非法）。
     */
    private fun openSyncSocket(): DatagramSocket? =
        try {
            DatagramSocket().apply { connect(InetAddress.getByName(host), controlPort) }
        } catch (error: Exception) {
            log("AUDIO: 同步包套接字创建失败 - ${error.message}")
            null
        }

    /**
     * 发一个同步包。**失败不终止同步线程，也不放弃锚点**。
     *
     * 2026-10-26 实证（奥迪 MIB3）：音频 SETUP 后 1 秒，第一个同步包引发
     * `ECONNREFUSED`（车机此刻还没在 controlPort 上监听），旧实现 `catch` 后直接
     * 退出线程 —— 整场会话再没有任何同步包，RTP↔NTP 锚点永久缺失。
     *
     * 2026-11-01 实证（小米 → 奥迪 MIB3，10 分钟日志）：现象不是「一次就好」，而是
     * 恒定的「失败 1 次 → 恢复 → 失败 1 次」交替 —— 说明车机 controlPort 全程没监听，
     * 每一包都被回 ICMP 端口不可达；而连接式 UDP 把这个错误**延后一拍**上报（本次 send
     * 抛异常，说的其实是上一发）。后果是锚点密度只有设计值的一半，日志每秒刷两行。
     *
     * 现在的处理：识别出 ICMP 端口不可达后**在同一条套接字上立刻重发一次**——挂起的
     * 错误已被取走，补发必成；只有真正的发送失败（链路断）才计入连续失败。
     */
    @Synchronized
    private fun sendSyncOnce(first: Boolean): Boolean {
        val client = syncSocket ?: return false
        var deferred = false
        for (attempt in 0 until SYNC_SEND_ATTEMPTS) {
            val next = timestamp
            val current = (next - samplesPerPacket).coerceAtLeast(0L)
            try {
                val ntp = TimingServer.ntpFromNanos(System.nanoTime())
                val packet = AudioSyncPacket.build(syncSequence, current, next, ntp, first)
                client.send(DatagramPacket(packet, packet.size))
                syncSequence = (syncSequence + 1) and 0xFFFF
                syncSent++
                if (deferred) {
                    syncIcmpDeferrals++
                    if (syncIcmpDeferrals == 1L) {
                        log(
                            "AUDIO: 车机 controlPort 未监听（ICMP 端口不可达）——每包延后一拍报错，" +
                                "已就地在同一套接字补发，锚点仍每秒一包（此提示只打一次）",
                        )
                    }
                }
                if (syncFailures > 0) {
                    log("AUDIO: 同步包恢复（连续失败 $syncFailures 次后发出）——锚点重建")
                    syncFailures = 0
                }
                return true
            } catch (error: Exception) {
                if (attempt + 1 < SYNC_SEND_ATTEMPTS && isSyncIcmpRejection(error)) {
                    deferred = true
                    continue
                }
                syncFailures++
                if (syncFailures <= 3 || syncFailures % 60 == 0) {
                    log(
                        "AUDIO: 同步包发送失败（第 $syncFailures 次）- ${error.message}" +
                            "——继续每秒重试，不放弃锚点",
                    )
                }
                // 会话已收尾时不要重开（否则 socket 泄漏在 stop 之后）
                if (syncFailures % 10 == 0 && running.get()) {
                    runCatching { client.close() }
                    syncSocket = openSyncSocket()
                }
                return false
            }
        }
        return false
    }

    /**
     * 立刻补发一轮同步包，让车机重新对齐 RTP↔NTP。
     *
     * 用在「引擎音频停过一段又恢复」（来电结束、音频路由切回）之后：车机长时间收不到
     * 音频会把锚点判超时，恢复瞬间只按到达时刻猜，容易出现开头几百毫秒被丢/爆音。
     */
    @Synchronized
    fun resyncAnchor(reason: String) {
        if (!running.get() || controlPort <= 0 || syncSocket == null) return
        var sent = 0
        repeat(3) { if (sendSyncOnce(false)) sent++ }
        log("AUDIO: $reason → 补发 $sent 个同步包重新对齐车机时钟")
    }

    private fun startSyncLoop() {
        if (controlPort <= 0) {
            log("AUDIO: 车机未下发 controlPort——不发同步包（只能靠音频包自带时间戳）")
            return
        }
        val client = openSyncSocket() ?: return
        syncSocket = client
        log("AUDIO: 同步包已启用 → $host:$controlPort（每 ${SYNC_INTERVAL_MILLIS}ms 一个，建立 RTP↔NTP 锚点）")
        val worker =
            Thread(
                {
                    // 注意：**不能**在循环条件里判 `client.isClosed`——连续失败时
                    // sendSyncOnce 会把套接字关掉重开，那个判断会让线程直接退出。
                    while (running.get()) {
                        val sent = sendSyncOnce(first = !syncFirstSent)
                        if (sent && !syncFirstSent) {
                            syncFirstSent = true
                            log(
                                "AUDIO: 首个同步包已发出（X 位=1）——" +
                                    "车机若仍无声，说明它没在等这个锚点",
                            )
                        }
                        try {
                            Thread.sleep(SYNC_INTERVAL_MILLIS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                },
                "audio-sync",
            )
        worker.isDaemon = true
        worker.start()
        syncThread = worker
    }

    /** 封包 + 发送一包（同步更新 seq/ts/nonce 游标）。返回 false 表示链路已断。 */
    @Synchronized
    private fun sendPayload(payload: ByteArray, offset: Int = 0, size: Int = payload.size): Boolean {
        if (!running.get()) return false
        val client = socket ?: return false
        val sampled = samplePacket
        samplePacket = false
        val sealStarted = if (sampled) System.nanoTime() else 0L
        val wire = if (codec == AudioCodec.PCM) {
            require(size == PACKET_BYTES)
            pcmPackets.seal(payload, offset, sequence, timestamp, nonceCounter, markerPending)
        } else {
            sealPacket(payload, sequence, timestamp, nonceCounter, markerPending)
        }
        if (sampled) sampledSealNs = System.nanoTime() - sealStarted
        markerPending = false
        sequence = (sequence + 1) and 0xFFFF
        timestamp += samplesPerPacket
        nonceCounter++
        return try {
            val sendStarted = System.nanoTime()
            val written = client.write(ByteBuffer.wrap(wire))
            val sentAt = System.nanoTime()
            if (sampled) sampledSendNs = sentAt - sendStarted
            // Non-blocking UDP writes one whole datagram or zero. Zero drops this packet;
            // the RTP/nonce cursors above remain advanced. No retry and no link teardown.
            continuity.output(sentAt, sentAt - sendStarted, zeroWrite = written == 0,
                realPcm = codec == AudioCodec.PCM && !inPcmSilence)
            if (written == 0) return true
            packetsSent++
            bytesSent += written
            true
        } catch (error: IOException) {
            log("AUDIO: UDP 发送失败 - ${error.message}")
            false
        }
    }

    /** 组一个 RTP 包：明文 PCM → ChaCha20 密封 → [头][密文+tag][nonce8]。（internal：测试直测） */
    internal fun sealPacket(
        pcm: ByteArray,
        sequence: Int,
        timestamp: Long,
        nonceCounter: Long,
        marker: Boolean = false,
    ): ByteArray {
        val header = buildRtpHeader(sequence, timestamp, marker)
        // AAD = header 的 timestamp+ssrc 段（字节 4..12）——catplay "modern AAD" / DiPlay 解密同款
        val aad = header.copyOfRange(4, RTP_HEADER_LEN)
        // 关键：CarPlay 线格式的 LPCM 是**大端** s16 样本——接收端对收到的负载做
        // byteSwapS16 转回小端再喂 AudioTrack（DiPlay AndroidMediaSink.kt:1687）。
        // Android 采集是原生小端，因此这里必须换序；漏掉会得到「沙沙声」（2026-10-10 实测）。
        //
        // AAC 通路不做换序：AAC 比特流是字节流，不是 16bit 样本序列，换序会直接把
        // 比特流搅烂（车机解码失败 → 有包无声）。
        val wirePayload = if (codec == AudioCodec.AAC_LC) pcm else bigEndianS16(pcm)
        val sealed = AirPlayCrypto.chachaSeal(streamKey, AirPlayCrypto.nonce64(nonceCounter), wirePayload, aad)
        val wire = ByteArray(RTP_HEADER_LEN + sealed.size + NONCE_SIZE)
        header.copyInto(wire, 0)
        sealed.copyInto(wire, RTP_HEADER_LEN)
        // 尾部 8 字节小端 nonce（与 AirPlayCrypto.nonce64 的低 8 字节一致）
        for (index in 0 until NONCE_SIZE) {
            wire[wire.size - NONCE_SIZE + index] =
                ((nonceCounter ushr (8 * index)) and 0xFF).toByte()
        }
        return wire
    }

    private fun buildRtpHeader(
        sequence: Int,
        timestamp: Long,
        marker: Boolean = false,
    ): ByteArray {
        val header = ByteArray(RTP_HEADER_LEN)
        header[0] = 0x80.toByte() // version=2
        // PT 跟随流类型（catplay `payload_type = stream_type`）：100=PCM 通路、102=AAC 通路
        header[1] = ((if (marker) 0x80 else 0) or (streamType.toInt() and 0x7F)).toByte()
        header[2] = ((sequence ushr 8) and 0xFF).toByte()
        header[3] = (sequence and 0xFF).toByte()
        val ts = timestamp.toInt()
        header[4] = ((ts ushr 24) and 0xFF).toByte()
        header[5] = ((ts ushr 16) and 0xFF).toByte()
        header[6] = ((ts ushr 8) and 0xFF).toByte()
        header[7] = (ts and 0xFF).toByte()
        header[8] = ((ssrc ushr 24) and 0xFF).toByte()
        header[9] = ((ssrc ushr 16) and 0xFF).toByte()
        header[10] = ((ssrc ushr 8) and 0xFF).toByte()
        header[11] = (ssrc and 0xFF).toByte()
        return header
    }
}
