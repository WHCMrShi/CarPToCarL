package io.github.shaonialife.carptocar.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import io.github.shaonialife.carptocar.EXTRA_CAR_APPROACH
import io.github.shaonialife.carptocar.MainActivity
import io.github.shaonialife.carptocar.R
import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.bt.AppUiPresence
import io.github.shaonialife.carptocar.bt.CarApproachPolicy
import io.github.shaonialife.carptocar.bt.CarApproachPrefs
import io.github.shaonialife.carptocar.bt.CarApproachReceiver
import io.github.shaonialife.carptocar.bt.CarIdleGuard
import io.github.shaonialife.carptocar.bt.TargetDevicePrefs
import io.github.shaonialife.carptocar.carlife.CarLifeHijack.RecoveryHint
import io.github.shaonialife.carptocar.permissions.ConnectionRequirement
import io.github.shaonialife.carptocar.util.Bg
import io.github.shaonialife.carptocar.util.DebugFileLog
import io.github.shaonialife.carptocar.util.DeviceIdentity
import io.github.shaonialife.carptocar.widget.WideConnectionWidget
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 前台保活服务：连接建立期间以 connectedDevice 类型常驻，
 * 防止 app 退到后台后被系统/MagicOS 省电策略杀死导致断连。
 * 连接由进程级 SessionController 持有。桌面小组件与靠近车机共用连接检查。
 *
 * ## 通知栏是这个服务的第二个职责：唯一「看得见、关得掉」的界面（2026-10-30）
 *
 * 靠近车机从后台自动连接时，
 * 用户面前没有任何窗口，最近任务里也找不到——连接在跑，人却看不见，更没法停。
 * 所以常驻通知不能只是一行「运行中」：它必须能回答两个问题——
 *
 * 1. **在做什么**（连接状态变化时更新 [SessionController.connectionText]）；
 * 2. **怎么关**（通知上的「断开」按钮，走 [NotificationActionReceiver]，不依赖界面存活）。
 *
 * 通道用 IMPORTANCE_DEFAULT + 静音：LOW 在 MagicOS 上会被折叠进「静默通知」，
 * 等于没通知；DEFAULT 则常驻通知栏、有图标，但不响不震。
 */
class CarPlayService : Service() {
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var publishedNotificationState: NotificationState? = null

