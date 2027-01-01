package io.github.shaonialife.carptocar.iap2

/** 每条链路独立去重；状态锁不跨越发送 IO，退订/退役不能等待阻塞写。 */
internal class NowPlayingUpdates {
    private var subscribed = false
    private var generation = 0L
    private var sending: Long? = null
    private var last: CarPlayNowPlaying? = null

    @Synchronized
    fun subscribe() {
        generation++
        subscribed = true
        last = null
    }

    @Synchronized
    fun unsubscribe() {
        generation++
        subscribed = false
        last = null
    }

    /** 在分配封面 ID 前判断是否需要清屏。首次订阅无内容沿用原空态响应。 */
    @Synchronized
    fun resolve(value: CarPlayNowPlaying?): CarPlayNowPlaying? = when {
        value === Iap2NowPlaying.IDLE && last == null -> null
        value == null && last?.localSource == true -> Iap2NowPlaying.IDLE
        else -> value
    }

    fun push(value: CarPlayNowPlaying, send: (elapsedOnly: Boolean) -> Boolean): Boolean {
        val elapsedOnly: Boolean
        val version = synchronized(this) {
            if (!subscribed || value == last || sending == generation) return false
            elapsedOnly = last?.copy(elapsedMs = value.elapsedMs) == value
            generation.also { sending = it }
        }
        var success = false
        try {
            success = send(elapsedOnly)
            return success
        } finally {
            synchronized(this) {
                if (sending == version) sending = null
                // 旧代发送即使稍后完成，也不得污染新订阅的缓存。
                if (generation == version && success) last = value
            }
        }
    }
}
