package io.github.shaonialife.carptocar.carlife

/** 同轮投屏最多连续重建两次本机 HU。只有带参数的首个 IDR 才重置预算。 */
internal class ZeroFrameRecoveryBudget {
    private var restarts = 0

    @Synchronized fun acquire(noFrameMs: Long, hasFrame: Boolean, initRetries: Int, projectionActive: Boolean): Boolean {
        if (!projectionActive || hasFrame || noFrameMs < 30_000 || initRetries < 2 || restarts >= 2) return false
        restarts++
        return true
    }

    @Synchronized fun reset() { restarts = 0 }
}
