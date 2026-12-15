package io.github.shaonialife.carptocar.carlife

/** 每次接入 CarLife 都是独立的源。只认该源最近的非空输入，缓存回放和提示图不计。 */
internal class CarLifeSourceEvidence(private val clock: () -> Long) {
    @Volatile private var lastFrameAt = -1L
    @Volatile private var retired = false

    fun frame(bytes: Int, now: Long = clock()) {
        if (bytes > 0) lastFrameAt = now
    }

    fun retire() { retired = true }

    /** 排队和取得控制写锁后均复核，期间允许同一源继续更新。 */
    fun lease(stillCurrent: () -> Boolean): (() -> Boolean)? {
        val valid = {
            val at = lastFrameAt
            at >= 0 && clock() - at in 0 until 10_000L && stillCurrent() && !retired
        }
        return valid.takeIf { it() }
    }
}
