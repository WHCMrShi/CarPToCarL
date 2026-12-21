package io.github.shaonialife.carptocar.bt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import io.github.shaonialife.carptocar.EXTRA_CAR_APPROACH
import io.github.shaonialife.carptocar.MainActivity
import io.github.shaonialife.carptocar.carlife.CarLifeLauncher
import io.github.shaonialife.carptocar.service.CarPlayService
import io.github.shaonialife.carptocar.util.DebugFileLog
import io.github.shaonialife.carptocar.widget.WideConnectionWidget

/** 只监听目标车机的系统蓝牙事件。后台优先用连接服务，不扫描、不轮询。 */
class CarApproachReceiver : BroadcastReceiver() {
    companion object {
        private const val BLOCKED_CHANNEL_ID = "carplay_approach"
        const val BLOCKED_NOTIFICATION_ID = 2

        /** 服务启动受限时交给界面。系统可能静默拦截，提示由真正收到请求的界面撤销。 */
        internal fun fallback(context: Context, trigger: Long, hint: Int? = null) {
            if (!CarApproachPrefs.isCurrent(context, trigger) || CarPlayService.connectionActive()) return
            val presence = CarLifeLauncher.presence(context)
            if (presence.unlocked && (hint == null || presence.visible)) {
                val launch = Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_CAR_APPROACH, trigger)
                val submitted = runCatching { context.startActivity(launch) }
                    .onFailure { DebugFileLog.append(context, "APPROACH: 界面启动失败 ${it.javaClass.simpleName}") }
                if (presence.visible && submitted.isSuccess) return
            }
            runCatching { notifySetup(context, hint) }
                .onFailure { DebugFileLog.append(context, "APPROACH: 通知失败 ${it.javaClass.simpleName}") }
        }

        private fun notifySetup(context: Context, hint: Int?) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(BLOCKED_CHANNEL_ID, "靠近车机提示", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setShowBadge(false)
                    setSound(null, null)
                },
            )
            val open = PendingIntent.getActivity(
                context, BLOCKED_NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).setAction(WideConnectionWidget.ACTION_SETUP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(
                BLOCKED_NOTIFICATION_ID,
                NotificationCompat.Builder(context, BLOCKED_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle("已检测到车机，等待连接")
                    .setContentText(hint?.let { context.getString(it) } ?: "后台启动受限，点此连接")
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> onConnected(context, intent)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> onDisconnected(context, intent)
        }
    }

    /** 目标 ACL 断开后复位靠近触发。仍有控制或视频连接时不计离车时间。 */
    private fun onDisconnected(
        context: Context,
        intent: Intent,
    ) {
        val target = TargetDevicePrefs.get(context) ?: return
        val address = addressOf(context, intent) ?: return
        if (!address.equals(target.address, ignoreCase = true)) return
        CarApproachPrefs.setAclConnected(context, false)
        context.getSystemService(NotificationManager::class.java).cancel(BLOCKED_NOTIFICATION_ID)
        CarIdleGuard.check(context)
        if (CarApproachPrefs.suppressed(context) || CarApproachPrefs.lastTriggerAt(context) > 0L) {
            CarApproachPrefs.setSuppressed(context, false)
            CarApproachPrefs.markTriggered(context, 0L)
            DebugFileLog.append(context, "APPROACH: 车机蓝牙链路断开——已复位，下次靠近可再次自动启动")
        }
    }

    private fun onConnected(
        context: Context,
        intent: Intent,
    ) {
        val target = TargetDevicePrefs.get(context) ?: return
        val address = addressOf(context, intent)
        // 链路是物理事实：只要连上的是目标车机，就先记状态、撤计时——
        // 哪怕下面判定为「已有会话 / 刚断开过」不拉起界面，这次回连也算数。
        if (address != null && address.equals(target.address, ignoreCase = true)) {
            CarApproachPrefs.setAclConnected(context, true)
            CarIdleGuard.check(context)
        }
        val decision =
            CarApproachPolicy.onAclConnected(
                eventAddress = address,
                targetAddress = target.address,
                enabled = CarApproachPrefs.enabled(context),
                sessionRunning = CarPlayService.connectionActive(),
                suppressed = CarApproachPrefs.suppressed(context),
                lastTriggerAt = CarApproachPrefs.lastTriggerAt(context),
                now = System.currentTimeMillis(),
            )
        if (decision != CarApproachPolicy.Decision.TRIGGER) {
            // 静默原则：非目标设备、开关关闭等常态一律不写日志（耳机/手表每天都在连）。
            if (decision == CarApproachPolicy.Decision.SUPPRESSED ||
                decision == CarApproachPolicy.Decision.SESSION_RUNNING
            ) {
                DebugFileLog.append(
                    context,
                    "APPROACH: 车机已靠近，但" +
                        (if (decision == CarApproachPolicy.Decision.SESSION_RUNNING) "已有会话" else "刚手动断开过") +
                        "——跳过本次自动启动",
                )
            }
            return
        }

        val trigger = System.currentTimeMillis()
        CarApproachPrefs.markTriggered(context, trigger)
        if (CarLifeLauncher.presence(context).foregroundUnlocked) {
            // 前台沿用启动自检和权限弹窗。
            fallback(context, trigger)
            return
        }
        try {
            val service = Intent(context, CarPlayService::class.java).putExtra(EXTRA_CAR_APPROACH, trigger)
            checkNotNull(context.startForegroundService(service))
            DebugFileLog.append(context, "APPROACH: 目标车机已靠近，已请求后台连接")
        } catch (error: RuntimeException) {
            DebugFileLog.append(context, "APPROACH: 服务启动失败 ${error.javaClass.simpleName}，尝试前台连接")
            fallback(context, trigger)
        }
    }

    /** 读事件里的设备地址；缺 BLUETOOTH_CONNECT（Android 12+）时只留一行线索，不打扰。 */
    private fun addressOf(
        context: Context,
        intent: Intent,
    ): String? =
        runCatching { deviceOf(intent)?.address }.getOrElse { error ->
            if (error is SecurityException) {
                DebugFileLog.append(context, "APPROACH: 缺少蓝牙权限，无法识别靠近/离开的车机（请在 App 内授权）")
            }
            null
        }

    @Suppress("DEPRECATION")
    private fun deviceOf(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
}
