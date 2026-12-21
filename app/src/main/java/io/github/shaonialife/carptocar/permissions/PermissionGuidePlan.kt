package io.github.shaonialife.carptocar.permissions

import android.Manifest.permission
import android.os.Build

/** Stable steps persisted before leaving the app, so a denied/skipped step never loops. */
internal object PermissionGuidePlan {
    const val INTRO = 0
    const val RUNTIME = 1
    const val OVERLAY = 2
    const val BATTERY = 3
    const val MEDIA = 4
    // 已完成引导的安装保存了 5，升级时仍然跳过引导。
    const val DONE = 5
    // 6 曾用于电话权限。只在主动开启靠近连接时核对厂商开关。
    const val APP_START = 7

    fun missingRuntime(approach: Boolean = false, granted: (String) -> Boolean): List<String> = buildList {
        add(permission.BLUETOOTH_CONNECT)
        if (!approach) add(permission.BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT >= 33) {
            add(permission.NEARBY_WIFI_DEVICES)
            add(permission.POST_NOTIFICATIONS)
        }
        if (!granted(permission.ACCESS_FINE_LOCATION)) {
            add(permission.ACCESS_COARSE_LOCATION)
            add(permission.ACCESS_FINE_LOCATION)
        }
        if (!approach) {
            add(permission.READ_PHONE_STATE)
            add(permission.ANSWER_PHONE_CALLS)
        }
    }.filterNot(granted)

    fun runtimeRequest(missing: List<String>, attempted: Set<String>): List<String> {
        val request = missing.filterNot { it in attempted }
        return if (permission.ACCESS_FINE_LOCATION in request && permission.ACCESS_COARSE_LOCATION !in request) {
            request + permission.ACCESS_COARSE_LOCATION
        } else request
    }

    fun next(step: Int, approach: Boolean = false): Int =
        if (approach && step == BATTERY) APP_START else (step + 1).coerceAtMost(DONE)
}
