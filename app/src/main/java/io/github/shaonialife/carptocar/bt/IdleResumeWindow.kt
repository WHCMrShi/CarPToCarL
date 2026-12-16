package io.github.shaonialife.carptocar.bt

/** 预算已到且刚从长停顿恢复时，只给在途事件一次处理机会。 */
internal class IdleResumeWindow {
    private var lastAt: Long? = null
    private var until = 0L

    fun reset() {
        lastAt = null
        until = 0L
    }

    fun defer(now: Long, expired: Boolean, schedule: (Long) -> Unit): Boolean {
        val previous = lastAt
        lastAt = now
        if (!expired) {
            until = 0L
            return false
        }
        // 复核本身也可能迟到，不能再次延长同一轮宽限。
        if (until == 0L && previous != null && now - previous >= 10_000) {
            until = now + GRACE_MS
            schedule(GRACE_MS)
        }
        return now < until
    }

    private companion object { const val GRACE_MS = 2_000L }
}
