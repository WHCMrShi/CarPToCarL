package io.github.shaonialife.carptocar.bt

/** 首次等车和离车共用一个截止时间。仅在当前请求持续失联期间计时。 */
internal class IdleBudget {
    private var waitingFor: String? = null
    var deadline = 0L
        private set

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
        return now >= deadline
    }

    private companion object { const val TIMEOUT_MS = 180_000L }
}
