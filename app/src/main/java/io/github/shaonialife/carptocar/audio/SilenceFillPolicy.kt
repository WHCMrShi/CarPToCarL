package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.Q4HeadUnit

/** Only controls silence fill; never controls real PCM admission or connection recovery. */
internal class SilenceFillPolicy {
    @Volatile private var stopped = false
    fun engineStopped() { stopped = true }
    fun resumed() { stopped = false }
    // STOP is advisory and shared by media/TTS. Do not insert silence into fresh real input.
    fun thresholdMs(): Long = if (stopped) 50L else 300L

    // 正常播放仍每 100 ms 检查一次。持续补 PCM 时每半个预缓冲周期补一次，留出调度余量。
    fun tickMs(fillingPcm: Boolean): Long = if (fillingPcm) Q4HeadUnit.PCM_PREBUFFER_MS / 2 else 100L

    // 调度停顿后不一次补出超过一个预缓冲时长的旧静音。
    fun maxPcmFrames(sampleRate: Int): Int =
        (Q4HeadUnit.PCM_PREBUFFER_MS * sampleRate / (1_000L * AudioSender.SAMPLES_PER_PACKET)).toInt()
}
