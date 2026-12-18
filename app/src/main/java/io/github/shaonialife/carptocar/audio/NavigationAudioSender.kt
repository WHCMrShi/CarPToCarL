package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.airplay.AirPlayClient
import io.github.shaonialife.carptocar.airplay.TimingServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Type 101 PCM sender with separate packetization and RTP pacing. */
internal class NavigationAudioSender(
    private val host: String,
    private val stream: AirPlayClient.AudioStreamInfo,
    private val log: (String) -> Unit,
    private val ducking: NavigationPromptDucking? = null,
) : AutoCloseable {
    private data class Block(
        val pcm: ByteArray,
        val rate: Int,
        val channels: Int,
        val source: Any,
        val generation: Int,
        override val pcmAtNs: Long,
        override val hasSignal: Boolean,
        val depth: Int,
        val queueFullBefore: Int,
        val signalDropsBefore: Int,
        val invalidBefore: Int,
    ) : NavigationPcm

    private sealed interface RtpWork {
        data class Packet(
            val payload: ByteArray,
            override val pcmAtNs: Long,
            val startsPrompt: Boolean,
            override val hasSignal: Boolean,
        ) : RtpWork, NavigationPcm
        data class End(val prompt: NavigationPromptStats?) : RtpWork
    }

    // 入队、淘汰和出队共用发送器锁。等待输入时释放锁，替换队内块不改变许可数。
    private val queue = ArrayDeque<Block>()
    private val available = Semaphore(0)
    private val rejected = AtomicInteger()
    private val rtpLock = Object()
    private val rtpQueue = ArrayDeque<RtpWork>()
    private var queueFull = 0
    private var signalDrops = 0
    private var invalid = 0
    @Volatile private var closed = false
    internal val isClosed: Boolean get() = closed
    private var unsupportedFormat: Triple<Int, Int, Int>? = null
    private var firstInput = true
    private var loggedClosedInput = false
    private val worker = Thread(::run, "q4-alt-audio").apply { isDaemon = true }
    private val rtpWorker = Thread(::runRtp, "q4-alt-audio-rtp").apply { isDaemon = true }

    fun start() = worker.start()

    @Synchronized
    fun offer(pcm: ByteArray, size: Int, rate: Int, channels: Int, bits: Int, source: Any, generation: Int) {
        if (closed) {
            if (!loggedClosedInput) log("ALT-AUDIO-PROBE: dropped 9241 PCM because the 101 sender stopped")
            loggedClosedInput = true
            return
        }
        if (rate !in 8_000..192_000 || channels !in 1..2 || bits != 16) {
            invalid++
            val format = Triple(rate, channels, bits)
            if (format != unsupportedFormat) log("ALT-AUDIO-PROBE: unsupported TTS input ${rate}Hz ${channels}ch ${bits}bit")
            unsupportedFormat = format
            return
        }
        unsupportedFormat = null
        val frameBytes = channels * 2
        if (size !in frameBytes..minOf(pcm.size, rate / 5 * frameBytes) || size % frameBytes != 0) {
            invalid++
            reject("invalid PCM block bytes=$size for ${rate}Hz ${channels}ch")
            return
        }
        val atNs = System.nanoTime()
        val hasSignal = pcm.hasPcmSignal(size)
        val full = queue.size >= MAX_INPUT_BLOCKS
        if (full) {
            val removed = queue.evictNavigationPcm(hasSignal, atNs - MAX_AUDIO_AGE_NS) {
                it.takeIf { block ->
                    block.source === source && block.generation == generation &&
                        block.rate == rate && block.channels == channels
                }
            }
            queueFull += 1 + (removed?.queueFullBefore ?: 0)
            signalDrops += (removed?.signalDropsBefore ?: 0) + if (removed?.hasSignal ?: hasSignal) 1 else 0
            invalid += removed?.invalidBefore ?: 0
            reject("9241 queue full")
            if (removed == null) return
        }
        // offer is serialized. Carry preceding rejections with the block, even when RTP lags a prompt behind.
        queue.addLast(Block(pcm.copyOf(size), rate, channels, source, generation, atNs, hasSignal,
            queue.size + 1, queueFull, signalDrops, invalid))
        if (!full) available.release()
        queueFull = 0
        signalDrops = 0
        invalid = 0
        if (firstInput) {
            firstInput = false
            log("ALT-AUDIO-PROBE: first 9241 PCM ${rate}Hz ${channels}ch s16, bytes=$size")
        }
    }

    @Synchronized
    private fun takeTrailingRejections(prompt: NavigationPromptStats) {
        if (queue.isNotEmpty()) return
        prompt.inputQueueDrops += queueFull
        prompt.inputSignalDrops += signalDrops
        prompt.invalidInput += invalid
        queueFull = 0
        signalDrops = 0
        invalid = 0
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        queue.clear()
        synchronized(rtpLock) { rtpQueue.clear() }
        val caller = Thread.currentThread()
        if (caller !== worker) worker.interrupt()
        if (caller !== rtpWorker) rtpWorker.interrupt()
        ducking?.close()
    }

    private fun reject(reason: String) {
        val dropped = rejected.incrementAndGet()
        if (dropped <= 3) log("ALT-AUDIO-PROBE: dropped 9241 PCM: $reason, discarded=$dropped")
    }

    private fun run() {
        try {
            if (!closed) {
                log("ALT-AUDIO-PROBE: PCM rate=$SAMPLE_RATE channels=1 bits=16 samplesPerPacket=$FRAME_SAMPLES")
                rtpWorker.start()
                OboeSpeechResampler().use(::packetizeSpeech)
            }
        } catch (_: InterruptedException) {
            // Normal session retirement.
        } catch (error: Exception) {
            if (!closed) log("ALT-AUDIO-PROBE: sender stopped: ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            close()
        }
    }

    private fun runRtp() {
        try {
            DatagramChannel.open().use { data ->
                data.configureBlocking(false)
                data.connect(InetSocketAddress(host, stream.dataPort))
                DatagramChannel.open().use { control ->
                    control.configureBlocking(false)
                    if (stream.controlPort != 0) control.connect(InetSocketAddress(host, stream.controlPort))
                    sendSpeech(data, control)
                }
            }
        } catch (_: InterruptedException) {
            // Normal session retirement.
        } catch (error: Exception) {
            if (!closed) log("ALT-AUDIO-PROBE: RTP sender stopped: ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            close()
        }
    }

    private fun sendSpeech(data: DatagramChannel, control: DatagramChannel) {
        val sealer = PcmPacketSealer(stream.streamKey, 101, PACKET_BYTES)
        var packetCount = 0L
        var output = NavigationPromptOutput()
        var firstPacket = true
        var sampleTime = 0L
        var deadline = 0L
        var lastSync = 0L
        var syncSequence = 0
        var lastPacketEndNs: Long? = null
        var silentPackets = 0
        val origin = System.nanoTime()

        fun endSegment() {
            // 空段不覆盖前一段已安排的恢复。连续补零时也必须能结束压低。
            lastPacketEndNs?.let { ducking?.end(it) }
            lastPacketEndNs = null
            firstPacket = true
            silentPackets = 0
        }

        while (!closed) {
            val work = synchronized(rtpLock) {
                while (!closed && rtpQueue.isEmpty()) rtpLock.wait()
                if (closed) return
                rtpQueue.removeFirst()
            }
            when (work) {
                is RtpWork.End -> {
                    endSegment()
                    if (work.prompt != null) {
                        log(work.prompt.summary(output))
                        output = NavigationPromptOutput()
                    }
                }
                is RtpWork.Packet -> {
                    if (work.startsPrompt) endSegment()
                    if (!work.hasSignal) {
                        // 重采样之后再判数字静音。没有写出过非零样本时，不发前导零包或请求压低。
                        val action = if (lastPacketEndNs == null) NavigationSilence.TRIM else synchronized(rtpLock) {
                            rtpQueue.navigationSilence(maxOf(System.nanoTime(), deadline) - MAX_AUDIO_AGE_NS, FRAME_NS,
                                silentPackets >= MAX_SILENT_TAIL) {
                                (it as? RtpWork.Packet)?.takeUnless { packet -> packet.startsPrompt }
                            }
                        }
                        if (action != NavigationSilence.KEEP) {
                            if (action == NavigationSilence.END) endSegment()
                            output.skippedSilence++
                            continue
                        }
                        silentPackets++
                    }
                    // 首包需要新标记，但换源时仍须等上一包的时间槽结束。
                    val wait = deadline - System.nanoTime()
                    val expiresBeforeSend = packetCount > 0 && deadline - work.pcmAtNs > MAX_AUDIO_AGE_NS
                    if (packetCount > 0 && wait > 0 && !expiresBeforeSend) {
                        TimeUnit.NANOSECONDS.sleep(wait)
                    }
                    if (closed) return
                    val sentAt = System.nanoTime()
                    val pcmAge = sentAt - work.pcmAtNs
                    if (expiresBeforeSend || pcmAge > MAX_AUDIO_AGE_NS) {
                        output.expired(work.hasSignal)
                        if (!firstPacket) sampleTime += FRAME_SAMPLES
                        continue
                    }
                    if (firstPacket) {
                        val elapsedFrames = (sentAt - origin) / FRAME_NS
                        sampleTime = maxOf(sampleTime, elapsedFrames * FRAME_SAMPLES)
                        deadline = sentAt
                        output.markerPending = true
                    }
                    if (control.isConnected && (firstPacket || sentAt - lastSync >= 1_000_000_000L)) {
                        val sync = AudioSyncPacket.build(syncSequence++, sampleTime, sampleTime + FRAME_SAMPLES,
                            TimingServer.ntpFromNanos(sentAt), firstPacket)
                        try {
                            if (control.write(ByteBuffer.wrap(sync)) == 0) output.syncFailures++
                        } catch (_: IOException) {
                            output.syncFailures++
                        }
                        lastSync = sentAt
                    }
                    val wire = sealer.seal(work.payload, 0, packetCount.toInt(), sampleTime, packetCount + 1, output.markerPending)
                    val written = data.write(ByteBuffer.wrap(wire))
                    val completedNs = System.nanoTime()
                    output.write(written, completedNs, work.hasSignal)
                    if (written > 0) {
                        if (work.hasSignal) silentPackets = 0
                        if (lastPacketEndNs == null) {
                            ducking?.begin()
                            val ageUs = (completedNs - work.pcmAtNs) / 1_000
                            log("ALT-AUDIO-PROBE: first RTP of prompt bytes=${work.payload.size} sampleTime=$sampleTime pcmAgeUs=$ageUs")
                        }
                        lastPacketEndNs = completedNs + FRAME_NS
                    }
                    packetCount++
                    sampleTime += FRAME_SAMPLES
                    // 调度停顿超过一包时从当前时刻重新计时，避免恢复后立即连发两包。
                    deadline = if (sentAt - deadline >= FRAME_NS) sentAt + FRAME_NS else deadline + FRAME_NS
                    firstPacket = false
                }
            }
        }
    }

    private fun packetizeSpeech(resampler: OboeSpeechResampler) {
        // Warm the 16 kHz mono path on this worker. Silence stays local and leaves zero filter history.
        val startNs = System.nanoTime()
        try {
            resampler.process(ByteArray(1024), 16_000, 1)
            log("ALT-AUDIO-PROBE: 9241 warmupUs=${(System.nanoTime() - startNs) / 1_000}")
        } catch (error: IllegalStateException) {
            // 48 kHz passthrough still works without Oboe.
            resampler.reset()
            log("ALT-AUDIO-PROBE: 9241 warmup skipped: ${error.message}")
        }
        val frame = ByteBuffer.allocate(PACKET_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        var previous: Block? = null
        var frameAtNs = 0L
        var nextId = 1L
        var current: NavigationPromptStats? = null
        var startsPrompt = true
        var canFlushTail = false
        var loggedRate = 0
        var loggedChannels = 0

        fun queuePacket(prompt: NavigationPromptStats) {
            if (prompt.packetized++ == 0) prompt.firstPacketNs = System.nanoTime()
            val hasSignal = frame.array().hasPcmSignal()
            if (startsPrompt && !hasSignal) {
                // 首包标记留给首个非零包。已组成过完整帧，后续不足一包的尾音仍可在自然结束时补齐。
                prompt.leadingSilence++
                canFlushTail = true
                frame.clear()
                return
            }
            val accepted = synchronized(rtpLock) {
                if (closed) return
                if (rtpQueue.size >= MAX_PENDING_RTP) {
                    val removed = if (startsPrompt) null else {
                        rtpQueue.evictNavigationPcm(hasSignal, System.nanoTime() - MAX_AUDIO_AGE_NS) {
                            (it as? RtpWork.Packet)?.takeUnless { packet -> packet.startsPrompt }
                        } as? RtpWork.Packet
                    }
                    prompt.rtpQueueDrops++
                    if (removed?.hasSignal ?: hasSignal) prompt.rtpSignalDrops++
                    if (removed == null) return@synchronized false
                }
                rtpQueue.addLast(RtpWork.Packet(frame.array().copyOf(), frameAtNs, startsPrompt, hasSignal))
                prompt.rtpQueuePeak = maxOf(prompt.rtpQueuePeak, rtpQueue.size)
                rtpLock.notify()
                true
            }
            frame.clear()
            if (accepted) {
                startsPrompt = false
                canFlushTail = true
            }
        }

        fun endPrompt(prompt: NavigationPromptStats?) {
            val coalesced = synchronized(rtpLock) {
                if (closed) return
                val last = rtpQueue.lastOrNull()
                if (last is RtpWork.End && last.prompt == null && prompt != null) {
                    // 换代后只有前导静音，沿用前一段的写入统计并在同一个位置结算。
                    rtpQueue[rtpQueue.lastIndex] = RtpWork.End(prompt)
                    false
                } else if (last is RtpWork.End) true else {
                    rtpQueue.addLast(RtpWork.End(prompt))
                    rtpLock.notify()
                    false
                }
            }
            startsPrompt = true
            canFlushTail = false
            // Adjacent Ends share the original slot. No packet from this prompt entered the RTP queue.
            if (coalesced && prompt != null) log(prompt.summary(NavigationPromptOutput()))
        }

        while (!closed) {
            val prior = previous
            val ready = if (current == null) {
                available.acquire()
                true
            } else available.tryAcquire(IDLE_MS, TimeUnit.MILLISECONDS)
            val block = if (ready) synchronized(this) {
                if (closed) return
                queue.removeFirst()
            } else null
            if (block == null) {
                val prompt = current ?: continue
                takeTrailingRejections(prompt)
                if (canFlushTail && frame.position() > 0) {
                    // Natural idle only. Keep the original PCM age and never replay bytes from the prior packet.
                    frame.array().fill(0, frame.position())
                    queuePacket(prompt)
                } else {
                    prompt.tailSamples += frame.position() / 2
                    frame.clear()
                }
                // A run of stale input already queued its End. Do not trigger ducking a second time.
                if (prior == null) log(prompt.summary(NavigationPromptOutput())) else endPrompt(prompt)
                resampler.reset()
                previous = null
                current = null
                continue
            }
            val readNs = System.nanoTime()
            val prompt = current ?: NavigationPromptStats(nextId++, block.pcmAtNs, readNs).also { current = it }
            prompt.inputBlocks++
            prompt.inputQueuePeak = maxOf(prompt.inputQueuePeak, block.depth)
            prompt.inputQueueDrops += block.queueFullBefore
            prompt.inputSignalDrops += block.signalDropsBefore
            prompt.invalidInput += block.invalidBefore
            if (readNs - block.pcmAtNs > MAX_AUDIO_AGE_NS) {
                prompt.staleBlocks++
                if (block.hasSignal) prompt.staleSignalBlocks++
                prompt.tailSamples += frame.position() / 2
                frame.clear()
                resampler.reset()
                previous = null
                if (prior == null) {
                    endPrompt(null)
                } else {
                    takeTrailingRejections(prompt)
                    endPrompt(prompt)
                    current = null
                }
                continue
            }
            if (prior != null && (prior.source !== block.source || prior.generation != block.generation ||
                    prior.rate != block.rate || prior.channels != block.channels)
            ) {
                prompt.tailSamples += frame.position() / 2
                frame.clear()
                resampler.reset()
                // 新来源即使一直补零，也不能继续压低上一段的音乐。
                if (!startsPrompt) endPrompt(null)
                canFlushTail = false
            }
            previous = block
            val pcm = ByteBuffer.wrap(block.pcm).order(ByteOrder.LITTLE_ENDIAN)
            fun write(sample: Short) {
                if (frame.position() == 0) frameAtNs = block.pcmAtNs
                frame.putShort(sample)
                if (!frame.hasRemaining()) queuePacket(prompt)
            }
            if (block.rate == SAMPLE_RATE) {
                while (pcm.hasRemaining() && !closed) {
                    val left = pcm.short.toInt()
                    if (block.channels == 1) {
                        prompt.inputPeak = maxOf(prompt.inputPeak, kotlin.math.abs(left))
                        write(left.toShort())
                    } else {
                        val right = pcm.short.toInt()
                        prompt.inputPeak = maxOf(prompt.inputPeak, kotlin.math.abs(left), kotlin.math.abs(right))
                        write(((left + right) / 2).toShort())
                    }
                }
            } else {
                while (pcm.hasRemaining() && !closed) {
                    prompt.inputPeak = maxOf(prompt.inputPeak, kotlin.math.abs(pcm.short.toInt()))
                }
                if (!closed) {
                    val first = prompt.firstResampleUs == null
                    val start = if (first) System.nanoTime() else 0L
                    val resampled = resampler.process(block.pcm, block.rate, block.channels)
                    if (first) prompt.firstResampleUs = (System.nanoTime() - start) / 1_000
                    while (resampled.hasRemaining() && !closed) write(resampled.short)
                    if (loggedRate != block.rate || loggedChannels != block.channels) {
                        log("ALT-AUDIO-PROBE: 9241 resampler=Oboe Best ${block.rate}Hz ${block.channels}ch -> 48000Hz mono s16")
                    }
                }
            }
            loggedRate = block.rate
            loggedChannels = block.channels
        }
    }

    companion object {
        private const val SAMPLE_RATE = OboeSpeechResampler.OUTPUT_RATE
        private const val FRAME_SAMPLES = AudioSender.SAMPLES_PER_PACKET
        private const val PACKET_BYTES = FRAME_SAMPLES * 2
        private const val FRAME_NS = FRAME_SAMPLES * 1_000_000_000L / SAMPLE_RATE
        private const val MAX_AUDIO_AGE_NS = 250_000_000L
        private const val IDLE_MS = 60L
        private const val MAX_SILENT_TAIL = (IDLE_MS * 1_000_000L / FRAME_NS).toInt()
        private const val MAX_INPUT_BLOCKS = 8
        private const val MAX_PENDING_RTP = (MAX_AUDIO_AGE_NS / FRAME_NS).toInt()
    }
}
