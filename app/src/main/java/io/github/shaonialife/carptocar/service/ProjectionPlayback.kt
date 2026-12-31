package io.github.shaonialife.carptocar.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.Executor

/** Main thread owns session transitions. AudioTrack creation and release share one serial worker. */
internal class ProjectionPlayback(
    private val worker: Executor,
    private val main: Executor,
    private val open: () -> AutoCloseable,
    private val foreground: (Boolean) -> Unit,
    private val log: (String) -> Unit,
) {
    private var owner: Any? = null
    @Volatile private var generation = Any()
    private var promoted = false
    private var track: AutoCloseable? = null // worker only

    fun update(next: Any?) {
        if (owner === next) return
        owner = next
        val ticket = Any()
        generation = ticket
        if (promoted) {
            promoted = false
            runCatching { foreground(false) }.onFailure { log("恢复设备服务类型失败 ${it.javaClass.simpleName}") }
        }
        worker.execute {
            release()
            if (next == null || generation !== ticket) return@execute
            try {
                track = open()
            } catch (error: Exception) {
                log("静音播放启动失败 ${error.javaClass.simpleName}")
                return@execute
            }
            if (generation !== ticket) {
                release()
                return@execute
            }
            main.execute promote@{
                if (generation !== ticket) return@promote
                try {
                    foreground(true)
                    promoted = true
                    log("静音音轨已启动，前台服务已加入媒体播放")
                } catch (error: RuntimeException) {
                    log("媒体播放服务类型受限 ${error.javaClass.simpleName}，停止静音音轨")
                    worker.execute { if (generation === ticket) release() }
                }
            }
        }
    }

    private fun release() {
        val previous = track ?: return
        track = null
        runCatching { previous.close() }
            .onSuccess { log("静音音轨已释放") }
            .onFailure { log("静音音轨释放失败 ${it.javaClass.simpleName}") }
    }
}

/** Local digital silence only. No audio focus, media session or network output. */
internal fun openSilentTrack(): AudioTrack {
    val samples = ShortArray(4_800)
    val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        .build()
    val format = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(48_000)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()
    val audio = AudioTrack.Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(format)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
        .build()
    try {
        check(audio.setVolume(0f) == AudioTrack.SUCCESS)
        check(audio.write(samples, 0, samples.size) == samples.size)
        check(audio.setLoopPoints(0, samples.size, -1) == AudioTrack.SUCCESS)
        audio.play()
        check(audio.playState == AudioTrack.PLAYSTATE_PLAYING)
        return audio
    } catch (error: Exception) {
        audio.release()
        throw error
    }
}
