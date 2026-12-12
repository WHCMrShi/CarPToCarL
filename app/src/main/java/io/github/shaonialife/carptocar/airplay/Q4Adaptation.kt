package io.github.shaonialife.carptocar.airplay

import android.content.Context

/** 每次新建 AirPlay 客户端读取一次，改动不能在播放中途改变协商和发送行为。 */
internal class Q4Adaptation(private val enabled: Set<Option>) {
    enum class Option(val label: String, val defaultOn: Boolean = true) {
        FIRST_MARKER("首次探测就开始协商"),
        MEDIA_200("音乐预缓冲从 250 缩短到 200 ms"),
        NAV_200("导航预缓冲从 250 缩短到 200 ms"),
        FOLLOW_NAV("音乐恢复时间跟随导航预缓冲", defaultOn = false),
        SKIP_OLD_IDR("画面更新后不再补发旧关键帧"),
        ONE_HID("每阶段只发一次输入模式"),
    }

    val firstMarker = Option.FIRST_MARKER in enabled
    val suppressStaleIdleIdr = Option.SKIP_OLD_IDR in enabled
    val mediaMs = if (Option.MEDIA_200 in enabled) 200L else 250L
    val navigationMs = if (Option.NAV_200 in enabled) 200L else 250L

    // 预缓冲和音乐恢复分开测试，避免在导航尾音播放时提早解除压低。
    fun restoreDelayMs(requestMs: Long): Long =
        if (Option.FOLLOW_NAV in enabled) requestMs else requestMs.coerceAtLeast(250L)

    fun inputDevices(uuids: List<String>): List<String> =
        if (Option.ONE_HID in enabled) listOfNotNull(uuids.firstOrNull { it.isNotBlank() }) else uuids

    fun selected(option: Option): Boolean = option in enabled

    fun description() = "firstMarker=$firstMarker mediaMs=$mediaMs navMs=$navigationMs " +
        "restoreMs=${restoreDelayMs(navigationMs)} skipOldIdr=$suppressStaleIdleIdr oneHid=${Option.ONE_HID in enabled}"

    companion object {
        private const val PREFS = "q4_p3873"

        fun load(context: Context?): Q4Adaptation {
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return Q4Adaptation(Option.entries.filterTo(mutableSetOf()) {
                prefs?.getBoolean(it.name, it.defaultOn) ?: it.defaultOn
            })
        }

        fun save(context: Context, checked: BooleanArray) {
            val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            Option.entries.forEach { edit.putBoolean(it.name, checked[it.ordinal]) }
            edit.apply()
        }
    }
}
