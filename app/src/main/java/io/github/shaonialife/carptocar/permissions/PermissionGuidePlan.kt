package io.github.shaonialife.carptocar.permissions

/** Stable steps persisted before leaving the app, so a denied/skipped step never loops. */
internal object PermissionGuidePlan {
    const val INTRO = 0
    const val RUNTIME = 1
    const val OVERLAY = 2
    const val BATTERY = 3
    const val MEDIA = 4
    // 已完成引导的安装保存了 5，升级时仍然跳过引导。
    const val DONE = 5
    const val PHONE = 6

    fun unasked(missing: List<String>, attempted: Set<String>): List<String> =
        missing.filterNot { it in attempted }

    fun runtimeRequest(missing: List<String>, attempted: Set<String>): List<String> {
        val request = unasked(missing, attempted)
        val fine = "android.permission.ACCESS_FINE_LOCATION"
        val coarse = "android.permission.ACCESS_COARSE_LOCATION"
        return if (fine in request && coarse !in request) request + coarse else request
    }

    fun next(step: Int): Int = when (step) {
        MEDIA -> PHONE
        PHONE, DONE -> DONE
        else -> step + 1
    }
}
