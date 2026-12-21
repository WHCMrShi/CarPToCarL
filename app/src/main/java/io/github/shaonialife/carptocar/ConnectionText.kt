package io.github.shaonialife.carptocar

import io.github.shaonialife.carptocar.carlife.CarLifeHijack.RecoveryHint

/** 首页、桌面组件和通知共用。发出首帧后由各入口自行显示时长或省略副标题。 */
internal data class ConnectionText(
    val title: Int,
    val detail: String? = null,
    val compact: String? = null,
    val recovery: RecoveryHint? = null,
) {
    companion object {
        const val WAIT_CAR = "等待车机"
        const val WAIT_RESPONSE = "等待车机响应"
        const val WAIT_HOTSPOT = "等待车机热点信息"
        const val FIND_CARPLAY = "正在查找 CarPlay"
        const val JOIN_WIFI = "请在 Wi-Fi 设置中连接车机热点"
        const val WIFI_LOST = "车机热点已断开"
        const val VIDEO_FAILED = "画面连接失败"
        const val SESSION_FAILED = "CarPlay 会话建立失败"
        const val WAIT_VIDEO = "等待 CarLife 画面"
        const val AUDIO_FAILED = "主音频未就绪，请断开重连"
        const val RETRY_STOPPED = "请取消后重连"

        fun resolve(
            streaming: Boolean, delivered: Boolean, connecting: Boolean, phase: String?,
            recovery: RecoveryHint? = null,
        ) = when {
            streaming && phase == AUDIO_FAILED -> ConnectionText(R.string.connection_status_paused, AUDIO_FAILED, "主音频未就绪")
            streaming && delivered -> ConnectionText(R.string.connection_status_connected)
            streaming && recovery != null -> {
                // 桌面组件在已连接时点击会断开，不能在共享文案里提示“点此继续”。
                val (detail, compact) = when (recovery) {
                    RecoveryHint.AUTO_OPEN_OFF -> "请在车联中选原无线车辆" to "等待无线接入"
                    RecoveryHint.RETURN_TO_APP -> "请解锁并返回应用" to "等待回到前台"
                    RecoveryHint.STILL_WAITING -> "请检查手机车联" to "等待车联"
                    RecoveryHint.OPEN_MANUALLY -> "请手动连接手机车联" to "需手动连接"
                    RecoveryHint.RETRY_AVAILABLE -> "车联未接入，可在应用内重试" to "可手动重试"
                }
                ConnectionText(R.string.connection_status_connected, detail, compact, recovery)
            }
            streaming -> ConnectionText(R.string.connection_status_connected, WAIT_VIDEO, "等待画面")
            !connecting -> ConnectionText(R.string.connection_status_idle, phase ?: "等待车机靠近")
            phase == WAIT_CAR -> ConnectionText(R.string.connection_status_idle, WAIT_CAR, WAIT_CAR)
            phase == RETRY_STOPPED -> ConnectionText(R.string.connection_status_paused, RETRY_STOPPED)
            else -> ConnectionText(R.string.connection_status_connecting, phase?.trimEnd('…', '.', ' ') ?: "正在准备连接")
        }
    }
}
