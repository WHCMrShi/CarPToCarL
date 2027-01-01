package io.github.shaonialife.carptocar.bt

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.service.CarIdleReceiver
import io.github.shaonialife.carptocar.service.CarPlayService
import io.github.shaonialife.carptocar.util.DebugFileLog

/** 首次等车和离车均按连续失联时间收尾，保留界面和下一次靠近唤醒。 */
object CarIdleGuard {
    /** 与 [CarIdleReceiver] 约好的内部动作（只在应用内显式广播，不对外导出）。 */
    const val ACTION_IDLE_TIMEOUT = "io.github.shaonialife.carptocar.action.CAR_IDLE_TIMEOUT"

    private const val REQUEST_CODE = 4101

    /**
     * 结束会话到真正 kill 之间留的时间：disconnect 会在后台线程收尾
     * （RFCOMM close、虚拟屏释放、日志落盘），掐太快会丢最后几行日志，
     * 而这几行正是事后判断「为什么没连上」的唯一线索。
     */
    private const val KILL_DELAY_MILLIS = 600L
    // 与 SessionController 的连接请求同寿命。进程重建后，旧闹钟不能恢复上一轮的截止时间。
    private val budget = IdleBudget()
    private val resumeWindow = IdleResumeWindow()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var pendingRecheck: Runnable? = null
    private var stopGeneration = 0L

    /** 宽限只用于复核已经到达的连接事件，不启动新重试。 */
    internal fun isDue(): Boolean = budget.isDue(SystemClock.elapsedRealtime())

    /** 目标 RFCOMM 已接通时可能还在接收热点凭据，ACL 广播也可能尚未送达。 */
    internal fun targetBluetooth(context: Context, target: String): Boolean =
        CarApproachPrefs.aclConnected(context) ||
            (BtSessionGate.links.activeToken() != null && target.equals(BtSessionGate.activePeerAddress, ignoreCase = true))

    private fun present(context: Context, target: String): Boolean =
        SessionController.hasActiveTransport() || targetBluetooth(context, target)

    @Synchronized
    fun begin(context: Context) {
        stopGeneration++
        cancelRecheck()
        check(context)
    }

    private fun cancelRecheck() {
        pendingRecheck?.let { handler.removeCallbacks(it) }
        pendingRecheck = null
        resumeWindow.reset()
    }

    private fun scheduleRecheck(context: Context, delayMs: Long) {
        val app = context.applicationContext
        val recheck = object : Runnable {
            override fun run() {
                synchronized(this@CarIdleGuard) {
                    if (pendingRecheck !== this) return
                    pendingRecheck = null
                    check(app)
                }
            }
        }
        pendingRecheck = recheck
        handler.postDelayed(recheck, delayMs)
    }

    private fun armAlarm(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending =
            pendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) ?: return
        runCatching {
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, budget.deadline, pending)
        }.onFailure { DebugFileLog.append(context, "IDLE: alarm scheduling failed ${it.javaClass.simpleName}; service tick remains active") }
    }

    @Synchronized
    fun cancel(context: Context) {
        if (budget.deadline == 0L) return
        budget.clear()
        cancelRecheck()
        cancelAlarm(context)
    }

    private fun cancelAlarm(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = pendingIntent(context, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
        runCatching { manager.cancel(pending) }
        runCatching { pending.cancel() }
    }

    /** 目标 ACL 变化、服务心跳和备用闹钟共用。返回 true 表示已停止服务。 */
    @Synchronized
    fun check(context: Context): Boolean {
        val wanted = SessionController.connectionRequested
        val target = if (wanted) TargetDevicePrefs.get(context)?.address else null
        val previous = budget.deadline
        val now = SystemClock.elapsedRealtime()
        val expired = budget.expired(now, target, target != null && present(context, target))
        if (budget.deadline != previous) {
            cancelRecheck()
            if (budget.deadline == 0L) cancelAlarm(context) else armAlarm(context)
        }
        if (resumeWindow.defer(now, expired) { scheduleRecheck(context, it) }) return false
        if (!expired || target == null) return false
        // 到点时再核对一次，避免收掉恰好刚建立的链路。
        if (!SessionController.connectionRequested || present(context, target)) {
            cancel(context)
            return false
        }
        shutdown(
            context,
            reason = "连续 180 秒未检测到目标蓝牙、控制或视频连接，停止重试并释放保活资源",
            killProcess = false,
            suppressAutoStart = false,
        )
        return true
    }

    /**
     * 结束会话、停服务、清通知，可选地把进程也退掉。
     *
     * @param killProcess true = 收尾后退出进程（静默检测不受影响，见类注释）
     * @param suppressAutoStart true = 置「刚断开过」抑制，避免车机仍连着时链路抖动
     *   立刻又把 App 拉起来（那会变成「断开 → 自动重连」的死循环）；车机真断开时
     *   这个标记会由 [CarApproachReceiver] 自动清除，不影响下次靠近。
     */
    @Synchronized
    fun shutdown(
        context: Context,
        reason: String,
        killProcess: Boolean,
        suppressAutoStart: Boolean,
    ) {
        val generation = ++stopGeneration
        DebugFileLog.append(
            context,
            "IDLE: $reason——结束会话、停止保活服务" + if (killProcess) "，随后退出进程（静默检测保留）" else "",
        )
        // 只有在车机**还连着**蓝牙时才需要抑制：那种情况下链路抖一下就会重发
        // ACL_CONNECTED，不压一下会变成「关掉 → 立刻又被拉起」。车机已经走了
        // （aclConnected = false）就没什么可抑制的，下次靠近理应能直接触发。
        if (suppressAutoStart && CarApproachPrefs.aclConnected(context)) {
            CarApproachPrefs.setSuppressed(context, true)
        }
        runCatching { SessionController.disconnect(context, manual = suppressAutoStart) }
            .onFailure {
                DebugFileLog.append(context, "IDLE: 断开过程异常（${it.javaClass.simpleName}），继续收尾")
            }
        // 再显式停一次保活服务：disconnect 中途抛异常时可能没走到停止那步，
        // 而服务是 START_STICKY——「还在跑的时候把进程杀掉」会被系统重新拉起，
        // 表现为「退出后通知栏又冒出来一条」，白忙一场。
        runCatching { context.stopService(Intent(context, CarPlayService::class.java)) }
        // 兜底清通知：服务正常停止时通知会随之消失，但 disconnect 中途抛异常就留住了。
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(CarPlayService.NOTIFICATION_ID)
            manager.cancel(CarApproachReceiver.BLOCKED_NOTIFICATION_ID)
        }
        if (!killProcess) return
        handler.postDelayed(
            {
                // killProcess 而不是 exit：走的是同一套「进程被回收」路径，
                // 系统下一次投递 ACL_CONNECTED 时照样能把静态接收器拉起来。
                if (generation == stopGeneration) Process.killProcess(Process.myPid())
            },
            KILL_DELAY_MILLIS,
        )
    }

    private fun pendingIntent(
        context: Context,
        flags: Int,
    ): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, CarIdleReceiver::class.java).setAction(ACTION_IDLE_TIMEOUT),
            flags,
        )
}