    private data class NotificationState(
        val title: String, val text: String?, val promote: Boolean, val compact: String?, val action: String,
        val recovery: RecoveryHint? = null,
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private val playback = ProjectionPlayback(
        playbackWorker, main = { uiHandler.post(it) },
        open = {
            val audio = openSilentTrack()
            AutoCloseable { audio.release() }
        },
        foreground = ::setPlaybackForeground, log = { fileLog("KEEPER: $it") },
    )
    private val notificationUpdateQueued = AtomicBoolean(false)
    private val notificationUpdate = Runnable {
        notificationUpdateQueued.set(false)
        if (publishedNotificationState == null) return@Runnable
        playback.update(SessionController.playbackOwner)
        refreshNotification()
        WideConnectionWidget.refresh(this)
    }

    private fun queueNotificationUpdate() {
        // 同一轮的连接字段可能从不同线程连续变化，在主线程发布最新状态。
        if (notificationUpdateQueued.compareAndSet(false, true)) uiHandler.post(notificationUpdate)
    }

    private val idleTick =
        object : Runnable {
            override fun run() {
                if (CarIdleGuard.check(this@CarPlayService)) return
                uiHandler.postDelayed(this, IDLE_CHECK_MS)
            }
        }

    /**
     * 冻结监视：每秒一次心跳，靠 `elapsedRealtime()` 的跳变判定进程是否被系统冻结过。
     *
     * 放在前台服务里而不是会话线程里，因为主线程被冻结时 Handler 同样停摆——
     * 解冻后第一次 tick 就会看到「本该 1 秒前跑的心跳，现在才到」，差值就是冻结时长。
     */
    private val freezeWatch = FreezeWatch()

    private val freezeTick =
        object : Runnable {
            override fun run() {
                val elapsed = android.os.SystemClock.elapsedRealtime()
                val uptime = android.os.SystemClock.uptimeMillis()
                val frozen = freezeWatch.tick(elapsed, uptime, android.os.Process.getElapsedCpuTime(), AppUiPresence.isVisible)
                if (frozen > 0) {
                    val seconds = frozen / 1_000
                    val stalled = freezeWatch.stallMillis(frozen) / 1_000
                    SessionController.appendLog(
                        "PROC: 主线程心跳迟到 ${seconds} 秒（心跳中断 ${stalled}s）；" +
                            "可能为休眠、冻结或主线程阻塞；wakeHeld=${wakeLock?.isHeld == true} wifiHeld=${wifiLock?.isHeld == true} " +
                            "elapsedMs=$elapsed uptimeMs=$uptime ${freezeWatch.stallDetails}",
                    )
                    // 短暂迟到（< 10s）只记录不惊动：会话通常没受伤，重建反而多一次断链
                    if (frozen >= FreezeWatch.RECOVER_MIN_FROZEN_MS) {
                        SessionController.onProcessResumed(frozen)
                    }
                }
                uiHandler.postDelayed(this, FreezeWatch.DEFAULT_TICK_MS)
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 息屏保活：CPU 唤醒锁维持编码/协议线程与 TCP 存活探测的响应；
     * WiFi 低延迟锁阻止无线进入激进省电（否则接收端 20s 内判死拆链）。
     */
    private fun acquireLocks() {
        if (wakeLock?.isHeld == true && wifiLock?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        wakeLock =
            power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CarPlaySender:session").apply {
                setReferenceCounted(false)
                acquire()
            }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        wifiLock =
            wifi
                .createWifiLock(
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "CarPlaySender:wifi",
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
    }

    private fun releaseLocks() {
        if (wakeLock == null && wifiLock == null) return
        runCatching { wakeLock?.release() }
        val wakeHeld = wakeLock?.isHeld == true
        wakeLock = null
        runCatching { wifiLock?.release() }
        val wifiHeld = wifiLock?.isHeld == true
        wifiLock = null
        fileLog("SVC: lock-release wakeHeld=$wakeHeld wifiHeld=$wifiHeld")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val trigger = intent?.getLongExtra(EXTRA_CAR_APPROACH, 0L)?.takeIf { it > 0L }
        try {
            if (publishedNotificationState == null) enterForeground()
        } catch (error: RuntimeException) {
            if (trigger == null) throw error
            fileLog("APPROACH: 前台服务受限 ${error.javaClass.simpleName}，提示用户点击通知")
            stopSelf(startId)
            CarApproachReceiver.notifyBlocked(this, trigger)
            return START_NOT_STICKY
        }
        if (trigger != null || intent?.action == ACTION_WIDGET_CONNECT) {
            connectAfterChecks(trigger)
        } else if (intent == null && !connectionActive()) {
            // A sticky restart restores neither the CarPlay sockets nor the user's click.
            stopSelf(startId)
            return START_NOT_STICKY
        } else {
            startMonitoring()
        }
        return START_STICKY
    }

    private fun enterForeground() {
        SessionController.onNotificationStateChanged = ::queueNotificationUpdate
        val state = notificationState()
        androidx.core.app.ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(state),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        publishedNotificationState = state
        playback.update(SessionController.playbackOwner)
        WideConnectionWidget.refresh(this)
    }

    private fun setPlaybackForeground(enabled: Boolean) {
        val state = publishedNotificationState ?: return // Service destruction already removes foreground state.
        val device = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val types = if (enabled) device or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else device
        androidx.core.app.ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(state), types)
    }

    private fun startMonitoring() {
        if (wakeLock?.isHeld == true) return
        acquireLocks()
        uiHandler.removeCallbacks(idleTick)
        uiHandler.post(idleTick)
        // 冻结监视：重置起算点后再开始心跳（服务重启时不能拿上一轮的 lastTick 算差值）
        uiHandler.removeCallbacks(freezeTick)
        freezeWatch.reset()
        uiHandler.postDelayed(freezeTick, FreezeWatch.DEFAULT_TICK_MS)
    }

    private fun connectAfterChecks(trigger: Long?) {
        if (connectionActive()) {
            startMonitoring()
            return
        }
        if (trigger != null && !CarApproachPrefs.isCurrent(this, trigger)) {
            if (pendingStart == null) stopSelf()
            return
        }
        pendingStart?.let { if (!CarApproachPolicy.mayReplacePending(it.trigger, trigger)) return }
        val request = StartRequest(trigger)
        val approachResume = if (trigger != null && !AppUiPresence.isVisible) AppUiPresence.resumeSequence else null
        pendingStart = request
        refreshNotification()
        WideConnectionWidget.refresh(this)
        // Automatic identity discovery can block on some phones. Never do it in a launcher update or on the main thread.
        Bg.run("connection-check") {
            val hint = try {
                setupHint()
            } catch (_: SecurityException) {
                R.string.widget_permissions_hint
            } catch (_: RuntimeException) {
                R.string.widget_setup
            }
            uiHandler.post {
                if (pendingStart !== request) return@post
                pendingStart = null
                if (connectionActive()) {
                    startMonitoring()
                    return@post
                }
                if (trigger != null && !CarApproachPrefs.isCurrent(this, trigger)) {
                    fileLog("APPROACH: 靠近请求已失效")
                    stopSelf()
                    return@post
                }
                if (hint != null) {
                    WideConnectionWidget.requireSetup(this, hint)
                    if (trigger != null) {
                        fileLog("APPROACH: ${getString(hint)}")
                        CarApproachReceiver.notifyBlocked(this, trigger, hint)
                    }
                    stopSelf()
                    return@post
                }
                if (trigger == null && CarApproachPrefs.suppressed(this)) CarApproachPrefs.setSuppressed(this, false)
                getSystemService(NotificationManager::class.java).cancel(CarApproachReceiver.BLOCKED_NOTIFICATION_ID)
                if (trigger != null) fileLog("APPROACH: 检查通过，后台发起连接")
                SessionController.ensure(applicationContext)
                SessionController.startConnection(applicationContext, foregroundServiceRunning = true, approachResume = approachResume)
                WideConnectionWidget.clearSetupHint(this)
                startMonitoring()
            }
        }
    }

    private fun setupHint(): Int? = when (ConnectionRequirement.missing(this)) {
        ConnectionRequirement.PERMISSIONS -> R.string.widget_permissions_hint
        ConnectionRequirement.LOCATION -> R.string.widget_location_hint
        ConnectionRequirement.BLUETOOTH -> R.string.widget_bluetooth_hint
        null -> when {
            applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled != true -> R.string.widget_wifi_hint
            DeviceIdentity.bluetoothMac(this) == DeviceIdentity.PLACEHOLDER_MAC -> R.string.widget_identity_hint
            TargetDevicePrefs.get(this) == null -> R.string.target_missing_hint
            else -> null
        }
    }

    /**
     * 用户从最近任务划掉了 App（2026-10-30 实机反馈）。
     *
     * 划卡片只销毁 Activity，**不会**停前台服务——于是出现「窗口关掉了、进程还在、
     * 通知栏那条还挂着」的观感：用户已经明确表示不要它了，系统却按服务的意愿继续保活。
     *
     * 这里把它当作用户的终态指令，走和「通知栏断开」一样的收尾路径
     * （结束会话 → 停服务 → 清通知 → 退进程），并置抑制避免车机还连着时立刻又被拉起。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        CarIdleGuard.shutdown(
            this,
            reason = "用户从最近任务划掉了 App",
            killProcess = true,
            suppressAutoStart = true,
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        pendingStart = null
        SessionController.onNotificationStateChanged = null
        publishedNotificationState = null
        playback.update(null)
        uiHandler.removeCallbacks(notificationUpdate)
        uiHandler.removeCallbacks(idleTick)
        uiHandler.removeCallbacks(freezeTick)
        freezeWatch.reset()
        releaseLocks()
        WideConnectionWidget.refresh(this)
        super.onDestroy()
    }

    /** 服务生命周期等关键事件：logcat + 文件双写（HKS 环境下文件是唯一可读通道）。 */
    private fun fileLog(message: String) {
        android.util.Log.i("CarPlayService", message)
        DebugFileLog
            .append(this, message)
    }

    companion object {
        private val playbackWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "projection-playback")
        }
        internal const val ACTION_WIDGET_CONNECT = "io.github.shaonialife.carptocar.widget.CONNECT"
        private class StartRequest(val trigger: Long?)
        @Volatile private var pendingStart: StartRequest? = null
        internal val checkingStart: Boolean get() = pendingStart != null

        internal fun connectionActive() = SessionController.connectionRequested ||
            SessionController.sessionStarting.get() || SessionController.isSessionRunning()

        /**
         * 通道 id 与 1.2.2 之前**不同**：旧通道 `carplay_connection` 建成了 IMPORTANCE_LOW，
         * 在 MagicOS 上会被折叠进「静默通知」——用户面前等于没有通知。
         * 通道的重要级别创建后程序改不了（只有用户能改），所以换 id 重建。
         */
        private const val CHANNEL_ID = "carplay_session_v2"
        private const val LEGACY_CHANNEL_ID = "carplay_connection"

        /** 常驻通知 id：收摊时由 [io.github.shaonialife.carptocar.bt.CarIdleGuard] 兜底撤掉。 */
        const val NOTIFICATION_ID = 1

        private const val IDLE_CHECK_MS = 3_000L

        /** 通知上的「断开」——直接断开并停服务，不依赖界面是否存活。 */
        const val ACTION_DISCONNECT = "io.github.shaonialife.carptocar.action.NOTIFICATION_DISCONNECT"
        internal const val ACTION_VIEW_CARLIFE = "io.github.shaonialife.carptocar.action.VIEW_CARLIFE"

        fun start(context: Context) {
            pendingStart = null
            context.startForegroundService(Intent(context, CarPlayService::class.java))
        }

        fun stop(context: Context) {
            pendingStart = null
            context.stopService(Intent(context, CarPlayService::class.java))
        }
    }

    /** 文案随会话阶段刷新（通知栏是后台连接时唯一的可见界面）。 */
    private fun refreshNotification() {
        val published = publishedNotificationState ?: return
        val state = notificationState()
        if (state == published) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(state))
            publishedNotificationState = state
        }
    }

    private fun notificationState(): NotificationState {
        val streaming = SessionController.isStreaming()
        if (!streaming && checkingStart && !connectionActive()) {
            return NotificationState(getString(R.string.connection_status_connecting), getString(R.string.widget_checking), false, null, getString(R.string.widget_cancel))
        }
        val connecting = !streaming && connectionActive()
        val status = SessionController.connectionText(streaming, connecting)
        return NotificationState(
            getString(status.title), status.detail, streaming || connecting, status.compact,
            getString(if (connecting) R.string.widget_cancel else R.string.widget_disconnect), status.recovery,
        )
    }

    private fun buildNotification(state: NotificationState): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "车机连接",
                    // DEFAULT + 静音：LOW 会被 MagicOS 折叠进「静默通知」，等于看不见；
                    // DEFAULT 常驻通知栏有图标，但通道里不给声音、不给震动。
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "显示连接状态，可随时断开"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
            // 旧通道留着只会在设置里多一条「静默」的重复项，删掉
            runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        }
        // 点击通知 → 打开 App 主界面（此前缺 setContentIntent，点击无反应）
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    if (state.recovery != null) action = ACTION_VIEW_CARLIFE
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        // 「断开」用广播而不是 Activity：后台自动连接时界面可能根本不存在，
        // 通知是用户唯一能点的地方，必须能独立于界面把会话停掉。
        val disconnectIntent =
            PendingIntent.getBroadcast(
                this,
                1,
                Intent(this, NotificationActionReceiver::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification = NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_flow_c)
            .setContentTitle(state.title)
            .setContentText(state.text)
            .setStyle(state.text?.let { NotificationCompat.BigTextStyle().bigText(it) })
            .setContentIntent(contentIntent)
            .apply {
                if (state.recovery == RecoveryHint.RETURN_TO_APP || state.recovery == RecoveryHint.RETRY_AVAILABLE) {
                    addAction(0, getString(R.string.carlife_return_to_app), contentIntent)
                }
            }
            .addAction(0, state.action, disconnectIntent)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        // 空闲监听仍用普通通知；只为正在进行的连接会话申请 Live Updates。
        return if (state.promote) {
            LiveUpdateNotification.requestPromotion(this, notification, state.compact ?: state.title)
        } else {
            notification
        }
    }
}
