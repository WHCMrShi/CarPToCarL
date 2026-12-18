package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind

/** 每次接入 CarLife 都是独立的源。8240 每次重开都要从带参数的 IDR 开始。 */
internal class CarLifeSourceEvidence(
    private val clock: () -> Long,
    private val recovery: ZeroFrameRecoveryBudget,
) {
    @Volatile var lastFrameAt = -1L
        private set
    @Volatile private var reader = 0L
    @Volatile private var retired = false
    val hasPicture get() = !retired && lastFrameAt >= 0

    /** 只有当次读口的首个有效 IDR 才补足整轮恢复预算。 */
    @Synchronized fun frame(bytes: Int, kind: FrameKind, now: Long = clock()): Boolean {
        if (retired || bytes <= 0 || !kind.isPicture) return false
        val first = lastFrameAt < 0
        if (first && kind != FrameKind.IDR) return false
        if (first) recovery.reset()
        lastFrameAt = now
        return first
    }

    @Synchronized fun readerEnded() {
        lastFrameAt = -1L
        reader++
    }

    @Synchronized fun retire() { retired = true }

    /** 排队和取得控制写锁后均复核，期间允许同一源继续更新。 */
    fun lease(stillCurrent: () -> Boolean): (() -> Boolean)? {
        val owner = reader
        val valid = {
            val at = lastFrameAt
            at >= 0 && clock() - at in 0 until 10_000L && stillCurrent() && !retired && owner == reader
        }
        return valid.takeIf { it() }
    }
}
