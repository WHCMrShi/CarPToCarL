package io.github.shaonialife.carptocar

/** 首页、桌面组件和通知共用。发出首帧后由各入口自行显示时长或省略副标题。 */
internal data class ConnectionText(val title: Int, val detail: String? = null, val compact: String? = null) {
    companion object {
        const val WAIT_CAR = "等待车机"
        const val WAIT_VIDEO = "等待 CarLife 画面"
        const val AUDIO_FAILED = "主音频未就绪，请断开重连"
        const val RETRY_STOPPED = "请取消后重连"

        fun resolve(streaming: Boolean, delivered: Boolean, connecting: Boolean, phase: String?) = when {
            streaming && phase == AUDIO_FAILED -> ConnectionText(R.string.connection_status_paused, AUDIO_FAILED, "主音频未就绪")
            streaming && delivered -> ConnectionText(R.string.connection_status_connected)
            streaming -> ConnectionText(R.string.connection_status_connected, WAIT_VIDEO, "等待画面")
            !connecting -> ConnectionText(R.string.connection_status_idle, phase ?: "等待车机靠近")
            phase == WAIT_CAR -> ConnectionText(R.string.connection_status_idle, WAIT_CAR, WAIT_CAR)
            phase == RETRY_STOPPED -> ConnectionText(R.string.connection_status_paused, RETRY_STOPPED)
            else -> ConnectionText(R.string.connection_status_connecting, phase?.trimEnd('…', '.', ' ') ?: "正在准备连接")
        }
    }
}
