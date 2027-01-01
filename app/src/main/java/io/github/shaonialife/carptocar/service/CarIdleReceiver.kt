package io.github.shaonialife.carptocar.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.shaonialife.carptocar.bt.CarIdleGuard

/** 等车和离车的备用闹钟，是否到期以当前进程内的连接请求为准。 */
class CarIdleReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != CarIdleGuard.ACTION_IDLE_TIMEOUT) return
        CarIdleGuard.check(context)
    }
}
