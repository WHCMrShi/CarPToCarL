package io.github.shaonialife.carptocar.bt

import android.content.Context

/**
 * 「靠近车机自动启动」的偏好与运行时状态（2026-10-30）。
 *
 * 此开关控制收到目标车机蓝牙连接事件时是否自动连接。
 */
object CarApproachPrefs {
    /**
     * 默认关闭；用户开启且已指定目标车机后才可能触发。
     * 已保存的用户选择优先于默认值。
     */
    const val DEFAULT_ENABLED = false

    private const val PREFS_NAME = "settings"
    private const val KEY_ENABLED = "car_approach_autostart"
    private const val KEY_LAST_TRIGGER = "car_approach_last_trigger_at"
    private const val KEY_SUPPRESSED = "car_approach_suppressed"
    private const val KEY_SUPPRESSED_AT = "car_approach_suppressed_at"
    private const val KEY_BATTERY_PROMPT_AT = "car_approach_battery_prompt_at"
    private const val KEY_OVERLAY_PROMPT_AT = "car_approach_overlay_prompt_at"
    private const val KEY_ACL_CONNECTED = "car_approach_acl_connected"
    @Volatile private var observedAddress: String? = null
    @Volatile private var observedConnected = false
    fun clearAclObservation() { observedConnected = false; observedAddress = null }

    /**
     * 「请把本应用加入电池优化白名单」的提醒间隔：7 天。
     * 太长会让用户永远错过（一旦被限流，功能就是静默失效，他自己看不出来）；
     * 太短会变成骚扰。拨动开关时不受此限（force）。
     */
    const val BATTERY_PROMPT_INTERVAL_MILLIS = 7L * 24 * 3_600_000

    fun enabled(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply { if (!enabled) remove(KEY_LAST_TRIGGER) }
            .apply()
    }

    internal fun isCurrent(context: Context, trigger: Long) = CarApproachPolicy.isCurrent(
        trigger, lastTriggerAt(context), enabled(context), aclConnected(context), suppressed(context),
    )

    /** 上次触发时刻（墙钟毫秒，0 = 从未触发）。 */
    fun lastTriggerAt(context: Context): Long =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_TRIGGER, 0L)

    fun markTriggered(
        context: Context,
        at: Long = System.currentTimeMillis(),
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_TRIGGER, at)
            .apply()
    }

    /** Current-process, current-target ACL evidence only; persisted values are historical diagnostics. */
    fun aclConnected(context: Context): Boolean = observedConnected &&
        TargetDevicePrefs.get(context)?.address?.equals(observedAddress, ignoreCase = true) == true

    fun setAclConnected(
        context: Context,
        connected: Boolean,
    ) {
        observedAddress = TargetDevicePrefs.get(context)?.address
        observedConnected = connected
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ACL_CONNECTED, connected)
            .apply()
    }

    /**
     * 用户手动断开/取消后置位：同一段停车期间不再自动拉起。
     * 车机蓝牙链路断开（ACL_DISCONNECTED，通常意味着人离开了车）时自动清除。
     *
     * ## 为什么要带时限（2026-10-30 补）
     *
     * 这个标记原本只在 ACL 断开时清除。可是「人在车上把 App 关掉」之后，蓝牙链路
     * **一直连着**、不会再有 ACL_DISCONNECTED，标记就永远不清——用户还在车里，
     * 却再也等不到自动拉起（连车机重启、信号抖动都唤不醒）。所以给一个
     * [CarApproachPolicy.SUPPRESS_AFTER_MANUAL_STOP_MILLIS] 的窗口：
     * 该窗口内安静（防「断了又立刻被拉起」的死循环），过了窗口自然失效。
     * 用户主动打开 App 时也会立刻清除（见 MainActivity）——他显然是想用了。
     */
    fun suppressed(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CarApproachPolicy.suppressionActive(
            suppressed = prefs.getBoolean(KEY_SUPPRESSED, false),
            suppressedAt = prefs.getLong(KEY_SUPPRESSED_AT, 0L),
            now = now,
        )
    }

    fun setSuppressed(
        context: Context,
        suppressed: Boolean,
        at: Long = System.currentTimeMillis(),
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SUPPRESSED, suppressed)
            .putLong(KEY_SUPPRESSED_AT, if (suppressed) at else 0L)
            .apply()
    }

    /** 距上次提醒电池优化是否已超过 [BATTERY_PROMPT_INTERVAL_MILLIS]（从未提醒过 = true）。 */
    fun batteryPromptDue(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val last =
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_BATTERY_PROMPT_AT, 0L)
        if (last <= 0L) return true
        val elapsed = now - last
        // 系统时间被往回调时 elapsed 为负：当作刚提醒过，别趁乱再弹
        return elapsed >= BATTERY_PROMPT_INTERVAL_MILLIS
    }

    fun markBatteryPrompt(
        context: Context,
        at: Long = System.currentTimeMillis(),
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_BATTERY_PROMPT_AT, at)
            .apply()
    }

    /**
     * 「显示在其他应用上层」的提醒（同样 7 天节流）。
     *
     * 这条权限在这个项目里有两副面孔：暗幕（ScreenDimmer）用它盖住屏幕，
     * 而 Android 10+ 的**后台启动界面**豁免也认它——没有它，车机靠近时
     * `startActivity` 会被系统**静默拦下**：日志写着「已拉起」，屏幕上什么都没有
     * （2026-10-30 实测：SYSTEM_ALERT_WINDOW 的拒绝时刻与触发时刻完全吻合）。
     */
    fun overlayPromptDue(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val last =
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_OVERLAY_PROMPT_AT, 0L)
        if (last <= 0L) return true
        return now - last >= BATTERY_PROMPT_INTERVAL_MILLIS
    }

    fun markOverlayPrompt(
        context: Context,
        at: Long = System.currentTimeMillis(),
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_OVERLAY_PROMPT_AT, at)
            .apply()
    }
}
