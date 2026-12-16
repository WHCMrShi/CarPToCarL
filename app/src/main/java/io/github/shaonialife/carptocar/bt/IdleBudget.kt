package io.github.shaonialife.carptocar.bt

/** 首次等车和离车共用一个截止时间。仅在当前请求持续失联期间计时。 */
internal class IdleBudget {
    private var waitingFor: String? = null
    @Volatile
    var deadline = 0L
        private set

    /** 重试线程只读截止时间，不更新在场证据，也不等待主线程收尾。 */
    fun isDue(now: Long): Boolean {
        val end = deadline
        return end != 0L && now >= end
    }

    fun clear() {
        waitingFor = null
        deadline = 0L
    }

    /** target 为空表示没有连接请求。重复断开和重试均不延长等待。 */
    fun expired(now: Long, target: String?, present: Boolean): Boolean {
        if (target == null || present) {
            clear()
            return false
        }
        if (!target.equals(waitingFor, ignoreCase = true)) {
            waitingFor = target
            deadline = now + TIMEOUT_MS
        }
        return isDue(now)
    }

    private companion object { const val TIMEOUT_MS = 180_000L }
}
