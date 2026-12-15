package io.github.shaonialife.carptocar.video

import android.content.Context

/**
 * 会话建立瞬间**首帧从哪来**的策略。
 *
 * ## 背景（两轮实车对着看）
 *
 * 2026-11-06 18:36 同源项目（AMCar 1.0.17）在一台奥迪 CL39 上成功的日志：
 *
 * ```
 * 18:36:08.224 AIRPLAY: ✓ RECORD 完成——会话已激活
 * 18:36:08.228 VIDEO: 帧 #1 9394B (key) 已发送      ← RECORD 后 4 毫秒
 * 18:36:08.247 CARLIFE: 已补 39 帧历史画面（实际推送 39）
 * ```
 *
 * 我们同日 16:44（奥迪 3810 / CL3D）：
 *
 * ```
 * 16:44:39.649 AIRPLAY: ✓ RECORD 完成——会话已激活
 * 16:44:44.662 VIDEO: 直通模式启动
 * 16:44:45.181 VIDEO: 帧 #1 178771B (key) 已发送    ← RECORD 后 5.5 秒
 * ```
 *
 * 默认从当前 HU 已配好 SPS/PPS 的 IDR 起播。关闭偏好则等实时 IDR。
 * 以上间隔来自不同环境，只是历史样本，不能推出固定让屏时限。
 *
 * 偏好 `first_frame_policy_v1`：出问题可一键回退，不必重新出包。
 */
object FirstFramePolicy {
    private const val PREFS = "first_frame_policy_v1"
    private const val KEY_CACHED_GOP = "use_cached_gop"

    /** 本构建的默认值：立即起播（对齐 AMCar 的实车行为）。 */
    internal const val DEFAULT_USE_CACHED_GOP = true

    /**
     * true = RECORD 后用缓存关键帧立即起播；false = 等引擎当期 IDR（1.2.25 行为）。
     * 进程启动时载入一次，会话建立时读取。
     */
    @Volatile
    var useCachedGop: Boolean = DEFAULT_USE_CACHED_GOP
        private set

    fun load(context: Context) {
        useCachedGop =
            context
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_CACHED_GOP, DEFAULT_USE_CACHED_GOP)
    }

    fun save(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CACHED_GOP, enabled)
            .apply()
        useCachedGop = enabled
    }

    /** 给运行日志用的一句话。 */
    fun describe(): String =
        if (useCachedGop) {
            "缓存关键帧立即起播（仅同源 SPS/PPS + IDR）"
        } else {
            "等引擎当期 IDR（1.2.25 行为；RECORD 后可能空等数秒）"
        }

    /** 帧类别由当前 HU 的解析结果决定，接屏时再核对缓存归属。 */
    fun shouldReplay(
        policyEnabled: Boolean = useCachedGop,
        firstFrameIsConfiguredIdr: Boolean,
        sameSource: Boolean,
    ): Boolean = policyEnabled && firstFrameIsConfiguredIdr && sameSource

    /** Local source health only, never peer-display confirmation; watchdog recovery remains armed. */
    internal fun shouldKeepEncoderAfterReplay(
        replayed: Boolean,
        cachedFrames: Int,
        writtenFrames: Int,
        sameSource: Boolean,
        sourceAgeMs: Long?,
        gopAgeMs: Long?,
    ): Boolean = replayed && cachedFrames > 0 && writtenFrames == cachedFrames && sameSource &&
        sourceAgeMs != null && sourceAgeMs in 0..1_000L &&
        gopAgeMs != null && gopAgeMs in 0..3_000L

}
