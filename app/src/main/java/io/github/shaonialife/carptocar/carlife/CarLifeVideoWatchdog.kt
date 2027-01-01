package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind

/** 从版本匹配后开始计时。只有一条读口真正出图，才结束连续无首帧的等待。 */
internal class CarLifeVideoWatchdog(
    startedAt: Long,
    private val requestRecovery: (Long, Boolean, Int) -> Boolean,
) {
    enum class Action { WAIT, REOPEN, REINIT, REBUILD }
    data class Tick(val action: Action, val idleMs: Long, val hasPicture: Boolean, val retries: Int)

    @Volatile var lastPictureAt = -1L
        private set
    private var waitingFrom = startedAt
    private var lastRetryAt = startedAt
    private var retries = 0
    private var initRetries = 0
    private var retiring = false

    /** 与申请重建互斥。重建已获准时，晚到的 IDR 不得续命或重置上层预算。 */
    @Synchronized fun accept(kind: FrameKind, now: Long): Boolean {
        if (retiring) return false
        if (kind == FrameKind.IDR || (kind == FrameKind.DELTA && lastPictureAt >= 0)) {
            lastPictureAt = now
            retries = 0
            initRetries = 0
        }
        return true
    }

    @Synchronized fun readerEnded(now: Long) {
        if (lastPictureAt < 0) return // 接通即断不能反复延长等待
        lastPictureAt = -1
        waitingFrom = now
        retries = 0
    }

    @Synchronized fun tick(now: Long, connected: Boolean): Tick {
        val seen = lastPictureAt >= 0
        val idle = now - if (seen) lastPictureAt else waitingFrom
        // 端口拒连的次数不计入编码器初始化的退避。
        val interval = (10_000L * (1 + initRetries / 3)).coerceAtMost(60_000L)
        val action = when {
            retiring -> Action.WAIT
            !seen && requestRecovery(idle, seen, retries) -> {
                retiring = true
                Action.REBUILD
            }
            !connected -> Action.REOPEN
            idle >= interval && now - lastRetryAt >= interval -> Action.REINIT
            else -> Action.WAIT
        }
        if (action == Action.REOPEN || action == Action.REINIT) {
            lastRetryAt = now
            retries = (retries + 1).coerceAtMost(1_000)
            initRetries = if (action == Action.REOPEN) 0 else (initRetries + 1).coerceAtMost(15)
        }
        return Tick(action, idle, seen, retries)
    }
}
