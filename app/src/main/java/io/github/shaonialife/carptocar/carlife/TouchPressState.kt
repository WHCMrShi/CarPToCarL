package io.github.shaonialife.carptocar.carlife

/** HID tip 是状态，不是新的 DOWN；报告间隔不能证明手指已抬起。 */
internal class TouchPressState {
    enum class Change { DOWN, MOVE, UP, IDLE }

    private var generation = 0L
    private var waitingForRelease = false

    fun newSession(): Long {
        reset()
        return ++generation
    }

    fun isCurrent(token: Long): Boolean = token == generation

    var pressed = false
        private set

    /** 当前 reader 仍在上报。换源可能经过旧客户端、空档、新客户端多次退役。 */
    fun retireGesture() {
        if (pressed) waitingForRelease = true
        pressed = false
    }

    fun accept(down: Boolean): Change {
        if (waitingForRelease) {
            waitingForRelease = down
            return Change.IDLE
        }
        val change =
            when {
                down && !pressed -> Change.DOWN
                down -> Change.MOVE
                pressed -> Change.UP
                else -> Change.IDLE
            }
        pressed = down
        return change
    }

    fun reset() {
        pressed = false
        waitingForRelease = false
    }
}
