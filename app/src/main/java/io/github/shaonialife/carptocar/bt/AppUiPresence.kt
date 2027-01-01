package io.github.shaonialife.carptocar.bt

/** 界面可见性供靠近连接、车联恢复和冻结监视使用。 */
object AppUiPresence {

    /**
     * 前台 Activity 计数（用计数而不是布尔：旋转时新旧 Activity 会短暂交叠，
     * 布尔值在那一瞬间会被旧实例的 onPause 误写成「不可见」）。
     */
    private val resumedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val resumes = java.util.concurrent.atomic.AtomicLong()
    internal val resumeSequence: Long get() = resumes.get()

    /** 界面此刻是否在前台可见（用户正看着手机）。 */
    val isVisible: Boolean
        get() = resumedCount.get() > 0

    fun markResumed() {
        resumes.incrementAndGet()
        resumedCount.incrementAndGet()
    }

    fun markPaused() {
        if (resumedCount.decrementAndGet() < 0) resumedCount.set(0)
    }
}

/** One opportunity per automatic connection, shared by retries and replacement video senders. */
internal class ApproachHome(private val initialResume: Long) {
    private val consumed = java.util.concurrent.atomic.AtomicBoolean()

    fun claim(enabled: Boolean, resume: Long, visible: Boolean, unlocked: Boolean): Boolean {
        return consumed.compareAndSet(false, true) && enabled && resume == initialResume && !visible && unlocked
    }
}
