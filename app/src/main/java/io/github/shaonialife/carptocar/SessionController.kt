package io.github.shaonialife.carptocar

import io.github.shaonialife.carptocar.net.AirPlayEndpointPorts

import io.github.shaonialife.carptocar.util.SessionEpoch

import android.content.Context
import android.view.KeyEvent
import io.github.shaonialife.carptocar.airplay.AirPlayClient
import io.github.shaonialife.carptocar.airplay.AirPlayClient.RecordResult
import io.github.shaonialife.carptocar.airplay.PairingRecovery
import io.github.shaonialife.carptocar.audio.AudioSender
import io.github.shaonialife.carptocar.audio.NavigationAudioSender
import io.github.shaonialife.carptocar.bt.BtCompatPrefs
import io.github.shaonialife.carptocar.bt.BtOutbound
import io.github.shaonialife.carptocar.bt.BtSessionGate
import io.github.shaonialife.carptocar.bt.CarIdleGuard
import io.github.shaonialife.carptocar.bt.Iap2BluetoothClient
import io.github.shaonialife.carptocar.bt.Iap2BluetoothServer
import io.github.shaonialife.carptocar.bt.TargetDevicePrefs
import io.github.shaonialife.carptocar.capture.HiddenDisplaySource
import io.github.shaonialife.carptocar.carlife.CarLifeHijack
import io.github.shaonialife.carptocar.carlife.VoiceKeyRouter
import io.github.shaonialife.carptocar.iap2.AccessoryDeclaration
import io.github.shaonialife.carptocar.iap2.CarPlayNowPlaying
import io.github.shaonialife.carptocar.iap2.Iap2NowPlaying
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import io.github.shaonialife.carptocar.iap2.ReceiverProfile
import io.github.shaonialife.carptocar.input.ConsumerKeys
import io.github.shaonialife.carptocar.input.HidReportProfiles
import io.github.shaonialife.carptocar.input.TouchReports
import io.github.shaonialife.carptocar.input.TouchRouter
import io.github.shaonialife.carptocar.launcher.VirtualLauncher
import io.github.shaonialife.carptocar.launcher.settings.AppOrientationCompat
import io.github.shaonialife.carptocar.media.MediaSessionsState
import io.github.shaonialife.carptocar.media.toCarPlayNowPlaying
import io.github.shaonialife.carptocar.media.NotificationAccess
import io.github.shaonialife.carptocar.net.AirPlayFeatures
import io.github.shaonialife.carptocar.net.CarPlayCtrlAdvertiser
import io.github.shaonialife.carptocar.net.CarPlayServiceBrowser
import io.github.shaonialife.carptocar.net.EndpointHosts
import io.github.shaonialife.carptocar.net.WifiCarPlayConnector
import io.github.shaonialife.carptocar.net.WifiJoinGate
import io.github.shaonialife.carptocar.net.WifiLinkWatchdog
import io.github.shaonialife.carptocar.net.WifiSavedNetworks
import io.github.shaonialife.carptocar.protocol.ProtocolAudit
import io.github.shaonialife.carptocar.protocol.ProtocolGeneration
import io.github.shaonialife.carptocar.bt.AppUiPresence
import io.github.shaonialife.carptocar.bt.ApproachHome
import io.github.shaonialife.carptocar.bt.CarApproachPrefs
import io.github.shaonialife.carptocar.carlife.CarLifeLauncher
import io.github.shaonialife.carptocar.service.CarPlayService
import io.github.shaonialife.carptocar.ui.ScreenDimmer
import io.github.shaonialife.carptocar.util.WorkEpoch
import io.github.shaonialife.carptocar.util.Bg
import io.github.shaonialife.carptocar.util.ConnectBudget
import io.github.shaonialife.carptocar.util.ConnectRetry
import io.github.shaonialife.carptocar.util.ConnectStage
import io.github.shaonialife.carptocar.util.DebugFileLog
import io.github.shaonialife.carptocar.util.SessionTrace
import io.github.shaonialife.carptocar.util.SysShell
import io.github.shaonialife.carptocar.video.VideoCanvasMode
import io.github.shaonialife.carptocar.video.VideoSender
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 任一传输仍在工作就不能发起替代会话。 */
internal fun hasActiveTransport(sender: VideoSender?, client: AirPlayClient?): Boolean =
    sender?.isRunning == true || client?.controlConnectionAlive == true

/** 所有入口共用同一门禁，停顿恢复也不能抢走尚未结束的建链。 */
internal fun claimEndpointSetup(starting: AtomicBoolean, transportActive: Boolean): Boolean =
    !transportActive && starting.compareAndSet(false, true)

/**
 * 进程级会话中枢：**日志缓冲**与**会话管线所有权**的唯一持有者。
 *
 * 背景（2026-10-11 用户实测发现三个连带问题）：投屏管线运行在 MainActivity 派生线程里，
 * 划掉界面（Activity 销毁）后进程被前台服务保活、管线继续跑；但重进应用创建的是**新
 * Activity 实例**——
 *  1. 老线程的日志写进老实例（已销毁）的 UI → 新界面"日志断联"（文件日志实际未断）
 *  2. 「断开连接」操作新实例的新对象 → 老管线无人持有，断不掉
 *  3. 重开连接会建第二套对象 → 双会话风险
 *
 * 本对象把这些状态提升为进程级单例：Activity 只是"挂屏"（订阅日志、转发按钮），
 * 销毁/重建对其无影响。会话逻辑线程通过 [appContext] 运行，不依赖任何 Activity。
 */
object SessionController {
    private val connectionWork = WorkEpoch()
    private val setupWork = WorkEpoch()
    // ---- 日志缓冲（进程级；Activity 订阅渲染）----

    private val logLock = Any()
    private val logBuilder = StringBuilder()
    private val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** 当前挂屏 Activity 的渲染回调（收到**本条新增日志行**，含时间戳前缀）；Activity onDestroy 时清空。 */
    @Volatile
    var logListener: ((String, Long) -> Unit)? = null

    @Volatile
    var logGeneration: Long = 0
        private set

    /** 实时日志显示开关；关闭时跳过内存缓冲和 UI 更新，文件日志与 logcat 继续记录。 */
    @Volatile
    var logEnabled: Boolean = false

    @Volatile
    private var appContext: Context? = null

    /**
     * 本轮连接的阶段计时器：进阶段打一行、结束打汇总。
     *
     * 存在的意义是回答「这次连接为什么慢、慢在哪」——旧实现这个答案散落在七个阶段的
     * 各自日志里，只能人工掐时间（2026-11-01 日志 090105：连接 29.7s，音频等 88s）。
     */
    private val connectBudget = ConnectBudget(sink = { line -> appendLog(line) })

    /**
     * 空端点（车机声明会发 0x4301 但窗口内未到）的等待上限。
     *
     * 奥迪 MMI 9310 实测 0x4301 晚到 2 分 35 秒——保活窗口必须显著长于它；
     * 超时只停止主动探测，保留蓝牙链路接收晚到的信息。
     */
    private const val PENDING_START_SESSION_WAIT_MS = 5 * 60_000L

    /**
     * 保活期「当前 WiFi 里有没有车机 AirPlay 服务」的探测节奏。
     *
     * 一次探测 = 绑当前 WiFi + 起 8s mDNS + 停。30s 一次的用意是接住「车机是在被点了
     * 之后才把 AirPlay 起起来」的情况（车机侧启动常常晚于蓝牙握手几十秒）。
     */
    private const val PROBE_INTERVAL_MS = 30_000L

    /** 一次探测等 `_airplay._tcp` 的时长；局域网内 Bonjour 应答通常 <500ms。 */
    private const val PROBE_TIMEOUT_MS = 8_000L

    /** 同一网络里最多探 6 次（≈3 分钟），再多只是刷日志。 */
    private const val PROBE_MAX_TIMES = 6

    /**
     * 等车机 ctrl 邀请的上限（事件驱动，收到即走）。
     * catplay 以邀请为连接触发点；实测邀请在 ctrl 重注册后 ~1.0-1.3s 到达。
     * 车机不发邀请时（旧机型）由「已发现 _airplay._tcp」提前放行，最坏也只等这么久。
     */
    private const val CTRL_INVITE_WAIT_MS = 4_000L

    /** 端点不完整时等 mDNS 缓存命中：绑网时已开始发现，通常几百毫秒内命中。 */
    private const val ENDPOINT_RESOLVE_WAIT_MS = 3_000L

    /**
     * 端点已到但手机还没切到车机热点时的等待上限。
     * 覆盖「自动加入（几秒）」与「用户手动加入（常见 10-30s）」两种路径；
     * 超时后明确提示并复位 sessionStarting，不留「永久正在连接」。
     */
    private const val CAR_WIFI_BIND_WAIT_MS = 45_000L

    /**
     * `requestNetwork(WIFI)` 等 onAvailable 的上限（秒）。
     * 用户正在系统设置里手动加入热点时，回调要等关联+DHCP 完成才来，实测可达 10s+。
     * 旧值 5s 会在成功前 116ms 误判失败并放弃整轮会话（见 bindCarWifiAndRegister）。
     */
    private const val WIFI_BIND_WAIT_S = 15L

    /**
     * 热点被动断开后自动重绑的最小间隔（毫秒）。
     *
     * 车机熄火 / 走出范围 / ROM 踢关联都会连发多次 `onLost`，没有闸门就会形成
     * 「重绑→失败→再来一轮」的风暴，而每轮重绑都要 release + requestNetwork，
     * 恰好把正在恢复的关联又打断一次。15 秒 > 一次应用专属网络的关联+DHCP 时间。
     */
    private const val WIFI_REBIND_MIN_INTERVAL_MS = 15_000L

    /** Q4: 同一个系统请求等待 15 秒，再保留 20 秒关联/DHCP 宽限；明确拒绝或取消立即结束。 */
    private const val SPECIFIER_JOIN_TIMEOUT_MS = 15_000L
    private const val SPECIFIER_JOIN_GRACE_MS = 20_000L

    /**
     * 历史关联等待预算，保留现有调用路径的超时尺度；不再注册 suggestion。
     */
    private const val SUGGESTION_JOIN_WAIT_MS = 8_000L

    /**
     * 「系统已连在该热点上，直接绑进程」的等待上限。
     *
     * 只是 `bindProcessToNetwork`，正常情况下毫秒级返回；留 5 秒是为了覆盖系统刚完成
     * 关联、网络还没上报的那一瞬。超时就退回 specifier 路径，不影响原有流程。
     */
    private const val WIFI_REUSE_BIND_WAIT_MS = 5_000L

    private const val WIFI_JOIN_SHARED_WAIT_MS = WIFI_REUSE_BIND_WAIT_MS + SPECIFIER_JOIN_TIMEOUT_MS + SPECIFIER_JOIN_GRACE_MS + SUGGESTION_JOIN_WAIT_MS + 5_000L

    /**
     * 同 SSID 入网请求的去重窗口（毫秒）。
     *
     * 0x5703 与 0x4301 两条路都会触发入网，且**在同一个瞬间**各发一次（2026-11-02
     * 日志：06.581 / 06.586 两行「以应用专属网络加入」）。`joinCarPlayNetwork` 第一行
     * 就是 `release()`——后发的那次会把先发的请求就地注销，网络回调一起消失，
     * 于是「被动断开自动重绑」失效、本次入网白花 28 秒（15s 超时 + 弹窗重试）。
     * 5 秒只是挡住这种紧挨着的重复，用户手点「重试」走 force 通道不受影响。
     */
    private const val WIFI_JOIN_DEDUPE_MS = 5_000L

    /**
     * 建链失败后的自动重试退避（毫秒）。
     *
     * 车机侧会话残留时立刻重连必然失败（对方还没清干净旧会话），等它一拍才有机会：
     * 3s 覆盖「刚被拆、马上能重进」，10s 覆盖「车机重启 AirPlay 服务」，30s 覆盖
     * 「上一轮被硬断后 TCP 端口彻底关掉再开」。三次用完还在失败就是车机侧真坏了
     * （2026-11-02 MBUX：SETUP 回 200 却 7ms 后 FIN），继续怼只会刷屏。
     */
    private val CONNECT_RETRY_BACKOFF_MS = longArrayOf(3_000L, 10_000L, 30_000L)

    private val connectRetry = ConnectRetry(CONNECT_RETRY_BACKOFF_MS.size)

    /**
     * 推流期间收到的 ctrl 邀请计数与时刻（2026-11-03 ID7 实测）。
     *
     * 以前推流中的邀请直接 `return` 丢掉，日志里一个字都没有——ID7 反复断流时
     * 完全看不出车机来过，排障只能靠猜。只记诊断，不将邀请解释为断链证据。
     */
    private var streamingInviteCount = 0
    private var lastStreamingInviteAt = 0L

    /** 界面和桌面组件入口共用：登记 applicationContext 并创建会话对象（幂等）。 */
    fun ensure(context: Context) {
        appContext = context.applicationContext
        ensureSessionObjects(context.applicationContext)
        // 横屏兼容写入失败的原因（user build 限制 / shell 无权限）只有这里能落盘：
        // 车机侧设置面板的 toast 只给用户看，排查需要日志。
        AppOrientationCompat.diagSink = ::appendLog
        // 主线程调用 shell 的告警（历史上两次真机 ANR 都源于此；HKS 下 logcat 不可读）
        SysShell.violationSink = ::appendLog
        installNowPlayingBridge()
        startMediaWatchdog()
        // 「车机只认苹果设备」兼容模式（默认开，2026-11-08 起）：App 一起来就挂上
        // 占位 SDP 并常开监听——车机是在 discovery/配对阶段就把设备判成「不支持
        // Apple CarPlay」的，等用户点「启动连接」才注册已经晚了。
        startBtCompatWatchdog()
        if (BtCompatPrefs.enabled(context.applicationContext)) applyBtCompat(true)
    }

    /** 媒体看门狗是否已启动（幂等）。 */
    private var mediaWatchdogStarted = false

    /**
     * 媒体信息看门狗：**通知监听器没被系统绑上时，定时用系统 API 请求重绑**。
     *
     * 为什么需要：重装 APK 后授权还在（`enabled_notification_listeners` 里有本组件），
     * 但系统的「Live notification listeners」里已经没有它——`onListenerConnected`
     * 不来，`MediaSession.metadata` 就恒为 null，车机端歌名整程空白
     * （2026-10-25 实测：`dumpsys notification` Live 段无本组件 → 0x5000 到达时
     * provider 返回 null → 一条 0x5001 都发不出去）。
     *
     * 旧的自动恢复走 `cmd notification disallow/allow`，需要 shell/Shizuku；用户移除
     * Shizuku 后就永久坏掉。这里改用系统公开 API `requestRebind()`，无需任何权限。
     * 连上后拉长到 60s 只看不动，避免无意义调用。
     */
    private fun startMediaWatchdog() {
        if (mediaWatchdogStarted) return
        mediaWatchdogStarted = true
        Thread({
            while (true) {
                val connected = NotificationAccess.isConnected
                try {
                    Thread.sleep(if (connected) 60_000L else 8_000L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (NotificationAccess.isConnected) continue
                val context = appContext ?: continue
                NotificationAccess.requestSystemRebind(context, ::appendLog)
                // 未收到监听器回调只说明此数据源尚未就绪，不能推断车机歌名异常。
                // 可能尚未连接车机、没有播放，或正在使用 CarLife/导航信息源。
                // 重绑过程仅写限频诊断日志，不按启动后的轮询次数弹出故障提示。
            }
        }, "media-watchdog").apply { isDaemon = true }.start()
    }

    /** 注册 CarLife 媒体信息 → iAP2 0x5001 的桥接（幂等，见 [ensure]）。 */
    private var nowPlayingBridgeInstalled = false

    private fun installNowPlayingBridge() {
        if (nowPlayingBridgeInstalled) return
        nowPlayingBridgeInstalled = true
        appContext?.let { io.github.shaonialife.carptocar.media.NavigationNowPlaying.ensure(it) }
        io.github.shaonialife.carptocar.media.NavigationNowPlaying.changed = ::pushNowPlayingAll
        io.github.shaonialife.carptocar.media.NavigationNowPlaying.log = ::appendLog
        CarLifeHijack.onNavigationChanged = { currentClient?.onNavigationChanged() }
        // Q4 的晚到真实源恢复绑定在各 VideoSender 上，不使用进程级首帧回调。
        // 数据源 A：CarLife 内置播放器（0x10035）——兜底，仅其内置播放器会推。
        CarLifeHijack.addMediaInfoListener { info ->
            appendLog(
                "EVENT: CarLife 歌名「${info.song}」→ 补推 iAP2 0x5001 NowPlayingUpdate",
            )
            pushNowPlayingAll()
        }
        // 数据源 B：系统媒体会话（第三方播放器 QQ音乐/网易云等）——主源。
        // 第三方播放器不触发 CarLife 的 0x10035，歌名只能从 MediaSession 拿。
        MediaSessionsState.addPlaybackListener { pushNowPlayingAll() }
    }

    /** 各链路仅在订阅后推送，并按完整载荷独立去重。 */
    private fun pushNowPlayingAll(newTurn: Boolean = false) {
        currentClient?.pushNowPlaying(newTurn)
        bluetoothServer?.pushNowPlaying()
        bluetoothClient?.pushNowPlaying()
    }

    /**
     * 合并两个歌名数据源，构造 iAP2 0x5001 载荷。
     *
     * 优先系统媒体会话（覆盖第三方播放器 + CarLife 内置播放器的绝大多数场景），
     * 读不到再取 CarLife 0x10035。确认无媒体时清屏，暂不可读时不覆盖系统曲目。
     */
    private val nowPlayingLog = io.github.shaonialife.carptocar.util.LogThrottle(10_000)

    private fun buildNowPlaying(): CarPlayNowPlaying? {
        val navigation = io.github.shaonialife.carptocar.media.NavigationNowPlaying.isNavigation()
        val snapshot = MediaSessionsState.snapshot
        val session = snapshot.song
        val system = session != null && session.title != null
        var value = if (system) {
            session!!.toCarPlayNowPlaying(android.os.SystemClock.elapsedRealtime())
        } else {
            CarLifeHijack.fallbackNowPlaying(includeArtwork = !navigation)
        }
        io.github.shaonialife.carptocar.media.NavigationNowPlaying.value(value)?.let { return it }
        // Selection may have changed while obtaining the snapshot. Restore the normal fallback
        // as a whole, rather than attaching a potentially different track's cover to old fields.
        if (navigation && !system) value = CarLifeHijack.fallbackNowPlaying()
        if (value != null && nowPlayingLog.allow("source")) {
            appendLog("NOWPLAYING-DIAG: source=${if (system) "MediaSession" else "CarLife"} durationMs=${value.durationMs} elapsedMs=${value.elapsedMs} status=${value.status}")
        }
        return value ?: Iap2NowPlaying.IDLE.takeIf { snapshot.confirmedEmpty }
    }

    /** 追加一行日志：logcat + 文件 + 进程级缓冲 + 挂屏渲染（增量行直送）。任意线程可调。 */
    fun appendLog(message: String) {
        // NUL 会写进日志文件：文本编辑器/文件管理器打不开（Read 工具也会判为二进制），
        // 用户反馈日志时等于白导。0x4301 的定长地址字段曾原样打印出多个 NUL
        // （2026-10-18 实测 216 个），这里替换成可见占位符——顺带让「字符串里有脏字节」
        // 在日志上直接可见，而不是隐形成 InetSocketAddress 的解析失败。
        val clean = if (message.indexOf('\u0000') >= 0) message.replace("\u0000", "␀") else message
        android.util.Log.i("CarPlaySender", clean)
        appContext?.let {
            DebugFileLog
                .append(it, clean)
        }
        if (!logEnabled) return
        val line =
            synchronized(logLock) {
                val stamped = '[' + timestamp.format(Date()) + "] " + clean + '\n'
                logBuilder.append(stamped)
                if (logBuilder.length > 40_000) logBuilder.delete(0, logBuilder.length - 20_000)
                stamped to logGeneration
            }
        // 增量行直送 UI：此前每行 toString 整个缓冲再 setText 全文，
        // 高频日志（触摸/帧）下是 UI 线程与 GC 的双重放大器
        logListener?.invoke(line.first, line.second)
    }

    fun logText(): String = synchronized(logLock) { logBuilder.toString() }

    /**
     * 派发系统媒体键。桌面音乐卡的按钮与车机/方向盘媒体键（Consumer HID）共用这一路径。
     *
     * 优先级：**先直投当前活跃音乐会话的 transportControls**（不依赖焦点路由，精确命中
     * 手机音乐 App，避开 CarPToCarL 自身 AudioTrack 抢占焦点导致的「暂停不生效」），
     * 直投失败再回退到 AudioManager 全局路由。
     * 活跃 CarLife 的播放/暂停先交给独立命令线程，补发明确硬键；全部投递失败仍走系统兜底。
     */
    fun dispatchMediaKey(keyCode: Int) {
        if (CarLifeHijack.handleMediaKey(keyCode) { dispatchSystemMediaKey(keyCode) }) return
        dispatchSystemMediaKey(keyCode)
    }

    private fun dispatchSystemMediaKey(keyCode: Int) {
        val action = MediaSessionsState.transportActionFor(keyCode)
        if (action >= 0 && MediaSessionsState.dispatchTransport(action)) {
            return
        }
        // 回退：无活跃会话 / 动作不受支持时走系统焦点路由
        val ctx = appContext ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    /** 语音键经独立队列写入 CarLife，避免本地 socket 写入阻塞车机收帧线程。 */
    private val carLifeCommandSender =
        java.util.concurrent.ThreadPoolExecutor(
            1,
            1,
            0L,
            java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(2),
            { runnable -> Thread(runnable, "carlife-cmd").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy(),
        )

    /**
     * 车机语音键 → CarLife 硬键（0x68008）的状态机（1.2.22）。
     *
     * 实测这台车的语音键走 AirPlay 事件通道 `requestSiri`（siriAction=2 按下 / 3 松开），
     * 不是 iAP2 `0x6802` 的 HID `0xCF`；两条通路都收进同一个 [VoiceKeyRouter]，
     * 由它做边沿触发和收尾判定。Q4 的 requestSiri 松手将收尾交给小布。这里只负责把动作搬去
     * [carLifeCommandSender]，不占 iAP2 收帧线程。
     */
    private val voiceKey =
        VoiceKeyRouter(
            send = { keycode ->
                carLifeCommandSender.execute {
                    val queued = CarLifeHijack.sendVoiceKey(keycode)
                    appendLog(
                        "CARLIFE: 车机语音键 0x%02X → 9340 / 0x68008 ".format(keycode) +
                            if (queued) "已入队" else "未入队（触摸通道不可用或队列已满）",
                    )
                }
            },
            log = ::appendLog,
        )

    // ---- 会话对象（进程级所有权；Activity 重建不影响）----

    private var wifiConnector: WifiCarPlayConnector? = null

    /**
     * 当前已绑定到哪个车机热点（bindCarWifiAndRegister 成功后写入）。
     * 端点交接时若已绑定到同一 SSID，跳过二次 bindCurrentWifi——它内部先
     * release() 解绑，会打断刚注册好的 ctrl mDNS 广播并白等系统重连。
     */
    @Volatile
    private var boundCarSsid: String? = null

    /** WiFi 绑定互斥：auto-join 与端点交接两条路径可能同时绑定同一热点。 */
    private val wifiBindLock = Any()

    /**
     * 「入网请求」互斥与去重（见 [WifiJoinGate] 与 [WIFI_JOIN_DEDUPE_MS]）。
     *
     * 两条路径（0x5703 / 0x4301）会在同一瞬间各发一次入网，而
     * `joinCarPlayNetwork` 第一行就是 `release()`——后发的会把先发的注销掉。
     */
    private val wifiJoinGate = WifiJoinGate(WIFI_JOIN_DEDUPE_MS)

    /** DCL 双检锁的可发布字段（无 volatile 的双检锁是坏发布——虽然当前仅主线程调用，别留隐患）。 */
    @Volatile
    private var bluetoothServer: Iap2BluetoothServer? = null
    private var bluetoothClient: Iap2BluetoothClient? = null
    private var ctrlAdvertiser: CarPlayCtrlAdvertiser? = null

    /**
     * 蓝牙监听是「兼容模式的常开挂机」而不是「本轮连接拉起来的」。
     *
     * 只影响 [isSessionRunning] 的判定——不能让它冒充「有会话在跑」，
     * 否则 `maybeAutoConnect` 会以为自己已经在连、通知栏会写成「蓝牙已连上车机」。
     * 一旦真有设备连进来（[Iap2BluetoothServer] 的 onPeerConnected）立刻清零。
     */
    @Volatile
    private var idleListening = false
        set(value) {
            if (field == value) return
            field = value
            notifyConnectionStatusChanged()
        }

    /**
     * 用户在本轮里**手动断过**（或关掉了开关）：常开监听不再自动复活。
     *
     * 没有这一位的话，「断开」之后 30 秒看门狗又会把监听拉起来——用户明确叫停的东西
     * 自己回来了，车机在旁边时还会重新握手。下一次点「启动连接」或重新打开开关才清。
     */
    @Volatile
    private var compatSuppressed = false
    private var btCompatWatchdogStarted = false

    /**
     * 常驻 `_airplay._tcp` 发现器（对照 catplay 的常驻 Bonjour cache）。
     * 加入热点即开始后台发现，交接端点时地址多半已就绪，不再现查现等。
     */
    private var endpointBrowser: CarPlayServiceBrowser? = null

    @Volatile
    var videoSender: VideoSender? = null
        set(value) {
            if (field === value) return
            field = value
            notifyConnectionStatusChanged()
        }

    @Volatile
    var audioSender: AudioSender? = null
    @Volatile private var navigationAudioSender: NavigationAudioSender? = null
    private val loggedNavigationUnavailable = AtomicBoolean()
    private val audioEpoch = SessionEpoch()

    @Volatile
    var currentClient: AirPlayClient? = null
        set(value) {
            if (field !== value) {
                audioEpoch.begin(value)
                loggedNavigationUnavailable.set(false)
            }
            field = value
        }

    @Volatile
    var currentHiddenSource: HiddenDisplaySource? = null

    /** 首次 RECORD 早于 iAP2 就绪时，等待控制认证以重申资源和输入模式。 */
    private const val MIB3_CONTROL_WAIT_MS = 2_500L

    /**
     * 音频 SETUP 之前等隧道控制会话（MFi）就绪的上限（ms）。
     *
     * 2026-11-06 实车：抢在 MFi 前发音频，车机 5097ms 才回、期间 MFi 20B/32B 挑战
     * 连续静默；对齐之后（同源项目在 CL39 上）音频 SETUP 往返只有 172ms。
     * 取 6s 覆盖正常的 16B/20B 挑战 + 一次重试；等不到就照发，不能因为音频拖死主链路。
     */
    private const val AUDIO_CONTROL_SESSION_WAIT_MS = 6_000L

    /** 车机没起 AirPlay 服务时「叫醒」的最大次数（每 10s 最多一次，见 AirPlayClient.onPortRefused）。 */
    private const val CARPLAY_WAKE_MAX_TIMES = 3

    /** 两次「叫醒」的最小间隔（ms）：比 AirPlay 端口重试节奏慢，避免把 iAP2 会话喂成噪声。 */
    private const val CARPLAY_WAKE_GAP_MS = 10_000L

    /** 兼容模式常开监听的复检间隔：监听/占位记录掉了多久之内必须被发现。 */
    private const val BT_COMPAT_REVIVE_MILLIS = 30_000L


    /** 会话建立互斥（端点交接 → 配对 → 推流全程只允许一条）。 */
    val sessionStarting = AtomicBoolean(false)

    private fun clearSessionStarting() {
        if (sessionStarting.getAndSet(false)) notifyConnectionStatusChanged()
    }

    /**
     * 交接流程已在跑、但 AirPlayClient 尚未创建时收到的晚到端点（0x4301）。
     * 配对线程起步时取用一次后清空——此刻没有 client 可更新，丢了就白等到下一轮。
     */
    @Volatile
    private var pendingEndpointUpdate: Iap2SenderSession.CarPlayEndpoint? = null

    /** 用户取消连接：配对线程在关键检查点看到后中止（mDNS/配对等待无法中途打断，粒度秒级）。 */
    @Volatile
    var connectCancelled: Boolean = false

    /**
     * 空端点等待观察者的**代际**：每新起一个就自增，旧观察者看到代际变化即退出。
     *
     * 2026-10-26 别克 E2LB 日志：车机每 ~40 秒把链路掐掉一次（收到 0x4300 后停止 ACK，
     * 我方重传看门狗拆链），每次重连都新起一个观察者而旧的只认 connectCancelled——
     * 于是 5 轮之后同一时刻有 5 个观察者在跑，日志里同时出现「已等 30s / 61s / 122s /
     * 153s」，看起来像时间倒流。
     */
    private val pendingWatchGeneration = AtomicInteger(0)

    /**
     * 一次「启动连接」内的等待预算起点（[PENDING_START_SESSION_WAIT_MS] 从这次点击算起）。
     *
     * 不能每轮会话重置：车机反复断链重连时，旧实现每轮重新计 5 分钟，等于**永不超时**，
     * 用户看到的「最多等 5 分钟」是假的，连接会一直原地打转。
     */
    @Volatile
    private var pendingWaitBudgetStartedAt: Long = 0L

    /** 本周期的等待预算已耗尽：后续观察者不再重复拆链/刷日志，等用户重新点「启动连接」。 */
    @Volatile
    private var pendingWaitGaveUp: Boolean = false

    /**
     * 最后一次拿到完整热点信息的端点（SSID / 密码 / 地址）。
     *
     * 解冻恢复要靠它重走整轮交接：`onCarPlayEndpoint` 认的只有这条报文里的东西，
     * 而车机不会因为「手机刚从冻结里出来」再补发一遍 0x4301。
     */
    @Volatile
    private var lastGoodEndpoint: Iap2SenderSession.CarPlayEndpoint? = null

    /** 用户新连接/最终断开时切换轮次；临时 retireSession 不清除此状态。 */
    private val pendingCtrlInvite = io.github.shaonialife.carptocar.net.PendingCtrlInvite(
        clock = { android.os.SystemClock.elapsedRealtime() },
    )

    /** 解冻恢复的互斥：一次只允许一条恢复线程，避免冻结抖动叠出好几轮并行重建。 */
    private val freezeRecovery = AtomicBoolean(false)

    /** 用户当前是否希望保持连接（「启动连接」置 true、「断开」置 false）——解冻恢复的前置条件。 */
    @Volatile
    private var sessionWanted: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyConnectionStatusChanged()
        }
    internal val connectionRequested: Boolean get() = sessionWanted

    internal val playbackOwner: AirPlayClient?
        get() = currentClient?.takeIf { sessionWanted && !connectCancelled && it.realSourceStarted && isStreaming() }

    internal fun hasActiveTransport(): Boolean = hasActiveTransport(videoSender, currentClient)

    @Volatile
    internal var onNotificationStateChanged: (() -> Unit)? = null

    internal fun notifyConnectionStatusChanged() {
        onNotificationStateChanged?.invoke()
    }

    /**
     * 当前连接阶段的一句话提示（英雄卡副标题用，详细过程看日志）。
     * 由各阶段显式设置；null 时 UI 显示默认文案。
     */
    @Volatile
    var phaseHint: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyConnectionStatusChanged()
        }

    /** 取消「连接中」：停链路 + 置取消标志，卡在错误网络/等待回连时用户可主动脱身。 */
    fun cancelConnecting(context: Context) {
        connectCancelled = true
        appendLog("SESSION: 用户取消连接——正在停止蓝牙/WiFi 链路")
        disconnect(context)
        // 强制释放互斥：配对流程线程可能阻塞在不可中断的连接/mDNS 等待上（如手机
        // 不在热点网段时连热点 IP），finally 遥遥无期——用户显式取消即强制解锁，
        // 否则英雄卡永久「正在连接」（旧流程产出已被 retireSession 清理，无冲突）
        clearSessionStarting()
        phaseHint = "已取消连接"
    }

    /**
     * 发送端 BT 链路断开（保活泵退出）。配对进行中（未推流）时本轮已注定失败——
     * 立即释放「会话处理中」互斥并唤醒卡住的等待。
     *
     * 为什么必须做（上游 0.1.14 奥迪 3315 真机定谳，别克 E2LB 同症）：车机 15s 看门狗
     * 拆链后**立刻回连**并完整重走 Phase 1，新端点却被上一轮还卡在 WiFi 加入里的
     * 僵尸轮次挡住（「已有会话在处理中」），于是只剩 keep-alive 干等到用户放弃。
     *
     * 置 [connectCancelled] 让卡在 WiFi 加入等分片检查的配对线程在 ≤200ms 内退场；
     * **不停 BT 组件**（车机大概率立刻回连，监听必须留着）。新轮次起步处会清掉本标志。
     */
    @Volatile private var preTcpHandover = io.github.shaonialife.carptocar.net.PreTcpHandover({ android.os.SystemClock.elapsedRealtime() })

    private fun noteBtHandover(decision: String) {
        val client = currentClient
        val generation = pendingCtrlInvite.currentGeneration()
        val networkVerified = boundCarSsid?.let { runCatching { carWifiReady(it) }.getOrNull() }
        appendLog("HANDOVER-DIAG: btClosed decision=$decision uptimeMs=${android.os.SystemClock.uptimeMillis()} " +
            "inviteGeneration=$generation pendingInviteAgeMs=${generation?.let(pendingCtrlInvite::peekAge)} recentInviteAgeMs=${generation?.let(pendingCtrlInvite::recentAge)} " +
            "targetConfigured=${runCatching { appContext?.let { io.github.shaonialife.carptocar.bt.TargetDevicePrefs.get(it) != null } }.getOrNull()} credentialsCached=${lastCarWifi != null} " +
            "boundTargetCached=${boundCarSsid != null} networkCached=${wifiConnector?.currentNetwork != null} " +
            "policyWifiReady=$networkVerified physicalNetwork=${wifiConnector?.diagnosticBinding()} client=${client?.let(System::identityHashCode)} " +
            "controlAlive=${client?.controlConnectionAlive == true} setupPending=${sessionStarting.get()} " +
            "videoRunning=${videoSender?.isRunning == true} sourceStreaming=${CarLifeHijack.isStreaming} " +
            "workCurrent=${connectionWork.capture().isCurrent} cancelled=$connectCancelled; snapshot is current state, not callback-origin proof")
    }

    private fun captureBtCallbacks(source: String): io.github.shaonialife.carptocar.bt.BtSessionCallbacks {
        val work = connectionWork.capture()
        return io.github.shaonialife.carptocar.bt.BtSessionCallbacks(
            diagnosticConnection = work.diagnosticId,
            diagnosticLog = { appendLog(it) },
            isCurrent = { work.isCurrent },
            onEndpoint = { endpoint, link -> onCarPlayEndpoint(endpoint, source, work, { link.isCurrent }) },
            onWifi = { wifi, link -> onWifiCredentials(wifi, work, { link.isCurrent }) },
            onUpdate = { endpoint, link -> onLateEndpoint(endpoint, source, work, { link.isCurrent }) },
            onClosed = { link -> onSenderLinkClosed(link, work) },
            onConnected = { link -> work.runIfCurrent {
                if (link.isCurrent && idleListening) {
                    idleListening = false
                    appendLog("BT: 兼容模式的挂机监听已转为正式会话")
                }
            } },
        )
    }

    fun onSenderLinkClosed(link: io.github.shaonialife.carptocar.bt.BtLinkOwnership.Token) =
        onSenderLinkClosed(link, connectionWork.capture())

    private fun onSenderLinkClosed(link: io.github.shaonialife.carptocar.bt.BtLinkOwnership.Token, work: WorkEpoch.Ticket) {

        if (!link.isCurrent) { appendLog("BT-LIFECYCLE: ignored replaced close owner=${link.id} direction=${link.direction}"); return }
        if (!work.isCurrent) return
        val setup = setupWork.capture()
        val window = preTcpHandover
        val wifiReady = boundCarSsid?.let(::carWifiReady) == true
        val recent = pendingCtrlInvite.currentGeneration()?.let(pendingCtrlInvite::recentAge) != null
        if (videoSender?.isRunning == true) { noteBtHandover("KEEP_VIDEO"); return }
        if (sessionStarting.get() && currentClient?.controlConnectionAlive == true) {
            noteBtHandover("KEEP_LIVE_SETUP")
            return
        }
        val claim = window.retain(sessionWanted && !connectCancelled && work.isCurrent && setup.isCurrent &&
            sessionStarting.get() && wifiReady && recent)
        if (claim != null) {
            noteBtHandover("KEEP_PRE_TCP")
            if (claim.first) Bg.run("bt-handover-grace") {
                sleepQuietly(claim.remainingMs)
                if (!work.isCurrent || !setup.isCurrent || preTcpHandover !== window) return@run
                if (hasActiveTransport()) return@run
                cancelBtSetup(link, work, setup, "BT_PRE_TCP_GRACE_EXPIRED")
            }
            return
        }
        if (link.isCurrent && sessionStarting.get()) cancelBtSetup(link, work, setup, "BT_SETUP_CLOSED")
        else noteBtHandover("NO_PENDING_SETUP")
    }

    /** Cancel this setup, not the user's connection intent. Old finally no longer owns cleanup. */
    private fun cancelBtSetup(
        link: io.github.shaonialife.carptocar.bt.BtLinkOwnership.Token,
        work: WorkEpoch.Ticket,
        setup: WorkEpoch.Ticket,
        reason: String,
    ) {
        var retired: AirPlayClient? = null
        var pending: Iap2SenderSession.CarPlayEndpoint? = null
        var cancelled = false
        work.runIfCurrent { setup.runIfCurrent {
            val live = hasActiveTransport()
            if (!live && sessionStarting.get() && !connectCancelled &&
                link.canCancelSetup(graceExpired = reason == "BT_PRE_TCP_GRACE_EXPIRED")) {
                noteBtHandover(reason)
                retired = currentClient
                currentClient = null
                pending = pendingEndpointUpdate
                pendingEndpointUpdate = null
                BtSessionGate.sessionActive = false
                connectBudget.end(cause = reason, keywords = "BT handover")
                appendLog("CONNECT-DIAG: setup cancelled reason=$reason btDirection=${link.direction} btOwner=${link.id}; connection intent retained")
                SessionTrace.sessionEnd(reason)
                setupWork.end()
                clearSessionStarting()
                cancelled = true
            }
        } }
        retired?.dispose() // Immutable captured instance; a successor may already have published another client.
        if (!cancelled) return
        val next = pending
        if (next != null) Bg.run("bt-late-endpoint") {
            if (work.isCurrent && !connectCancelled && !compatSuppressed)
                onCarPlayEndpoint(next, "BT取消后接续晚到端点", work)
        } else work.runIfCurrent { scheduleConnectRetry(reason) }
    }

    /** 系统恢复调度只触发状态复核，心跳间隔本身不能证明连接已失效。 */
    fun onProcessResumed(frozenMillis: Long) {
        if (!sessionWanted) {
            appendLog("PROC: 用户已断开，跳过恢复")
            return
        }
        if (!freezeRecovery.compareAndSet(false, true)) {
            appendLog("PROC: 正在检查连接，跳过重复检查")
            return
        }
        val work = connectionWork.capture()
        val interruptedSetup = setupWork.capture()
        Bg.run("freeze-recovery") {
            try {
                recoverAfterFreeze(frozenMillis, work, interruptedSetup)
            } catch (error: Exception) {
                appendLog("PROC: 恢复检查异常 - ${error.message ?: error.javaClass.simpleName}")
            } finally {
                freezeRecovery.set(false)
            }
        }
    }

    /** 让控制读线程和网络回调先处理积压事件。已失效的连接共用普通重试队列。 */
    private fun recoverAfterFreeze(frozenMillis: Long, work: WorkEpoch.Ticket, interruptedSetup: WorkEpoch.Ticket) {
        sleepQuietly(1_500)
        work.runIfCurrent {
            if (connectCancelled || !sessionWanted || CarIdleGuard.isDue()) return@runIfCurrent
            val client = currentClient
            val sender = videoSender
            val decision = recoveryAfterStall(
                transportLive = hasActiveTransport(sender, client),
                setupCurrent = interruptedSetup.isCurrent,
                starting = sessionStarting.get(),
                networkLost = wifiLinkLost,
                endpointKnown = lastGoodEndpoint != null,
            )
            appendLog("PROC: 心跳迟到 ${frozenMillis}ms 恢复判断=$decision setup=${interruptedSetup.diagnosticId} " +
                "controlAlive=${client?.controlConnectionAlive == true} videoRunning=${sender?.isRunning == true}")
            when (decision) {
                StallAction.RETRY -> interruptedSetup.runIfCurrent retry@{
                    // 同一轮控制已关闭但视频线程还未观察到写失败时，释放它再排队。
                    if (sessionStarting.get() || currentClient !== client || videoSender !== sender ||
                        hasActiveTransport(sender, client)) return@retry
                    if (client != null || sender != null) retireSession()
                    restartBluetoothForRecovery()
                    scheduleConnectRetry("心跳停顿后控制或视频已结束")
                }
                StallAction.WAIT_FOR_BLUETOOTH -> restartBluetoothForRecovery()
                StallAction.KEEP, StallAction.WAIT_FOR_SETUP, StallAction.WAIT_FOR_NETWORK -> Unit
            }
        }
    }

    /** 恢复前把蓝牙组件拉起来（已运行则空操作）。真车/测试台两条路径都拉，判断交给组件自身。 */
    private fun restartBluetoothForRecovery() {
        if (bluetoothClient?.isRunning == true && bluetoothServer?.isRunning == true) return
        runCatching { bluetoothClient?.start() }
        runCatching { bluetoothServer?.start() }
        appendLog("PROC: 蓝牙链路已重新拉起（等车机重新下发 0x4301）")
    }

    /**
     * 「车机只认苹果设备」兼容模式（[BtCompatPrefs]，默认关）：挂机监听 + 占位 SDP 记录。
     *
     * 场景（2026-11-07 宝马 iD6）：车机在蓝牙设备列表里直接给本机打
     * `设备不支持 Apple CarPlay`。这句判定发生在 iAP2 之前，改 0x4300 之类全都无效——
     * 它看的是发现层（EIR 有没有 iPhone 的 CarPlay UUID、SDP 里有没有对应服务）。
     * Android 应用层写不了 EIR，能做的只有多注册两条占位 SDP 记录，
     * 并**在 App 一启动就把服务发布出去**（按「先配对、后开 App」的顺序操作时，
     * 车机那一瞥看不到任何服务，很容易把设备记成「不支持」）。
     *
     * 关掉只撤占位记录，不动已经在跑的控制链路——这一刀的语义是「别再声明苹果身份」，
     * 不是「断开连接」。
     *
     * [fromUser] 区分「用户刚拨了开关」和「Activity 重建时按偏好补齐」：前者要解除
     * 手动断开留下的抑制，后者不能——否则用户点过「断开」，回到界面又被挂上监听。
     */
    fun applyBtCompat(
        enabled: Boolean,
        fromUser: Boolean = false,
    ) {
        val server = bluetoothServer ?: return
        if (!enabled) {
            idleListening = false
            server.stopProbe()
            return
        }
        if (io.github.shaonialife.carptocar.bt.BtCompatResumePolicy.needsNewConnection(fromUser, compatSuppressed, connectCancelled)) {
            val context = appContext ?: return
            appendLog("CONNECT-DIAG: explicit compat resume starts a fresh connection, not a cancelled listener")
            startConnection(context)
            return
        }
        if (compatSuppressed) return
        if (!server.hasPermission()) {
            // 首次启动还没授权：不刷屏，等授权后由看门狗在 30 秒内自己挂上
            return
        }
        val work = connectionWork.capture()
        Bg.run("bt-compat-listen") {
            if (!work.isCurrent) return@run
            if (isSessionRunning() || sessionStarting.get()) {
                // 正在连/已在跑：start() 幂等，顺带把占位记录同步到当前开关状态
                work.runIfCurrent { server.start() }
                return@run
            }
            var started = false
            work.runIfCurrent { idleListening = true; started = server.start() }
            if (started) {
                appendLog("BT: 兼容模式——蓝牙监听常开（iAP2 + CarPlay 占位 SDP）")
            } else {
                work.runIfCurrent { idleListening = false }
            }
        }
    }

    /** 兼容模式看门狗：常开的监听死了（accept 异常退出、蓝牙被关又打开）就自己拉回来。 */
    private fun startBtCompatWatchdog() {
        if (btCompatWatchdogStarted) return
        btCompatWatchdogStarted = true
        Thread({
            while (true) {
                try {
                    Thread.sleep(BT_COMPAT_REVIVE_MILLIS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val ctx = appContext ?: continue
                if (!BtCompatPrefs.enabled(ctx) || compatSuppressed) continue
                // 连接流程/推流中由它们自己维护监听，这里不插手
                if (sessionStarting.get() || isStreaming()) continue
                val server = bluetoothServer ?: continue
                if (server.isRunning && server.isProbeRunning) continue
                if (!server.hasPermission()) continue
                if (server.isRunning) {
                    // 监听在但占位没了（极少见：注册被系统拒过）：只补挂记录
                    server.start()
                    continue
                }
                idleListening = true
                if (server.start()) {
                    appendLog("BT: 兼容模式——常开监听已自动恢复")
                } else {
                    idleListening = false
                }
            }
        }, "bt-compat-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun showRetryStopped(work: WorkEpoch.Ticket, current: () -> Boolean) {
        work.runIfCurrent {
            if (!sessionWanted || connectCancelled || sessionStarting.get() || hasActiveTransport() || !current()) return@runIfCurrent
            val hint = if (connectRetry.exhausted) ConnectionText.RETRY_STOPPED else ConnectionText.WAIT_CAR
            if (phaseHint == hint) return@runIfCurrent
            phaseHint = hint
            appendLog(if (connectRetry.exhausted) "RETRY: 已重试 ${CONNECT_RETRY_BACKOFF_MS.size} 次，停止自动重试" else "RETRY: 等待车机，暂停重连")
        }
    }

    /**
     * 一轮建链失败后的自动重试（3s / 10s / 30s 三档）。
     *
     * 旧实现失败即收工：2026-11-02 日志里 18:01:17 失败后到 18:12:47 整整 11 分钟
     * 零动作，而车机在这期间发了 5 次 ctrl 邀请。车机侧「半握手」状态（SETUP 回 200
     * 却立刻 FIN、事件口 ECONNREFUSED）多半只是上一轮被硬断后没清干净——它自己会好，
     * 我们不去试就永远连不上。
     *
     * 三次用完就停：还在失败说明是车机侧真的坏了（需要重启车机侧 CarPlay），
     * 继续怼只会刷屏并把 CarLife 引擎反复踢下线。
     */
    private fun scheduleConnectRetry(reason: String) {
        val work = connectionWork.capture()
        val endpoint = lastGoodEndpoint ?: return
        if (!mayRetry(endpoint.ssid)) {
            showRetryStopped(work) { lastGoodEndpoint === endpoint }
            return
        }
        val rememberedWork = if (endpoint === rememberedEndpoint) rememberedWifiWork.capture() else null
        val eligible = {
            !connectCancelled && sessionWanted && lastGoodEndpoint === endpoint &&
                rememberedWork?.isCurrent != false
        }
        val ticket = connectRetry.queue { work.isCurrent && eligible() && !hasActiveTransport() && !sessionStarting.get() }
        if (ticket == null) {
            if (connectRetry.exhausted) showRetryStopped(work) { eligible() && connectRetry.exhausted }
            return
        }
        val attempt = checkNotNull(ticket.attempt)
        val delay = CONNECT_RETRY_BACKOFF_MS[attempt - 1]
        connectRetry.whilePending(ticket) {
            if (work.isCurrent && eligible()) phaseHint = "重试 $attempt · 等待重连"
        }
        Bg.run("connect-retry") {
            try {
                if (!work.isCurrent || !connectRetry.isPending(ticket)) return@run
                appendLog("RETRY: $reason——${delay / 1_000}s 后自动重试（第 $attempt/${CONNECT_RETRY_BACKOFF_MS.size} 次）")
                Thread.sleep(delay)
                if (!work.isCurrent || !connectRetry.isPending(ticket) || !eligible()) return@run
                onCarPlayEndpoint(endpoint, "建链失败自动重试 #$attempt", work, eligible, retryTicket = ticket)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                connectRetry.release(ticket)
            }
        }
    }

    /**
     * 车机 ctrl 邀请到达（车机已发现手机、AirPlay 窗口已开）。
     *
     * 空闲态收到邀请 = 对方正在等我们连，比任何退避计时器都权威：立刻把挂着的重试
     * 作废、马上起一轮。
     *
     * 推流态只记录邀请；旧 ID7 日志中的先后关联不能证明邀请要求拆除正常会话。
     * 不缓存本次邀请供之后重试使用；真实控制/视频故障仍由各自的故障路径处理。
     */
    private fun onCtrlInvite(receiverId: String?) {
        if (!sessionWanted || connectCancelled) return
        val work = connectionWork.capture()
        val inviteGeneration = pendingCtrlInvite.currentGeneration() ?: return
        val target = appContext?.let { TargetDevicePrefs.get(it)?.address }
        appendLog("FLOW-DIAG: connection=${connectionWork.capture().diagnosticId} event=CTRL_INVITE inviteGeneration=$inviteGeneration " +
            "targetMatches=${io.github.shaonialife.carptocar.net.WifiIdentityProof.matchesReceiver(target, receiverId)} setupPending=${sessionStarting.get()} " +
            "controlAlive=${currentClient?.controlConnectionAlive == true} videoRunning=${isStreaming()} network=${wifiConnector?.currentNetwork}; request-received-only")
        if (!sessionStarting.get() && hasActiveTransport()) {
            onCtrlInviteWhileStreaming()
            return
        }
        if (sessionStarting.get() && currentClient?.controlConnectionAlive == true) {
            pendingCtrlInvite.invalidate(inviteGeneration)
            appendLog("CONNECT-DIAG: fresh ctrl invite delivered to live attempt; not cached for a later retry")
            return
        }
        // 所有非推流态邀请统一记账，等待窗口不再依赖无有效期的累计计数。
        if (!pendingCtrlInvite.record(inviteGeneration, io.github.shaonialife.carptocar.net.WifiIdentityProof.matchesReceiver(target, receiverId))) return
        val (endpoint, endpointWork) = synchronized(wifiMemoryLock) {
            val current = lastGoodEndpoint ?: rememberedEndpoint
            current to if (current != null && rememberedEndpoint === current) rememberedWifiWork.capture() else connectionWork.capture()
        }
        if (endpoint == null) {
            appendLog(
                "CTRL: 车机邀请到达（receiver=${receiverId ?: "?"}）——但还没有热点端点；" +
                    "已挂起待决邀请（catplay cache_miss 自愈），端点晚到时直接接续，不再空等",
            )
            return
        }
        if (endpoint === rememberedEndpoint && !io.github.shaonialife.carptocar.net.WifiIdentityProof.matchesReceiver(target, receiverId)) {
            appendLog("WIFI-MEMORY: invitation lacks matching target identity; keep waiting for BT or target invitation")
            return
        }
        if (sessionStarting.get()) {
            appendLog("CTRL: 车机邀请到达——本轮已有会话在处理中，交给它（不并行再起一轮）")
            return
        }
        if (!mayRetry(endpoint.ssid)) return
        val eligible = {
            work.isCurrent && endpointWork.isCurrent && !connectCancelled && sessionWanted &&
                !hasActiveTransport() && (lastGoodEndpoint ?: rememberedEndpoint) === endpoint &&
                pendingCtrlInvite.currentGeneration() == inviteGeneration
        }
        var pending: ConnectRetry.Ticket? = null
        work.runIfCurrent {
            if (eligible() && !sessionStarting.get()) pending = connectRetry.prioritizeInvite()
        }
        val ticket = pending
        if (ticket == null) {
            if (!connectRetry.exhausted) return
            showRetryStopped(work) { eligible() && connectRetry.exhausted }
            appendLog("CTRL: 收到车机邀请，已达重试上限")
            return
        }
        appendLog("CTRL: 车机邀请到达（receiver=${receiverId ?: "?"}）且当前空闲——立即发起一轮连接")
        Bg.run("ctrl-invite-connect") {
            try {
                if (!connectRetry.isPending(ticket) || !eligible()) return@run
                onCarPlayEndpoint(endpoint, "车机 ctrl 邀请触发", endpointWork, eligible, retryTicket = ticket)
            } finally {
                connectRetry.release(ticket)
            }
        }
    }

    /** 邀请不是链路失败证据：不修改端点、工作代次、重试计数或当前流。 */
    private fun onCtrlInviteWhileStreaming() {
        val now = android.os.SystemClock.uptimeMillis()
        val seen = ++streamingInviteCount
        val sincePrev = if (lastStreamingInviteAt == 0L) -1L else now - lastStreamingInviteAt
        lastStreamingInviteAt = now
        appendLog(
            "CTRL-INVITE: streaming=true action=observe count=$seen intervalMs=$sincePrev " +
                "controlAlive=${currentClient?.controlConnectionAlive == true} " +
                "controlReady=${currentClient?.controlSessionReady == true}; 保留当前会话，故障由原路径处理",
        )
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 本轮的完整热点凭据供系统断开网络后重新绑定。 */
    @Volatile
    private var lastCarWifi: Iap2SenderSession.WifiConfiguration? = null

    private val rememberedWifiWork = WorkEpoch()
    private val wifiMemoryLock = Any()
    @Volatile private var unreadableWifiTarget: String? = null
    @Volatile private var freshWifiThisStart: Iap2SenderSession.WifiConfiguration? = null
    @Volatile private var projectionEstablished = false

    /** 复用本轮在场信号。没有车辆时不主动扫描，也不把上次保存的端点当作仍在场。 */
    private fun recoveryState(ssid: String?): PairingRecovery? {
        val established = projectionEstablished
        val due = CarIdleGuard.isDue()
        if (!established && !due) return null
        val context = appContext ?: return PairingRecovery.ABSENT
        val target = TargetDevicePrefs.get(context)?.address ?: return PairingRecovery.ABSENT
        val bluetooth = CarIdleGuard.targetBluetooth(context, target)
        val invite = pendingCtrlInvite.currentGeneration()?.let(pendingCtrlInvite::recentAge) != null
        val wifi = !bluetooth && !invite && !due && !ssid.isNullOrBlank() &&
            (carWifiReady(ssid) || wifiConnector?.observed(ssid) == true)
        return PairingRecovery.assess(established, due, bluetooth, invite, wifi)
    }

    private fun mayRetry(ssid: String?): Boolean = recoveryState(ssid) != PairingRecovery.ABSENT

    @Volatile private var initialWifiPrompts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var rememberedWifi: io.github.shaonialife.carptocar.net.VerifiedWifi? = null
    @Volatile private var rememberedEndpoint: Iap2SenderSession.CarPlayEndpoint? = null
    @Volatile private var rememberedSetup: WorkEpoch.Ticket? = null

    private fun sameWifi(a: Iap2SenderSession.WifiConfiguration, b: Iap2SenderSession.WifiConfiguration): Boolean =
        a.ssid == b.ssid && a.passphrase == b.passphrase && a.securityType == b.securityType

    private fun cachedEndpoint(wifi: Iap2SenderSession.WifiConfiguration) = Iap2SenderSession.CarPlayEndpoint(
        wifi.ssid, wifi.passphrase, wifi.channel, wifi.securityType, 0, null, null, null, emptyList(),
    )

    /** Invalidate only the cached attempt; the normal BT path stays available. */
    private fun discardRememberedWifiAttempt() {
        var retired: AirPlayClient? = null
        connectionWork.capture().runIfCurrent {
            // A working control socket already proved its network; do not disrupt it on a refresh.
            if (videoSender?.isRunning == true || currentClient?.controlConnectionAlive == true) return@runIfCurrent
            val setup = rememberedSetup
            if (sessionStarting.get() && setup?.isCurrent != true) return@runIfCurrent
            rememberedWifiWork.end()
            val endpoint = rememberedEndpoint
            fun withdrawNetwork() {
                wifiJoinGate.reset()
                wifiConnector?.release()
                boundCarSsid = null
                if (lastGoodEndpoint === endpoint) lastGoodEndpoint = null
            }
            if (setup?.isCurrent == true) setup.runIfCurrent {
                retired = currentClient // Capture before reopening the setup mutex.
                setupWork.end()
                withdrawNetwork()
                connectRetry.cancelPending()
                clearSessionStarting()
            } else withdrawNetwork()
            rememberedSetup = null
            rememberedEndpoint = null
            rememberedWifi = null
        }
        retired?.dispose()
    }

    fun onRememberedWifiTargetChanged() = synchronized(wifiMemoryLock) {
        unreadableWifiTarget = null
        freshWifiThisStart = null
        if (rememberedWifi != null) discardRememberedWifiAttempt()
    }

    fun canClearRememberedWifi(): Boolean = !sessionWanted && !isSessionRunning() && !sessionStarting.get()

    fun clearRememberedWifi(context: Context): Boolean = synchronized(wifiMemoryLock) {
        if (!canClearRememberedWifi()) return false
        val target = TargetDevicePrefs.get(context)?.address ?: return true
        val memory = io.github.shaonialife.carptocar.net.CarWifiMemory(context)
        rememberedWifiWork.end()
        rememberedWifi = null
        rememberedEndpoint = null
        rememberedSetup = null
        unreadableWifiTarget = null
        freshWifiThisStart = null
        lastCarWifi = null
        lastGoodEndpoint = null
        memory.clear(target)
        ssidSink?.invoke("")
        appendLog("WIFI-MEMORY: cleared selected vehicle credentials; pairing identity unchanged")
        true
    }

    private fun rememberConnectedWifi(context: Context, endpoint: Iap2SenderSession.CarPlayEndpoint, target: String?) {
        if (target == null || TargetDevicePrefs.get(context)?.address?.equals(target, true) != true) return
        if (rememberedWifi?.target?.equals(target, true) == true) return
        val wifi = Iap2SenderSession.WifiConfiguration(endpoint.ssid, endpoint.passphrase, endpoint.channel, endpoint.securityType)
        if (lastCarWifi?.let { sameWifi(it, wifi) } != true || !carWifiReady(wifi.ssid)) return
        val peerMatches = target.equals(BtSessionGate.activePeerAddress, true)
        val cachedProof = rememberedWifi?.let { it.target.equals(target, true) && sameWifi(it.wifi, wifi) } == true
        if (!peerMatches && !cachedProof) return
        val work = connectionWork.capture()
        Bg.run("wifi-memory-save") {
            work.runIfCurrent {
                if (TargetDevicePrefs.get(context)?.address?.equals(target, true) != true) return@runIfCurrent
                runCatching { io.github.shaonialife.carptocar.net.CarWifiMemory(context).save(
                    io.github.shaonialife.carptocar.net.VerifiedWifi(target, wifi, System.currentTimeMillis()))
                }.onSuccess { saved ->
                    unreadableWifiTarget = null
                    if (saved) appendLog("WIFI-MEMORY: verified credentials fixed until manual reset")
                }
                    .onFailure { appendLog("WIFI-MEMORY: save unavailable type=${it.javaClass.simpleName}; normal connection unchanged") }
            }
        }
    }

    private fun loadFixedWifi(context: Context): io.github.shaonialife.carptocar.net.VerifiedWifi? = synchronized(wifiMemoryLock) {
        val target = TargetDevicePrefs.get(context)?.address ?: return null
        rememberedWifi?.takeIf { it.target.equals(target, true) }?.let { return it }
        val memory = io.github.shaonialife.carptocar.net.CarWifiMemory(context)
        val state = memory.readState(target)
        val saved = state.value
        rememberedWifi = saved
        if (saved == null && state.occupied) {
            if (unreadableWifiTarget != target) {
                appendLog("WIFI-MEMORY: no readable credentials; normal connection will relearn after success")
            }
            unreadableWifiTarget = target
        } else unreadableWifiTarget = null
        saved
    }

    private fun selectFixedWifi(context: Context, incoming: Iap2SenderSession.WifiConfiguration): Iap2SenderSession.WifiConfiguration? {
        val fixed = loadFixedWifi(context)
        if (fixed != null && !sameWifi(fixed.wifi, incoming) && incoming.ssid.isNotBlank() && incoming.passphrase.isNotBlank()) {
            appendLog("WIFI-MEMORY: 本轮车机提供的凭据与已验证记录不同，仍使用保存值；若无法入网，请断开后清除该车机的热点记忆并重新连接")
        }
        return fixed?.wifi ?: incoming
    }

    private fun selectFixedEndpoint(context: Context, incoming: Iap2SenderSession.CarPlayEndpoint): Iap2SenderSession.CarPlayEndpoint? {
        val config = selectFixedWifi(context, Iap2SenderSession.WifiConfiguration(
            incoming.ssid, incoming.passphrase, incoming.channel, incoming.securityType)) ?: return null
        return if (incoming.ssid == config.ssid && incoming.passphrase == config.passphrase && incoming.securityType == config.securityType) incoming
        else incoming.copy(ssid = config.ssid, passphrase = config.passphrase, channel = config.channel, securityType = config.securityType)
    }

    fun wifiMemoryStatus(context: Context): Int {
        val target = TargetDevicePrefs.get(context)?.address ?: return 0
        if (unreadableWifiTarget?.equals(target, true) == true) return -1
        return if (context.getSharedPreferences(io.github.shaonialife.carptocar.net.CarWifiMemory.PREFS, Context.MODE_PRIVATE).contains(target.uppercase())) 1 else 0
    }

    private fun startRememberedWifi(context: Context, work: WorkEpoch.Ticket) {
        if (rememberedWifi != null || hasActiveTransport()) return
        val cacheWork = rememberedWifiWork.replace()
        Bg.run("wifi-memory-reuse") {
            val target = TargetDevicePrefs.get(context)?.address ?: return@run
            val saved = synchronized(wifiMemoryLock) {
                if (!work.isCurrent || !cacheWork.isCurrent || !sessionWanted || freshWifiThisStart != null) return@run
                loadFixedWifi(context)
            } ?: return@run
            if (!work.isCurrent || !cacheWork.isCurrent || !sessionWanted ||
                TargetDevicePrefs.get(context)?.address?.equals(target, true) != true) return@run
            val valid = {
                work.isCurrent && cacheWork.isCurrent && sessionWanted && !connectCancelled &&
                    freshWifiThisStart == null && !hasActiveTransport() &&
                    TargetDevicePrefs.get(context)?.address?.equals(target, true) == true
            }
            val connector = wifiConnector ?: return@run
            appendLog("WIFI-MEMORY: reuse only; waiting for existing target network or fresh hotspot credentials")
            if (!io.github.shaonialife.carptocar.net.VehicleNetworkPolicy.awaitReuse(
                valid = valid,
                associated = { connector.isAssociatedTo(saved.wifi.ssid) },
                invited = { pendingCtrlInvite.currentGeneration()?.let(pendingCtrlInvite::recentAge) != null },
                adopt = {
                    // Never enter the shared join gate or fall back to requestNetwork on a cache miss.
                    connector.adoptIfAlreadyConnected(saved.wifi.ssid, WIFI_REUSE_BIND_WAIT_MS) { !valid() } != null
                },
                now = { android.os.SystemClock.elapsedRealtime() }, sleep = { Thread.sleep(it) },
            ) || !valid()) return@run
            val endpoint = cachedEndpoint(saved.wifi)
            synchronized(wifiMemoryLock) {
                cacheWork.runIfCurrent {
                    if (!valid() || sessionStarting.get() || connector.usableNetwork() == null) return@runIfCurrent
                    appendLog("WIFI-MEMORY: reused existing target network")
                    lastCarWifi = saved.wifi
                    ssidSink?.invoke(saved.wifi.ssid)
                    publishBoundWifi(saved.wifi, connector)
                    // 只是候选。匹配本轮邀请并受理后，才允许普通重试复用。
                    rememberedEndpoint = endpoint
                    endpointBrowser?.start()
                }
            }
            val generation = pendingCtrlInvite.currentGeneration()
            if (rememberedEndpoint === endpoint && generation != null && pendingCtrlInvite.peekAge(generation) != null && pendingCtrlInvite.recentAge(generation) != null)
                onCarPlayEndpoint(endpoint, "记忆凭据接续本轮邀请", cacheWork)
            // Otherwise wait for a new ctrl invite; possession of a password is not an open AirPlay window.
        }
    }


    /**
     * 本轮会话中 wlan0 是否丢过（被动断开或我们自己的 release）。
     *
     * 存在的理由：网络一断，走它的 socket 已经随网络销毁，**本轮会话不会自愈**。
     * 重绑只能把网络拉回来（让 CarLife 引擎与下一轮建链能用），不能救当前这一轮；
     * 建链层据此把日志写清楚，而不是让用户对着「已连接」却黑屏的界面猜。
     */
    @Volatile
    var wifiLinkLost: Boolean = false
        private set

    // 只在 connectionWork 的当前轮次内读写。连续掉网保留一次延后重绑的机会。
    private var lastWifiRebindAt = 0L

    /** wlan0 状态心跳：断链后靠它回答「那一刻 WiFi 到底动没动」。 */
    private var wifiWatchdog: WifiLinkWatchdog? = null

    /** 挂屏 UI 钩子：SSID 变化时通知当前 Activity 回填输入框（可空）。 */
    @Volatile
    var ssidSink: ((String) -> Unit)? = null

    /** 挂屏 UI 钩子：重要连接提示（WiFi 未开启/热点加入限制等）弹给用户看。 */
    @Volatile
    var uiHintSink: ((String) -> Unit)? = null

    internal enum class WifiChoice { USE_CURRENT, SETTINGS }
    internal data class WifiPrompt(
        val expected: String?,
        val candidate: String?,
        val decision: io.github.shaonialife.carptocar.util.GuardedDecision<WifiChoice>,
    )
    @Volatile internal var wifiPromptSink: ((WifiPrompt) -> Unit)? = null

    /** 首次连接需要协助时，同一个问题只在前台询问一次。后台恢复不打扰用户。 */
    private fun askInitialWifi(
        expected: String? = null,
        candidate: String? = null,
        current: () -> Boolean,
    ): WifiChoice? {
        val sink = wifiPromptSink ?: return null
        val context = appContext ?: return null
        val target = TargetDevicePrefs.get(context)?.address ?: return null
        val prompts = initialWifiPrompts
        val decision = io.github.shaonialife.carptocar.util.GuardedDecision<WifiChoice> {
            prompts === initialWifiPrompts && sessionWanted && !connectCancelled && !projectionEstablished &&
                !hasActiveTransport() && current() && TargetDevicePrefs.get(context)?.address.equals(target, true)
        }
        val key = if (expected != null) "join:$expected" else "confirm:${candidate.orEmpty()}"
        if (!decision.pending || !prompts.add(key)) return null
        sink(WifiPrompt(expected, candidate, decision))
        return decision.await(90_000)
    }

    private fun ensureSessionObjects(context: Context) {
        if (bluetoothServer != null) return
        synchronized(this) {
            if (bluetoothServer != null) return
            wifiConnector =
                WifiCarPlayConnector(context) { line -> appendLog(line) }.also { connector ->
                    connector.onNetworkLost = { _, valid -> onCarWifiLost(valid) }
                    connector.onAssociation = { ssid, restored ->
                        if (projectionEstablished && ssid == lastGoodEndpoint?.ssid) connectionWork.capture().runIfCurrent {
                            if (!sessionWanted || connectCancelled || ssid != lastGoodEndpoint?.ssid) return@runIfCurrent
                            if (restored != null && connector.currentNetwork == restored) {
                                boundCarSsid = ssid
                                wifiLinkLost = false
                            }
                            if (!hasActiveTransport() && !sessionStarting.get()) scheduleConnectRetry("车机热点已恢复")
                        }
                    }
                }
            wifiWatchdog =
                WifiLinkWatchdog(
                    context = context,
                    log = { line -> appendLog(line) },
                    carNetwork = { wifiConnector?.currentNetwork },
                    boundSsid = { boundCarSsid },
                )
            // 目标车机动态读取：选择后下一轮连接尝试/下一次连入即生效，无需重启链路
            val targetProvider: () -> TargetDevicePrefs.Target? = {
                appContext?.let { TargetDevicePrefs.get(it) }
            }
            // 0x5001 NowPlayingUpdate 数据源（蓝牙链路）：优先系统媒体会话（第三方播放器），
            // 兜底 CarLife 内置播放器 0x10035。部分接收端（WinPlay/DiPlay 测试台）在蓝牙
            // bring-up 后即发 0x5000 订阅，歌名必须在这条蓝牙链路上应答；读不到（null）时
            // 静默不回应。
            val nowPlayingProvider: () -> CarPlayNowPlaying? = { buildNowPlaying() }
            bluetoothServer =
                Iap2BluetoothServer(
                    context,
                    log = { line -> appendLog(line) },
                    callbackFactory = { captureBtCallbacks("车机回连") },
                    targetProvider = targetProvider,
                    nowPlayingProvider = nowPlayingProvider,
                    onRunningChanged = ::notifyConnectionStatusChanged,
                )
            bluetoothClient =
                Iap2BluetoothClient(
                    context,
                    log = { line -> appendLog(line) },
                    callbackFactory = { captureBtCallbacks("主动连车机") },
                    mayDial = { sessionWanted && !connectCancelled && mayRetry(lastCarWifi?.ssid) },
                    targetProvider = targetProvider,
                    nowPlayingProvider = nowPlayingProvider,
                    onRunningChanged = ::notifyConnectionStatusChanged,
                )
            ctrlAdvertiser =
                CarPlayCtrlAdvertiser(context) { line -> appendLog(line) }.also { advertiser ->
                    // 空闲态收到邀请 = 车机正在等我们连（会话失败后唯一的恢复入口）。
                    // 回调本身只入队，真正的建链在后台线程做——它会占用应答窗口。
                    advertiser.onInvite = { receiverId -> onCtrlInvite(receiverId) }
                    advertiser.onNetworkInvite = { receiverId, local ->
                        val target = TargetDevicePrefs.get(context)?.address
                        if (sessionWanted && !compatSuppressed && target != null && (target.equals(BtSessionGate.activePeerAddress, true) || rememberedWifi?.target?.equals(target, true) == true)) {
                            wifiConnector?.recordReceiverInvite(target, receiverId, local)
                        }
                    }
                }
            endpointBrowser =
                CarPlayServiceBrowser(
                    context,
                    log = { line -> appendLog(line) },
                    onEndpointLost = {
                        pendingCtrlInvite.currentGeneration()?.let { pendingCtrlInvite.invalidate(it) }
                        appendLog("CONNECT-DIAG: receiver service lost; cached endpoint and pending invitation invalidated; live stream unchanged")
                    },
                    accept = { info ->
                        // 手机双归属（连车机热点 + 自己开热点共享给电脑）时 mDNS 会跨网
                        // 发现电脑的 AirPlay 接收器（macOS 自带）——2026-10-11 实测把
                        // MacBook 当成车机连了 120s。非本网段一律不算车机。
                        // 地址判定统一走 EndpointHosts：IPv4 按 /24 前缀，链路本地 IPv6
                        // 天然只在本链路，全局 IPv6 按 /64 比对。旧实现只认 IPv4，会把
                        // 只广播 fe80:: 的奥迪 4xxx 直接丢掉（2026-10-19）。
                        val ip = info.host?.hostAddress ?: return@CarPlayServiceBrowser false
                        EndpointHosts.isSameNetwork(
                            ip,
                            wifiConnector?.localIpv4Address(),
                            wifiConnector?.localIpv6Addresses().orEmpty(),
                        )
                    },
                )
        }
    }

    /** 状态行文本（Activity 渲染 statusText 用）。 */
    fun statusLine(): String =
        "wifi=${wifiConnector?.currentNetwork != null} " +
            "bt=${bluetoothServer?.isRunning == true} ctrl=${(ctrlAdvertiser?.port ?: -1) > 0}"

    /** 会话是否活跃（推出流进程或 BT 任一在跑）。 */
    fun isSessionRunning(): Boolean =
        videoSender?.isRunning == true ||
            // 「兼容模式」下监听常开：只是挂着等服务 ≠ 有会话。算进去会让自动连接
            // 被自己挡掉、通知栏写成「蓝牙已连上车机」、靠近触发也判成已在跑。
            (bluetoothServer?.isRunning == true && !idleListening) ||
            bluetoothClient?.isRunning == true

    /** 只表示本地视频发送器正在运行。 */
    fun isStreaming(): Boolean = videoSender?.isRunning == true

    internal fun connectionText(streaming: Boolean, connecting: Boolean) =
        ConnectionText.resolve(streaming, CarLifeHijack.hasDeliveredVideo, connecting, phaseHint, CarLifeHijack.recoveryHint)

    /** 仅供应用顶部连接状态卡片显示推流时长。 */
    internal fun connectionCardSubtitle(): String {
        val elapsedMs = videoSender?.runningDurationMs ?: return "00:00"
        val seconds = elapsedMs.coerceAtLeast(0L) / 1_000
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
    }

    private val connectionTimeline = io.github.shaonialife.carptocar.util.ConnectionTimeline(
        { android.os.SystemClock.uptimeMillis() }, ::appendLog,
    )

    @Volatile private var approachHome: ApproachHome? = null

    private fun showApproachHome(home: ApproachHome, current: () -> Boolean) {
        val context = appContext ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (approachHome !== home || !current() || !sessionWanted || connectCancelled) return@post
            val presence = CarLifeLauncher.presence(context)
            val enabled = CarApproachPrefs.enabled(context) && !CarApproachPrefs.suppressed(context)
            if (!home.claim(enabled, AppUiPresence.resumeSequence, presence.visible, presence.unlocked)) {
                appendLog("APPROACH: 首帧后跳过首页，保留通知 $presence")
                return@post
            }
            try {
                context.startActivity(android.content.Intent(context, MainActivity::class.java).apply {
                    action = CarPlayService.ACTION_VIEW_CARLIFE
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
                appendLog("APPROACH: 首帧后已请求显示首页，等待 onResume")
            } catch (error: RuntimeException) {
                appendLog("APPROACH: 首页启动受限 ${error.javaClass.simpleName}，保留通知")
            }
        }
    }

    /**
     * 界面、桌面组件或靠近连接完成前置检查后，启动前台服务及双向蓝牙。
     * 自动恢复期间也属于同一轮，重复启动不能作废在途工作或重置等待时间。
     */
    fun startConnection(context: Context, foregroundServiceRunning: Boolean = false, approachResume: Long? = null) {
        if (sessionWanted) return
        if (TargetDevicePrefs.get(context) == null) {
            appendLog("TARGET: 未选择目标车机，跳过启动连接")
            return
        }
        connectionTimeline.begin()
        connectionWork.begin()
        approachHome = approachResume?.let(::ApproachHome)
        wifiConnector?.clearReceiverEvidence()
        appendLog("CONNECT-DIAG: start requested running=${isSessionRunning()} phase=$phaseHint; default media=48k PCM")
        pendingCtrlInvite.begin()
        connectCancelled = false
        // 新一轮 = 新的一致性审计：清空上一轮的问题清单，并把输出口接到本控制器的
        // appendLog（logcat + 文件 + 界面三路都走它，用户导出日志即带走整份清单）。
        ProtocolAudit.reset()
        ProtocolAudit.sink = ::appendLog
        // 车机声明快照同样按轮清空：上一台车的「可收清单」绝不能拿来裁这一台
        // （清单是 MIB3 突发两条专用消息的裁剪判据，串轮次会误裁）。
        AccessoryDeclaration.reset()
        auditSummarizedCount = -1
        // RTSP 全量报文落盘（files/rtsp-YYYYMMDD.log）
        io.github.shaonialife.carptocar.util.RtspDump.init(context.filesDir)
        // 用户明确要连：解冻恢复的前提之一（断开后再解冻不该自己爬起来）
        wifiConnector?.startIdentityObservation()
        val firstStart = !hasActiveTransport() && !sessionStarting.get()
        if (firstStart) BtOutbound.invalidatePendingOperations()
        sessionWanted = true
        CarIdleGuard.begin(context)
        if (firstStart) {
            initialWifiPrompts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            projectionEstablished = false
            lastCarWifi = null
            freshWifiThisStart = null
            lastGoodEndpoint = null
            unreadableWifiTarget = null
            lastWifiRebindAt = 0L
        }
        // 用户主动开链 = 解除「别再挂机」的抑制；这一轮由连接流程自己拉监听，
        // 不算挂机态（否则 isSessionRunning 会漏判）
        compatSuppressed = false
        idleListening = false
        // 新一次点击作废排队并重开预算。
        connectRetry.reset()
        // 新一轮 = 新的链路状态：上一轮丢过的 wlan0 不影响这一轮的判定
        wifiLinkLost = false
        wifiWatchdog?.start()
        // 报文录制分界：一次点击 = 一段独立对话，事后按这行切分
        SessionTrace.sessionStart("用户点击启动连接")
        // 新一次用户点击 = 新的 5 分钟等待预算（断链重连不再重置，见 pendingWaitBudgetStartedAt）
        pendingWaitBudgetStartedAt = 0L
        pendingWaitGaveUp = false
        phaseHint = "正在连接车机"
        if (!foregroundServiceRunning) CarPlayService.start(context)
        // 能力发布先于连接（catplay 的做法：CarPlayCtrlServer 在会话一开始就常驻广播
        // `_carplay-ctrl._tcp`，之后每 1s force_announce，收到车机邀请才建 AirPlay）。
        // 我们此前要等 0x5703 才注册，导致「车机发现手机」这一步总落在热点绑定之后，
        // 每轮多花 1~3 秒；现在启动连接即发布，换网时 ensureForNetwork 会自动重注册。
        ctrlAdvertiser?.resetInviteCount()
        // 后台发布：start() 首次要读真实蓝牙 MAC（可能走 shell），不能在主线程做
        val publishWork = connectionWork.capture()
        Bg.run("ctrl-publish") { publishWork.runIfCurrent { ctrlAdvertiser?.start() } }
        // 真车路径：手机主动连车机（SDP …caff 配件服务）
        // 测试台路径：监听手机侧 iPhone UUID，等 DiPlay/xcertplay 回连
        bluetoothClient?.start()
        bluetoothServer?.start()
        if (firstStart) startRememberedWifi(context, connectionWork.capture())
    }

    /** 「断开连接」（可在任意 Activity 实例上调用——操作的是真管线对象）。 */
    fun disconnect(context: Context, manual: Boolean = true) {
        CarIdleGuard.cancel(context)
        BtOutbound.invalidatePendingOperations()
        connectionWork.end()
        approachHome = null
        rememberedWifiWork.end()
        rememberedWifi = null
        rememberedEndpoint = null
        rememberedSetup = null
        setupWork.end()
        wifiJoinGate.reset()
        appendLog("CONNECT-DIAG: final-disconnect requested phase=$phaseHint; will stop CarLife and retire network resources")
        // 用户终态：解冻恢复不得再自动把会话拉起来
        sessionWanted = false
        wifiConnector?.clearReceiverEvidence()
        // All terminal callers must cancel in-flight WiFi work, not only the UI cancel button.
        connectCancelled = true
        pendingCtrlInvite.end()
        connectionTimeline.end()
        // 兼容模式的常开监听也一并停在这里；记下「用户叫停过」，
        // 否则看门狗 30 秒后又把监听挂回来（用户会以为断开没生效）
        compatSuppressed = true
        idleListening = false
        // 仅用户停止启动出站保护期，正常蓝牙交接及异常恢复不触发。
        if (manual) BtSessionGate.noteManualStop()
        // 用户终态同样作废排队中的自动重试。
        connectRetry.reset()
        SessionTrace.sessionEnd(if (manual) "用户手动断开" else "启动或离车等待超时")
        pendingEndpointUpdate = null
        retireSession()
        phaseHint = null
        CarPlayService
            .stop(context)
        bluetoothServer?.stop()
        bluetoothClient?.stop()
        BtSessionGate.activePeerAddress = null
        ctrlAdvertiser?.stop()
        endpointBrowser?.stop()
        wifiConnector?.release()
        wifiConnector?.stopIdentityObservation()
        wifiWatchdog?.stop()
        boundCarSsid = null
        clearSessionStarting()
        appendLog("已断开并停止保活服务（常亮已恢复）")
    }

    /** 上次打出审计汇总时的条目数（-1 = 本轮还没打过；用于「只在有新问题时补一行」）。 */
    private var auditSummarizedCount = 0

    /**
     * 把「本轮发现的协议不一致」汇总成一行。
     *
     * 实时逐条输出由 [ProtocolAudit.sink] 负责（每条问题当场进日志），这里只补**汇总**——
     * 用户反馈「连不上」时最想一眼看到的是「这一轮到底有几处不对、都是哪几类」，
     * 而不是在几百行日志里翻 `PROTO!`。按条目数去重，因此 [retireSession] 在每轮配对
     * 起步时也会被调用也不会刷屏（那时条目数没变）。
     */
    private fun flushProtocolAudit(reason: String) {
        val total = ProtocolAudit.snapshot().size
        if (total == auditSummarizedCount) return
        auditSummarizedCount = total
        if (total == 0) {
            appendLog(ProtocolAudit.summary())
        } else {
            appendLog("PROTO 审计（$reason）：${ProtocolAudit.summary()}")
        }
    }

    /** 会话结束/新周期开始前彻底退役上一代会话（旧管线泄漏会累积编码器/虚拟显示器，最终 dequeueBuffer -19）。 */
    fun retireSession() {
        CarLifeHijack.stop()
        retireAudioOwner()
        appendLog("CONNECT-DIAG: retire temporary media pipelines; clientPresent=${currentClient != null} videoPresent=${videoSender != null} audioPresent=${audioSender != null}")
        videoSender?.stop()
        videoSender = null
        // 暗幕/常亮随会话收掉（本方法在每轮配对起步也会执行，新一轮推流起来后会重新置位）
        ScreenDimmer.setSessionActive(false)
        currentHiddenSource?.release()
        currentHiddenSource = null
        TouchRouter
            .reset()
        currentClient?.cancelled = true
        currentClient?.dispose()
        currentClient = null
        // 注意：这里绝不能 detach BT 控制会话。本方法在每轮配对起步时也会执行，
        // 而 DiPlay 在 WiFi 隧道就绪前看到 RFCOMM 断开即判 bring-up failed、
        // closeWirelessStack 拆掉整轮无线栈（Bonjour/热点/AirPlay 服务），把已建立
        // 甚至正在推流的 AirPlay 会话一起拆掉——「连上约 3 秒即断」循环的根因
        // （2026-10-16 实测）。BT 退役只在用户终态做，见 disconnect()。
        // 解除会话静默：出站探测恢复（下次会话建立时会再次置位）
        BtSessionGate.sessionActive = false
        // 「强制应用横屏」覆盖随会话结束统一复原（应用回到手机侧正常竖屏形态）。
        // 异步：每应用两次 am compat shell 往返，6 个应用实测 ~1.6s；此前同步跑在
        // 配对前，等于每次连接白等 1.6s（2026-10-18 实测）。执行器串行保证
        // 「先复原上一会话、后写入本会话」的顺序。
        appContext?.let { ctx -> AppOrientationCompat.resetAllAsync(ctx, ::appendLog) }
        // 协议一致性汇总：放在最后一行，拆链原因与问题清单一前一后，反馈日志时最上面、
        // 最下面各有一条结论，不用翻中间过程。
        flushProtocolAudit("会话退役")
    }

    /**
     * 0x5703 到达（拿到车机热点凭据）立即执行——真车 0x4301 的前置条件：
     * 车机在 WiFi 网络上发现手机的 `_carplay-ctrl._tcp`（TXT id=真实蓝牙 MAC）后
     * 主动发 `GET /ctrl-int/1/connect` 邀请，邀请被接受才发 0x4301。
     * 因此这里必须：绑车机 WiFi → 广播 ctrl；晚于 0x4300 则双方互等死锁（Audi 实测）。
     */
    fun onWifiCredentials(incoming: Iap2SenderSession.WifiConfiguration) =
        onWifiCredentials(incoming, connectionWork.capture(), { true })

    private fun onWifiCredentials(incoming: Iap2SenderSession.WifiConfiguration, work: WorkEpoch.Ticket, sourceCurrent: () -> Boolean) {
        if (!work.isCurrent || !sourceCurrent() || compatSuppressed) {
            appendLog("CONNECT-DIAG: ignored late WiFi credentials after terminal disconnect")
            return
        }
        val context = appContext ?: return
        val wifi = selectFixedWifi(context, incoming) ?: return
        var join = false
        work.runIfCurrent {
            if (!sourceCurrent() || compatSuppressed) return@runIfCurrent
            freshWifiThisStart = wifi
            // 会话推流中收到的 0x5703 是冗余凭据（DiPlay 控制器周期重连会重发一轮
            // Phase 1，2026-10-15 实测「连上后自动断开」循环的推手之一）：此时再走绑定
            // 流程会 release+重绑进程网络（扰动正在推流的 socket）、force 重注册 ctrl
            // mDNS（DiPlay 视为手机重新上线、再拉一轮 RFCOMM）。只刷新密码缓存。
            if (hasActiveTransport()) {
                lastCarWifi = wifi
                appendLog("0x5703 冗余凭据（会话推流中）——保持现有 WiFi 绑定与 ctrl 广播不变")
                return@runIfCurrent
            }
            ssidSink?.invoke(wifi.ssid)
            // 完整凭据留给「网络被动断开后自动重绑」用（见 onCarWifiLost）
            lastCarWifi = wifi
            phaseHint = "准备连接车机热点"
            appendLog(">>> 拿到车机热点凭据（0x5703）——立即绑定 WiFi + 广播 _carplay-ctrl")
            // ctrl 广播已在 startConnection 时发布（catplay：连接前保持发布能力在线）。
            // 这里登记 SSID 并让注册对齐一次（手机若已手动连在车机热点上、自动加入不可用
            // 时这是唯一一次重注册机会）；加入热点后 bindCarWifiAndRegister 还会 force
            // 重注册，把组播落到车机所在网络（真车实测必需）。
            ctrlAdvertiser?.ensureForNetwork(wifi.ssid)
            appendLog("CTRL: 广播已在启动连接时发布，此处对齐到热点 ${wifi.ssid}")
            // 绑定与切换统一走自动加入流程：bindCurrentWifi 是「任意 WiFi 即成功」的盲绑，
            // 手机连着公司 WiFi 时会误判已在车机热点（ctrl 广播落在错误网络 → 双方互等死锁），
            // 必须先核对真实 SSID 再决定绑定或切换
            join = true
        }
        if (join) autoJoinCarWifi(wifi, work)
    }

    /** 先使旧端点工作失效，再重绑，避免视频/控制故障与网络丢失各自重建。 */
    private fun onCarWifiLost(valid: () -> Boolean) {
        val work = connectionWork.capture()
        if (!work.isCurrent || !valid()) return
        var recovery: WorkEpoch.Ticket? = null
        work.runIfCurrent {
            if (sessionWanted && !connectCancelled && valid()) {
                boundCarSsid = null
                if (projectionEstablished) pendingCtrlInvite.currentGeneration()?.let(pendingCtrlInvite::invalidate)
                // NetworkCallback 只报告网络归属变化，仍在传输时让 socket 自身报告失败。
                if (hasActiveTransport()) return@runIfCurrent
                wifiLinkLost = true
                connectRetry.cancelPending()
                recovery = setupWork.replace()
                clearSessionStarting()
                phaseHint = ConnectionText.WIFI_LOST
            }
        }
        val ticket = recovery ?: return
        appendLog("WIFI: 车机热点已断开，撤回旧连接任务")
        Bg.run("wifi-rebind") {
            var delay: Long? = null
            val target = lastCarWifi
            work.runIfCurrent {
                ticket.runIfCurrent {
                    if (sessionWanted && !connectCancelled && !hasActiveTransport()) {
                        retireSession()
                        delay = rebindDelayMillis(lastWifiRebindAt, android.os.SystemClock.elapsedRealtime(), WIFI_REBIND_MIN_INTERVAL_MS)
                    }
                }
            }
            val remaining = delay ?: return@run
            if (target == null) {
                uiHintSink?.invoke("${ConnectionText.WIFI_LOST}，请重连")
                return@run
            }
            if (remaining > 0) sleepQuietly(remaining)
            work.runIfCurrent {
                // valid 可能属于已撤销的建链。丢网事件受理后由新票据负责。
                if (!ticket.isCurrent || !sessionWanted || connectCancelled ||
                    hasActiveTransport() || sessionStarting.get()) return@runIfCurrent
                if (carWifiReady(target.ssid)) {
                    // A parallel credentials callback may already have restored the network.
                    scheduleConnectRetry("车机网络已恢复，接续原会话重试")
                } else if (wifiLinkLost && mayRetry(target.ssid)) {
                    lastWifiRebindAt = android.os.SystemClock.elapsedRealtime()
                    uiHintSink?.invoke("正在重连车机热点")
                    autoJoinCarWifi(target, work, recoverSession = true)
                } else if (wifiLinkLost) {
                    showRetryStopped(work) { ticket.isCurrent && wifiLinkLost }
                }
            }
        }
    }

    /** 先复用已验证的车机网络，再由系统处理应用专属网络授权。 */
    private fun autoJoinCarWifi(wifi: Iap2SenderSession.WifiConfiguration, work: WorkEpoch.Ticket = connectionWork.capture(), recoverSession: Boolean = false) {
        val cancelled = { connectCancelled || !work.isCurrent }
        if (cancelled()) return
        Bg.run("wifi-auto-join") {
            if (cancelled()) return@run
            if (recoverSession && !mayRetry(wifi.ssid)) {
                showRetryStopped(work) { wifiLinkLost && lastCarWifi === wifi }
                return@run
            }
            when (joinCarWifiSpecifier(wifi, work = work)) {
                is WifiCarPlayConnector.JoinResult.Joined -> Unit
                WifiCarPlayConnector.JoinResult.Unsupported -> {
                    if (!sessionStarting.get() && offerManualWifi(wifi, work, false)) {
                        waitForManualWifiThenContinue(wifi, work, fromSetup = false) {}
                    }
                }
                WifiCarPlayConnector.JoinResult.Unavailable -> retryJoinCarWifiOnce(wifi, work, false)
            }
            if (recoverSession) work.runIfCurrent {
                if (!cancelled() && sessionWanted && carWifiReady(wifi.ssid) && !hasActiveTransport()) {
                    scheduleConnectRetry("车机网络已重绑，重建失效会话")
                }
            }
        }
    }

    /** 复用目标网络 → 系统专属网络请求（含宽限）→ 已授权建议网络兜底；不删除用户保存的热点。 */
    private fun joinCarWifiSpecifier(
        wifi: Iap2SenderSession.WifiConfiguration,
        force: Boolean = false,
        retryNumber: Int = 0,
        work: WorkEpoch.Ticket = connectionWork.capture(),
    ): WifiCarPlayConnector.JoinResult {
        val cancelled = { connectCancelled || !work.isCurrent }
        if (cancelled() || hasActiveTransport()) return WifiCarPlayConnector.JoinResult.Unavailable
        val connector = wifiConnector ?: return WifiCarPlayConnector.JoinResult.Unavailable
        phaseHint = if (retryNumber > 0) "重试 $retryNumber · 连接车机热点" else "正在连接车机热点"
        val result = joinCarWifiOnce(connector, wifi, force, work)
        if (cancelled() || compatSuppressed) {
            appendLog("CONNECT-DIAG: retired WiFi join completion after cancellation")
            return WifiCarPlayConnector.JoinResult.Unavailable
        }
        if (result is WifiCarPlayConnector.JoinResult.Joined) {
            work.runIfCurrent { publishBoundWifi(wifi, connector) }
        } else {
            // 取消态也必须留痕：旧实现用 `if (!cancelled())` 把失败日志挡掉，
            // 于是「车机 27s 超时掐断 BT → 本轮加入被静默取消」在日志里完全消失，
            // 现场只剩「发起加入」一行、后面什么都没有，根本无从判断卡在哪一步。
            appendLog(
                "WIFI: 应用专属网络加入未成功（${result.javaClass.simpleName}）" +
                    if (cancelled()) "——本轮已被取消（车机链路已断开），下一轮重来" else "",
            )
        }
        return result
    }

    private fun publishBoundWifi(wifi: Iap2SenderSession.WifiConfiguration, connector: WifiCarPlayConnector) {
        boundCarSsid = wifi.ssid
        if (wifiLinkLost) {
            wifiLinkLost = false
            appendLog("WIFI: 车机热点已重新绑定——网络恢复，本轮会话需重建后才生效")
        }
        phaseHint = ConnectionText.WAIT_RESPONSE
        // bindProcessToNetwork 完成后再注册，车机才能看到 ctrl 广播。
        ctrlAdvertiser?.ensureForNetwork(wifi.ssid, force = true, network = connector.currentNetwork)
        appendLog(">>> WiFi 已就位（车机热点），ctrl 广播已重新注册，等待车机响应")
    }

    /**
     * 真正发起一次入网请求——**同一 SSID 全程只允许一次在跑**。
     *
     * 为什么必须互斥：`WifiCarPlayConnector.joinCarPlayNetwork` 第一行是 `release()`
     * （注销回调 + 解绑进程网络）。两个线程同时要同一个 SSID 时，后来的那次会把
     * 先发的那次**就地注销**：先发的永远等不到 onAvailable（白等 15s 超时），
     * `onNetworkLost` 也随回调一起消失（于是自动重绑整条链路失效）。
     * 2026-11-02 日志里「06.581 / 06.586 两行加入 + 28 秒才连上 + 断网时没有任何
     * 断开日志」就是它，三处症状是同一个 bug。
     *
     * @param force 本轮有限重试可以跳过失败去重窗口，仍须等待在途请求。
     */
    private fun joinCarWifiOnce(
        connector: WifiCarPlayConnector,
        wifi: Iap2SenderSession.WifiConfiguration,
        force: Boolean,
        work: WorkEpoch.Ticket,
    ): WifiCarPlayConnector.JoinResult {
        val cancelled = { connectCancelled || !work.isCurrent }
        if (cancelled()) return WifiCarPlayConnector.JoinResult.Unavailable
        val wired = connector.currentNetwork
        val usable = connector.usableNetwork()
        if (boundCarSsid == wifi.ssid && usable != null) {
            appendLog("WIFI: 应用专属网络已在位——跳过重复加入")
            return WifiCarPlayConnector.JoinResult.Joined(usable)
        }
        if (wired != null && usable == null) {
            appendLog("WIFI: 缓存的网络已失效或不再绑定——由新请求替换并重新加入")
        }
        var ownedDecision: WifiJoinGate.Decision? = null
        work.runIfCurrent {
            if (!cancelled()) {
                ownedDecision = wifiJoinGate.decide(wifi.ssid, android.os.SystemClock.uptimeMillis(), force)
            }
        }
        return when (val decision = ownedDecision ?: return WifiCarPlayConnector.JoinResult.Unavailable) {
            is WifiJoinGate.Decision.Skip -> {
                appendLog(
                    "WIFI: \"${wifi.ssid}\" ${decision.sinceMillis / 1_000}s 前刚加入失败——" +
                        "${WIFI_JOIN_DEDUPE_MS / 1_000}s 去重窗口内不重复请求" +
                        "（再发一次会把可能在跑的那次 release 掉）",
                )
                WifiCarPlayConnector.JoinResult.Unavailable
            }

            is WifiJoinGate.Decision.Wait -> {
                appendLog(
                    "WIFI: \"${wifi.ssid}\" 已有一次入网请求在跑——等它的结果，" +
                        "不重复请求（再发一次会把在跑的那次 release 掉）",
                )
                val ok = connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.WIFI_SHARED_WAIT) { decision.ticket.await(WIFI_JOIN_SHARED_WAIT_MS) }
                val network = connector.usableNetwork()
                if (!cancelled() && ok == true && network != null) {
                    appendLog("WIFI: 等到的结果是「已加入」——直接复用那条网络（$network）")
                    WifiCarPlayConnector.JoinResult.Joined(network)
                } else {
                    WifiCarPlayConnector.JoinResult.Unavailable
                }
            }

            is WifiJoinGate.Decision.Run -> {
                // **先试复用**：断线重连时手机绝大多数时候还在车机热点上（系统那张关联表
                // 没丢，或上一轮的专属网络还没被拆）。再发一次 specifier 就要弹一次系统
                // 确认框，而车上没人点屏——等到超时整轮就失败了，现场表现正是「卡在加入热点」。
                // 复用只是 bindProcessToNetwork，不发请求、不弹框。
                val adopted =
                    connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.WIFI_REUSE) { connector.adoptIfAlreadyConnected(wifi.ssid, WIFI_REUSE_BIND_WAIT_MS) { cancelled() } }
                val result =
                    if (adopted != null) {
                        WifiCarPlayConnector.JoinResult.Joined(adopted)
                    } else if (cancelled() || !mayRetry(wifi.ssid)) {
                        WifiCarPlayConnector.JoinResult.Unavailable
                    } else {
                        appendLog(
                            ">>> 以应用专属网络加入 \"${wifi.ssid}\"（不保存为系统 WiFi，其它应用继续走 4G/5G）",
                        )
                        try {
                            connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.WIFI_SPECIFIER) {
                                connector.joinCarPlayNetwork(
                                    ssid = wifi.ssid,
                                    passphrase = wifi.passphrase,
                                    securityType = wifi.securityType,
                                    timeoutMillis = SPECIFIER_JOIN_TIMEOUT_MS,
                                    graceMillis = SPECIFIER_JOIN_GRACE_MS,
                                    isCancelled = { cancelled() },
                                    onWifiDisabled = { if (!cancelled()) phaseHint = appContext?.getString(R.string.widget_wifi_hint) },
                                )
                            }
                        } catch (error: Exception) {
                            appendLog("WIFI: 入网请求异常 - ${error.message ?: error.javaClass.simpleName}")
                            WifiCarPlayConnector.JoinResult.Unavailable
                        }
                    }
                val joined = if (result == WifiCarPlayConnector.JoinResult.Unavailable && !cancelled() && mayRetry(wifi.ssid)) {
                    val network = connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.WIFI_SUGGESTION) { connector.bindCurrentWifiBlocking(SUGGESTION_JOIN_WAIT_MS, wifi.ssid) { cancelled() } }
                    if (network != null) WifiCarPlayConnector.JoinResult.Joined(network) else result
                } else result
                wifiJoinGate.finish(
                    decision.ticket,
                    joined is WifiCarPlayConnector.JoinResult.Joined,
                    android.os.SystemClock.uptimeMillis(),
                )
                joined
            }
        }
    }

    /** 本轮额外自动重试一次；沿用原工作凭证及入网门禁，不恢复已取消/退役的连接。 */
    private fun retryJoinCarWifiOnce(
        wifi: Iap2SenderSession.WifiConfiguration,
        work: WorkEpoch.Ticket,
        fromSetup: Boolean,
    ): WifiCarPlayConnector.JoinResult {
        fun retryAllowed(): Boolean {
            if (connectCancelled || !work.isCurrent) return false
            if (mayRetry(wifi.ssid)) return true
            work.runIfCurrent {
                if (sessionWanted && !connectCancelled && sessionStarting.get() == fromSetup &&
                    lastCarWifi === wifi && !hasActiveTransport()) phaseHint = ConnectionText.WAIT_CAR
            }
            return false
        }
        if (!retryAllowed()) return WifiCarPlayConnector.JoinResult.Unavailable
        if (hasActiveTransport()) return wifiConnector?.usableNetwork()?.takeIf { boundCarSsid == wifi.ssid }?.let { WifiCarPlayConnector.JoinResult.Joined(it) }
            ?: WifiCarPlayConnector.JoinResult.Unavailable
        sleepQuietly(1_000)
        if (!retryAllowed()) return WifiCarPlayConnector.JoinResult.Unavailable
        appendLog("WIFI: 未加入车机热点，重试一次")
        val retry = joinCarWifiSpecifier(wifi, force = true, retryNumber = 1, work = work)
        if (retry == WifiCarPlayConnector.JoinResult.Unavailable && offerManualWifi(wifi, work, fromSetup)) {
            waitForManualWifiThenContinue(wifi, work, fromSetup) {}
        }
        work.runIfCurrent {
            if (!connectCancelled && !hasActiveTransport() && !carWifiReady(wifi.ssid) &&
                retry == WifiCarPlayConnector.JoinResult.Unavailable && sessionStarting.get() == fromSetup && lastCarWifi === wifi) {
                phaseHint = if (projectionEstablished) "车机热点连接失败" else ConnectionText.JOIN_WIFI
            }
        }
        return retry
    }

    private fun carWifiReady(ssid: String): Boolean =
        boundCarSsid == ssid && wifiConnector?.usableNetwork() != null

    private fun offerManualWifi(wifi: Iap2SenderSession.WifiConfiguration, work: WorkEpoch.Ticket, fromSetup: Boolean) =
        askInitialWifi(expected = wifi.ssid) {
            work.isCurrent && sessionStarting.get() == fromSetup && !carWifiReady(wifi.ssid) &&
                lastCarWifi?.let { sameWifi(it, wifi) } == true
        } == WifiChoice.SETTINGS

    /**
     * 绑定当前 WiFi（应为车机热点）并重注册 ctrl 广播；绑定超时给出指引。
     *
     * 绑定动作用 [wifiBindLock] 串行化：auto-join 线程与端点交接线程都可能触发，
     * 并发调用 bindCurrentWifi 会互相 release（解绑瞬间 mDNS 广播直接失效）。
     *
     * 等待窗口 [WIFI_BIND_WAIT_S] 必须够长：`requestNetwork(WIFI)` 的 onAvailable
     * 在「手机还没连上任何 WiFi、用户正在系统设置里手动加入热点」时，要等到真正
     * 关联+DCHP 完成才回调。旧值 5s 在奥迪实测中是致命竞态——20:02:09.352 判定
     * 「不在热点」放弃整轮会话，20:02:09.467（**116ms 后**）onAvailable 就到了并
     * 绑定成功；用户被迫多等一轮 BT 重连（+13s）。宁可可中断地多等，也不要假失败。
     *
     * @return 进程网络是否绑定成功
     */
    private fun bindCarWifiAndRegister(ssid: String, work: WorkEpoch.Ticket = connectionWork.capture()): Boolean {
        val cancelled = { connectCancelled || !work.isCurrent }
        if (cancelled()) return false
        var bound = false
        synchronized(wifiBindLock) {
            // 另一个路径已经绑定同一热点：别再走一遍 release+requestNetwork
            if (carWifiReady(ssid)) {
                bound = true
            } else {
                bound = wifiConnector?.bindCurrentWifiBlocking(WIFI_BIND_WAIT_S * 1_000L, ssid) { cancelled() } != null
            }
        }
        work.runIfCurrent {
            if (bound && !cancelled()) {
                boundCarSsid = ssid
                wifiLinkLost = false
                phaseHint = ConnectionText.WAIT_RESPONSE
                // 关键时机：bindProcessToNetwork 完成后再注册，车机才能看到 ctrl 广播
                ctrlAdvertiser?.ensureForNetwork(ssid, force = true, network = wifiConnector?.currentNetwork)
                appendLog(">>> WiFi 已绑定车机热点，ctrl 广播已重新注册，等待车机响应")
            } else if (!cancelled()) {
                phaseHint = ConnectionText.JOIN_WIFI
                appendLog(
                    ">>> 等待 ${WIFI_BIND_WAIT_S}s 仍未绑定到 \"$ssid\"——" +
                        ConnectionText.JOIN_WIFI,
                )
            }
        }
        return bound && !cancelled()
    }

    /** 只记一次「SSID 读不到」，避免 5 秒一次的轮询把日志刷满。 */
    @Volatile
    private var wifiSsidUnreadableLogged = false

    private fun currentWifiStatus(): Pair<Boolean, String?> {
        val (enabled, ssid) = frameworkWifiStatus()
        if (ssid == null && enabled && !wifiSsidUnreadableLogged) {
            wifiSsidUnreadableLogged = true
            appendLog(
                "WIFI: 暂未读取到当前热点名称，等待网络信息更新",
            )
        }
        return enabled to ssid
    }

    /**
     * 框架侧读取 WiFi 状态（无特权）。
     *
     * SSID 走 [android.net.NetworkCapabilities.transportInfo]：Android 12 起
     * `wifiManager.connectionInfo` 对应用专属网络常常报 `<unknown ssid>`，而 transportInfo
     * 在所有已连网络上都有。读不到（没权限 / 未连接）返回 null——**不猜**，猜错会把进程
     * 绑到家里的 WiFi 上（AirPlay 必然连不上，其它应用还会瞬间断网）。
     */
    private fun frameworkWifiStatus(): Pair<Boolean, String?> {
        val ctx = appContext ?: return true to null
        val wifiManager =
            runCatching { ctx.getSystemService(android.net.wifi.WifiManager::class.java) }.getOrNull()
        @Suppress("DEPRECATION")
        val enabled = runCatching { wifiManager?.isWifiEnabled == true }.getOrDefault(true)
        val connectivityManager =
            runCatching {
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            }.getOrNull() ?: return enabled to null
        val ssid =
            runCatching {
                connectivityManager.allNetworks.firstNotNullOfOrNull { network ->
                    val caps = connectivityManager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
                    if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                        return@firstNotNullOfOrNull null
                    }
                    plainSsid((caps.transportInfo as? android.net.wifi.WifiInfo)?.ssid)
                        ?: runCatching {
                            @Suppress("DEPRECATION")
                            plainSsid(wifiManager?.connectionInfo?.ssid)
                        }.getOrNull()
                }
            }.getOrNull()
        return enabled to ssid
    }

    /** 去掉系统给的双引号，把「读不到」的占位值统一成 null。 */
    private fun plainSsid(raw: String?): String? {
        val plain = raw?.removePrefix("\"")?.removeSuffix("\"") ?: return null
        return if (plain.isEmpty() || plain == UNKNOWN_SSID) null else plain
    }

    /** 没权限读 SSID 时系统给的占位值（与 WifiCarPlayConnector 里的同名常量同义）。 */
    private const val UNKNOWN_SSID = "<unknown ssid>"

    /** 仅在本轮已核对的车机热点上查找 AirPlay 服务。 */
    private fun probeAirplayOnCurrentWifi(
        ssid: String,
        attempt: Int,
        work: WorkEpoch.Ticket = connectionWork.capture(),
    ): Boolean {
        val cancelled = { connectCancelled || !work.isCurrent }
        if (cancelled()) return false
        val connector = wifiConnector ?: return false
        appendLog("PROBE #$attempt: 在 \"$ssid\" 里找车机 _airplay._tcp（最多等 ${PROBE_TIMEOUT_MS / 1000}s）")
        val bound = if (boundCarSsid == ssid) connector.usableNetwork() else null
        val network = bound ?: connector.bindCurrentWifiBlocking(4_000L, ssid) { cancelled() }
        if (network == null) {
            appendLog("PROBE #$attempt: 绑定当前 WiFi 失败——跳过本轮探测（蓝牙保活不受影响）")
            return false
        }
        // 广播跟着同一条网络走，车机才可能发出 ctrl 邀请。
        if (cancelled()) return false
        if (!work.runIfCurrent {
            ctrlAdvertiser?.ensureForNetwork(ssid, force = true, network = network)
            endpointBrowser?.resetCache()
            endpointBrowser?.start()
        }) return false
        val info = endpointBrowser?.awaitEndpoint(PROBE_TIMEOUT_MS)
        if (cancelled()) return false
        if (info == null) {
            work.runIfCurrent { endpointBrowser?.stop() }
            appendLog(
                "PROBE #$attempt: ${PROBE_TIMEOUT_MS / 1000}s 内未发现 _airplay._tcp，继续等待车机消息",
            )
            return false
        }
        appendLog(
            "PROBE #$attempt: ✓ 发现 _airplay._tcp ${info.host?.hostAddress}:${info.port}" +
                "（${info.serviceName}）——车机 AirPlay 已就绪",
        )
        return true
    }

    /** 等待晚到的 0x4301。有本轮目标热点凭据时继续发现服务，超时仅结束主动探测。 */
    private fun watchForPendingStartSession(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        connection: WorkEpoch.Ticket,
        setup: WorkEpoch.Ticket,
    ) {
        val cancelled = { connectCancelled || !connection.isCurrent || !setup.isCurrent }
        if (cancelled()) return
        // 代际：新观察者一起，前面所有观察者作废（每次断链重连都会新起一个）。
        val generation = pendingWatchGeneration.incrementAndGet()
        Bg.run("pending-start-session-watch") {
            if (pendingWaitGaveUp) {
                // 本周期的预算已耗尽，不重启主动探测（旧实现会在此无限循环）。
                return@run
            }
            // 英雄卡副标题同步：否则界面一直显示默认的「蓝牙 iAP2 握手 → …」，
            // 用户看到的是「一直在握手」，实际早已连上、在等车机下发凭据。
            phaseHint = ConnectionText.WAIT_HOTSPOT
            appendLog(
                ">>> [$source] 进入保活等待：车机声明会发 0x4301 但窗口内未到。" +
                    "蓝牙链路保持，主动探测最多 ${PENDING_START_SESSION_WAIT_MS / 60_000} 分钟，从点「启动连接」算起，" +
                    "仅在目标热点查找车机服务",
            )
            // 保活期每轮 mDNS 探测的状态：换了网络重置；同一网络里最多探 6 次（每 30s 一次），
            // 车机的 AirPlay 服务常常是在「车机屏幕被点了/它自己醒了」之后才起来的。
            var probedSsid: String? = null
            var probeCount = 0
            var lastProbeAt = 0L
            // 预算从**用户点击**算起：车机反复断链重连时不能每轮重新计 5 分钟（否则永不超时）。
            if (pendingWaitBudgetStartedAt == 0L) pendingWaitBudgetStartedAt = android.os.SystemClock.uptimeMillis()
            val watchStartedAt = pendingWaitBudgetStartedAt
            val deadline = watchStartedAt + PENDING_START_SESSION_WAIT_MS
            var tick = 0
            while (!cancelled() && android.os.SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(5_000)
                tick++
                if (cancelled()) return@run
                if (pendingWatchGeneration.get() != generation) return@run
                // 晚到 0x4301 已触发新一轮交接——观察任务让位。
                if (sessionStarting.get() || hasActiveTransport()) return@run
                val (wifiEnabled, currentSsid) = currentWifiStatus()
                // 每 30s 落一行：没有它，等待期在日志里只剩车机心跳，用户/排查都看不出在等什么。
                if (tick % 6 == 0) {
                    val waited = (android.os.SystemClock.uptimeMillis() - watchStartedAt) / 1_000
                    appendLog(
                        ">>> [$source] 仍在等 0x4301（已等 ${waited}s · 上限 " +
                            "${PENDING_START_SESSION_WAIT_MS / 60_000} 分钟）· Wi-Fi=" +
                            when {
                                !wifiEnabled -> "已关闭，请打开 Wi-Fi"
                                currentSsid.isNullOrEmpty() ->
                                    "已开，SSID 读不到（未连网络，或缺定位/附近设备权限）"
                                else -> "\"$currentSsid\""
                            },
                    )
                }
                // 不能仅凭系统当前 SSID 把家用或其他 Wi-Fi 当成车机热点。
                val wifi = freshWifiThisStart
                if (wifi == null) {
                    val candidate = currentSsid?.takeIf { wifiEnabled && it.isNotBlank() }
                    val pending = {
                        !cancelled() && !sessionStarting.get() && pendingWatchGeneration.get() == generation &&
                            freshWifiThisStart == null && android.os.SystemClock.uptimeMillis() < deadline
                    }
                    if (askInitialWifi(candidate = candidate, current = pending) == WifiChoice.USE_CURRENT &&
                        candidate != null && pending() && currentWifiStatus().second == candidate) {
                        onCarPlayEndpoint(endpoint.copy(ssid = candidate), "$source/确认热点", connection, sourceCurrent = pending)
                        return@run
                    }
                    continue
                }
                val ssid = wifi.ssid
                if (ssid.isBlank() || (!carWifiReady(ssid) && (!wifiEnabled || currentSsid != ssid))) continue
                if (probedSsid != ssid) {
                    probedSsid = ssid
                    probeCount = 0
                    lastProbeAt = 0L
                }
                val now = android.os.SystemClock.uptimeMillis()
                if (probeCount >= PROBE_MAX_TIMES || now - lastProbeAt < PROBE_INTERVAL_MS) continue
                probeCount++
                phaseHint = if (probeCount > 1) "重试 ${probeCount - 1} · 查找 CarPlay" else ConnectionText.FIND_CARPLAY
                lastProbeAt = now
                if (probeAirplayOnCurrentWifi(ssid, probeCount, setup)) {
                    if (cancelled() || sessionStarting.get() || hasActiveTransport()) return@run
                    if (freshWifiThisStart?.let { sameWifi(it, wifi) } != true) continue
                    val discovered = endpoint.copy(
                        ssid = ssid, passphrase = wifi.passphrase,
                        channel = wifi.channel, securityType = wifi.securityType,
                    )
                    // 新建链会替换 setup。旧票据仅检查准入，后续工作沿用连接轮次。
                    onCarPlayEndpoint(discovered, "$source/热点探测", connection, sourceCurrent = {
                        !cancelled() && pendingWatchGeneration.get() == generation &&
                            freshWifiThisStart?.let { sameWifi(it, wifi) } == true
                    })
                    return@run
                }
            }
            if (!cancelled() && !sessionStarting.get() && pendingWatchGeneration.get() == generation) {
                pendingWaitGaveUp = true
                phaseHint = ConnectionText.WAIT_HOTSPOT
            }
        }
    }

    /**
     * 等车机 ctrl 邀请（`GET /ctrl-int/1/connect`）——catplay 的连接触发点。
     *
     * 邀请意味着「车机已在 WiFi 上发现我们，且已把 AirPlay 端口打开」，此时连
     * AirPlay 才不会被 Connection refused。旧实现用固定 sleep 1.6s 赌邀请已到：
     * 车机快时白等，慢时又不够。这里事件驱动，并且若 mDNS 已发现 `_airplay._tcp`
     * （端口确定可连）也立即放行，避免旧机型不发邀请时白等满窗口。
     *
     * @return true = 收到邀请 / 已发现端点；false = 等待窗口耗尽
     */
    /**
     * 消费「邀请先到、端点未就绪」的待决标记。
     *
     * 返回 true = 车机在更早的时候已经邀请过我们，只是当时拿不到端点；
     * 现在这轮连接不必再空等一次邀请窗口，直接放行。过期或没有待决都返回 false。
     */
    private fun consumePendingInvite(source: String, generation: Long?): Boolean {
        if (generation == null) return false
        val age = pendingCtrlInvite.consume(generation) ?: return false
        appendLog("CTRL: [$source] 接续 ${age}ms 前本轮车机邀请——不再空等邀请窗口")
        return true
    }

    private fun awaitCtrlInvite(
        ssid: String,
        timeoutMillis: Long,
        inviteGeneration: Long?,
        diagnosticScope: String,
    ): Boolean {
        val advertiser = ctrlAdvertiser
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMillis
        val startedAt = android.os.SystemClock.uptimeMillis()
        fun outcome(reason: String, result: Boolean): Boolean {
            appendLog("FLOW-DIAG: $diagnosticScope event=CTRL_WAIT_RESULT inviteGeneration=$inviteGeneration " +
                "reason=$reason waitResult=$result elapsedMs=${android.os.SystemClock.uptimeMillis() - startedAt} network=${wifiConnector?.currentNetwork}")
            return result
        }
        var lastLogAt = startedAt
        var reannounced = false
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            if (connectCancelled || (inviteGeneration != null &&
                pendingCtrlInvite.currentGeneration() != inviteGeneration)
            ) return outcome("cancelled-or-generation-changed", false)
            if (consumePendingInvite("等邀请窗口", inviteGeneration)) return outcome("fresh-invite-consumed", true)
            val invites = advertiser?.inviteCount ?: 0
            // 无用户轮次的旧入口保留既有计数行为；本轮缓存过期后不能再被累计计数放行。
            if (inviteGeneration == null && invites > 0) {
                appendLog(
                    "CTRL: ✓ 收到车机邀请（${android.os.SystemClock.uptimeMillis() - startedAt}ms，第 $invites 次）" +
                        "——立即连接 AirPlay",
                )
                return outcome("legacy-invite-count", true)
            }
            val browserInfo = endpointBrowser?.awaitEndpoint(0)
            if (browserInfo != null) {
                // bit37 CARPLAY_CONTROL = 车机声明「由它主动发起连接」。catplay 的
                // AirPlayFeature 位域同款；没声明的老车机只会等手机来连，死等邀请是白等。
                // 保持既有「发现 _airplay._tcp 就放行」的行为不变，只是把判定依据写进日志，
                // 让「这台车到底会不会发邀请」在排查时一眼可见，不再靠固件串猜代际。
                val control =
                    AirPlayFeatures.supportsCarPlayControl(
                        AirPlayFeatures.parse(txtValue(browserInfo, "features")),
                    )
                appendLog("CTRL: 已发现 _airplay._tcp（bit37=$control），直接连接 AirPlay")
                return outcome("mdns-discovered-not-invite", true)
            }
            val now = android.os.SystemClock.uptimeMillis()
            // catplay 实测：iPhone 的 Bonjour 公告常被车机丢弃——它在每次邀请前都
            // force_announce。这里在等待中途补发一次，覆盖「绑网瞬间公告丢失」的情况。
            if (!reannounced && now - startedAt >= 2_000) {
                reannounced = true
                appendLog("CTRL: 2s 未收到邀请——强制重新公告一次（catplay 同款 force_announce）")
                ctrlAdvertiser?.ensureForNetwork(ssid, force = true, network = wifiConnector?.currentNetwork)
            }
            if (now - lastLogAt > 1_200) {
                appendLog("CTRL: 等待车机 ctrl 邀请…（已等 ${now - startedAt}ms）")
                lastLogAt = now
            }
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return outcome("interrupted", false)
            }
        }
        appendLog("CTRL: ${timeoutMillis}ms 未收到邀请，继续连接")
        return outcome("timeout-continue-without-invite", false)
    }

    // ---- 以下方法体自 MainActivity 原样迁入（会话逻辑不依赖 Activity）----

    /**
     * 音频通道（手机 → 车机，RTP over UDP）：SETUP type=100 协商 → 直通 PCM → ChaCha 封包推流。
     *
     * 2026-10-24 起画面来源唯一化为 CarLife 本地劫持，音频随之改为**直通**：CarLife 引擎
     * 的裸 PCM 直接喂给 [AudioSender.feedPcm]，不再依赖 MediaProjection 播放捕获授权，
     * 也不需要「本机播放 + 采集」中转。点击「启动连接」默认带声音（不再有开关）。
     *
     * @return 音频通道是否真正启动（调用方据此决定是否补发 RECORD 激活新加入的流）
     */
    private fun startAudioChannel(
        context: Context,
        client: AirPlayClient,
        sharedSecret: ByteArray?,
        host: String?,
    ): Boolean {
        if (sharedSecret == null) {
            // 明文会话（et=NONE）没有共享密钥可派生 DataStream 输出密钥：
            // 推出去的 RTP 车机无法解密。宁可不推，也不要制造「有包无声」的假象。
            appendLog("AUDIO: 明文会话（未配对）无共享密钥——跳过音频通道")
            return false
        }
        if (host == null) {
            appendLog("AUDIO: 无接收端可用地址，跳过音频通道")
            return false
        }
        val lease = audioEpoch.capture(client) ?: return false
        return try {
            val audio = connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.AUDIO_SETUP) {
                client.setupQ4MediaAudio(sharedSecret)
            }
            if (!audioEpoch.isCurrent(lease)) return false
            if (audio == null) {
                appendLog("AUDIO: 主路 48 kHz PCM 未建立")
                return false
            }
            val sender =
                AudioSender(
                    host = host,
                    dataPort = audio.dataPort,
                    streamKey = audio.streamKey,
                    log = { line -> appendLog(line) },
                    context = context.applicationContext,
                    sampleRate = audio.sampleRate,
                    controlPort = audio.controlPort,
                )
            installAudio(lease, sender)
        } catch (error: Exception) {
            appendLog("AUDIO: 通道启动异常 - ${error.message}")
            false
        }
    }

    private fun installAudio(lease: SessionEpoch.Lease, candidate: AudioSender): Boolean {
        if (!audioEpoch.isCurrent(lease) || !candidate.startPassthrough()) { candidate.stop(); return false }
        var previous: AudioSender? = null
        val installed = audioEpoch.commit(lease) {
            previous = audioSender
            audioSender = candidate
        }
        if (installed) previous?.stop() else candidate.stop()
        return installed
    }

    private fun retireAudioOwner(owner: AirPlayClient? = null) {
        var previous: AudioSender? = null
        var previousNavigation: NavigationAudioSender? = null
        val detach = {
            previous = audioSender; audioSender = null
            previousNavigation = navigationAudioSender; navigationAudioSender = null
        }
        if (owner == null) audioEpoch.clear(detach) else audioEpoch.end(owner, detach)
        previous?.stop()
        previousNavigation?.close()
    }

    internal fun routeQ4NavigationAudio(
        pcm: ByteArray, size: Int, rate: Int, channels: Int, bits: Int, source: Any, generation: Int, type: Int,
    ) {
        val client = currentClient ?: return
        if (type != 0x40003) return
        val sender = navigationAudioSender
        if (sender != null && !sender.isClosed) {
            sender.offer(pcm, size, rate, channels, bits, source, generation)
        } else {
            // 协商中尚无发送器，不能提前判失败。只在实际有独立语音时提示已知结果。
            val reason = if (sender != null) "导航发送器已停止" else client.navigationUnavailableReason
            if (reason != null && currentClient === client && loggedNavigationUnavailable.compareAndSet(false, true)) {
                appendLog("ALT-AUDIO-PROBE: dropped 9241 PCM because 101 is not active, reason=$reason bytes=$size")
                uiHintSink?.invoke("独立导航语音不可用，详见运行日志")
            }
        }
    }

    /**
     * 端点补全：优先吸收 mDNS 解析出的地址，再决定是否等待/兜底。
     *
     * 关键（2026-10-19 奥迪 4851 实车日志）：0x4301 只给了
     * `fe80::3ca8:64ff:fe7c:293e`（IPv6 链路本地），而 `_airplay._tcp` 解析出的是
     * `10.174.189.1:7000`——车机实际用 IPv4 通的。**不能因为 0x4301 带了 IPv6 就不看
     * mDNS**：那样会把唯一验证过的 IPv4 路径丢掉。这里先做一次「零等待」缓存合并，
     * 拿到 IPv4 就按 EndpointHosts 的优先级（IPv4 → IPv6）使用；缓存没命中才按需等。
     */
    private fun resolveEndpointHost(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
    ): Iap2SenderSession.CarPlayEndpoint {
        var effective = endpoint
        val cached = endpointBrowser?.awaitEndpoint(0)
        if (cached != null) {
            effective = mergeBrowserEndpoint(effective, cached, source)
        }
        val needHost = !EndpointHosts.hasUsable(effective.ipAddresses)
        val needPort = !AirPlayEndpointPorts.valid(effective.airPlayPort)
        if (!needHost && !needPort) return effective

        phaseHint = ConnectionText.FIND_CARPLAY
        appendLog(">>> [$source] 0x4301 端点不完整（port=${effective.airPlayPort} ips=${effective.ipAddresses}），取 mDNS 车机 _airplay._tcp…")
        // 用常驻发现器的缓存（绑网时已开始后台发现，通常此时已命中）。
        // 此前现起一次发现并硬重试 3×6s：车机 mDNS 稳定时白等，不稳定时又拖满 18s。
        // 网段过滤（防误连同网 macOS 接收器）由 browser 的 accept 统一做。
        val info =
            endpointBrowser?.awaitEndpoint(ENDPOINT_RESOLVE_WAIT_MS) ?: run {
                // 兜底：热点场景车机 IP = 网关（Audi 实测 .1，但取网关更通用）。
                // mDNS 在部分网络/机型上不稳定（2026-10-11 实测车机 mDNS 时有时无）；
                // 网关 + 7000 仅是有界兜底；后续车机 mDNS 端口必须能够替换它。
                //
                // **必须收全部默认网关，不能只取一条**：2026-11-04 奥迪 4910 实测
                // 默认路由里排第一的是 IPv6 链路本地 fe80::1086:…，只取首条就等于
                // 把唯一验证过的 IPv4 10.174.189.1 丢掉——那一轮 8 次重连全超时。
                // EndpointHosts 会按 IPv4 → 全局 IPv6 → 链路本地重排。
                val gateways = EndpointHosts.candidates(wifiConnector?.gatewayAddresses().orEmpty())
                if (gateways.isNotEmpty()) {
                    val selected = AirPlayEndpointPorts.fallback(effective.copy(
                        ipAddresses = gateways + effective.ipAddresses,
                    ))
                    appendLog(
                        ">>> [$source] mDNS 未发现，补充网关地址 ${gateways.joinToString(" / ")}; " +
                            "port=${selected.airPlayPort} portSource=${selected.airPlayPortSource}（有界候选，不代表车机已开放服务）",
                    )
                    return selected
                }
                appendLog(">>> [$source] mDNS 未发现车机 AirPlay 服务")
                return effective
            }
        return mergeBrowserEndpoint(effective, info, source)
    }

    /**
     * 把一次 mDNS 解析结果并入端点：地址**追加到最前**（EndpointHosts 会按
     * IPv4 → 全局 IPv6 → 链路本地 IPv6 重排，顺序只影响同类型内部）。
     * 其余字段只在缺失时补（0x4301 的权威值不覆盖）。
     */
    @Volatile private var lastMdnsPortDecision: String? = null

    private fun mergeBrowserEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        info: android.net.nsd.NsdServiceInfo,
        source: String,
    ): Iap2SenderSession.CarPlayEndpoint {
        var result = endpoint
        val address = info.host?.hostAddress
        if (address != null &&
            EndpointHosts.candidates(listOf(address)).isNotEmpty() &&
            result.ipAddresses.none { EndpointHosts.stripScope(it) == EndpointHosts.stripScope(address) }
        ) {
            result = result.copy(ipAddresses = listOf(address) + result.ipAddresses)
            appendLog(">>> [$source] mDNS 解析到车机地址 $address:${info.port}")
        }
        result = AirPlayEndpointPorts.fromMdns(result, info.port)
        val decision = when {
            !AirPlayEndpointPorts.valid(info.port) -> "invalid-mdns-port"
            result.airPlayPortSource == io.github.shaonialife.carptocar.net.AirPlayPortSource.IAP2 -> "keep-iap2"
            else -> "accept-mdns"
        }
        val diagnostic = "source=$source network=${wifiConnector?.currentNetwork} mdnsPort=${info.port} " +
            "selectedPort=${result.airPlayPort} portSource=${result.airPlayPortSource} decision=$decision"
        if (lastMdnsPortDecision != diagnostic) {
            lastMdnsPortDecision = diagnostic
            appendLog("ENDPOINT-DIAG: $diagnostic")
        }
        // TXT 公钥兜底（pair-verify 校验用；0x4301 缺失时只能从这里拿）
        if (result.publicKey == null) {
            txtValue(info, "pk")?.let { result = result.copy(publicKey = it) }
        }
        if (result.deviceIdentifier == null) {
            txtValue(info, "deviceid")?.let { result = result.copy(deviceIdentifier = it) }
        }
        if (result.sourceVersion == null) {
            txtValue(info, "srcvers")?.let { result = result.copy(sourceVersion = it) }
        }
        if (result.advertisedFeatures == null) {
            AirPlayFeatures.parse(txtValue(info, "features"))?.let {
                result = result.copy(advertisedFeatures = it)
            }
        }
        return result
    }

    /**
     * Phase 1 之后车机补发 0x4301（CarPlay 窗口晚开）时的热更新入口。
     *
     * 三种归属：
     *  - 正在推流：冗余端点，忽略（与 [onCarPlayEndpoint] 同一防护，避免拆掉健康会话）；
     *  - 交接/配对进行中：热更新当前 AirPlayClient 的端点，配对循环下一轮即用新地址；
     *    若 client 尚未创建（还在绑网/等邀请）先暂存，配对线程起步时并入；
     *  - 上一轮已失败（无会话在跑）：按新端点重走一轮完整交接——Audi MMI 0000
     *    实测 0x4301 在 120s 配对窗口耗尽后 28s 才到，旧实现把它当日志垃圾丢掉，
     *    车机等 15s 无人连入即拆链，表现为「连上后自动断开」。
     */
    private fun onLateEndpoint(
        incoming: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        work: WorkEpoch.Ticket = connectionWork.capture(),
        sourceCurrent: () -> Boolean = { true },
    ) {
        if (!work.isCurrent || !sourceCurrent() || connectCancelled) {
            appendLog(">>> [$source] 0x4301 晚到（已取消连接）——忽略")
            return
        }
        if (videoSender?.isRunning == true) {
            appendLog(">>> [$source] 0x4301 晚到（推流中）——忽略冗余端点")
            return
        }
        val endpoint = selectFixedEndpoint(appContext ?: return, incoming) ?: return
        var restart = false
        work.runIfCurrent {
            if (!sourceCurrent() || connectCancelled || videoSender?.isRunning == true) return@runIfCurrent
            val client = currentClient
            if (sessionStarting.get()) {
                if (client != null && client.pairingInProgress) {
                    // 合并而非替换：0x4301 可能不带 IPv4（Audi MMI 0000 实测端点解析依赖
                    // mDNS/网关），直接替换会把已解析到的地址抹掉，配对循环反而连不上。
                    val merged = preferEndpoint(endpoint, client.currentEndpoint)
                    val changed = client.updateEndpoint(merged, "0x4301 晚到")
                    appendLog(
                        if (changed) {
                            ">>> [$source] 0x4301 晚到（配对进行中）——端点已热更新，下一轮重试用新地址"
                        } else {
                            ">>> [$source] 0x4301 晚到（配对进行中）——端点无变化，忽略"
                        },
                    )
                } else {
                    pendingEndpointUpdate = endpoint
                    appendLog(">>> [$source] 0x4301 晚到（交接尚未创建配对客户端）——暂存，配对起步时采用")
                }
                return@runIfCurrent
            }
            // 用户已断开（BT 组件已停）时不得用晚到消息复活会话
            if (bluetoothClient?.isRunning != true && bluetoothServer?.isRunning != true) {
                appendLog(">>> [$source] 0x4301 晚到（蓝牙链路已退役）——忽略")
                return@runIfCurrent
            }
            appendLog(">>> [$source] 0x4301 晚到（上一轮已结束）——按新端点重走一轮连接")
            restart = true
        }
        if (restart) onCarPlayEndpoint(endpoint, "$source/0x4301 晚到", work, sourceCurrent)
    }

    /** 把交接期间暂存的晚到端点并入新建的客户端（建 client 与收到 0x4301 的竞态窗口）。 */
    private fun drainPendingEndpoint(client: AirPlayClient) {
        val late = pendingEndpointUpdate ?: return
        pendingEndpointUpdate = null
        if (client.updateEndpoint(preferEndpoint(late, client.currentEndpoint), "交接期间晚到 0x4301")) {
            appendLog("AIRPLAY: 交界窗口的 0x4301 端点已并入配对客户端")
        }
    }

    /**
     * 配对循环的端点刷新器（非阻塞）：只读浏览器缓存的 `_airplay._tcp`，
     * 有则并入 IP/端口/公钥等字段。返回 null = 无新信息（配对循环继续用当前端点）。
     */
    private fun enrichEndpointFromBrowser(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
    ): Iap2SenderSession.CarPlayEndpoint? {
        val info = endpointBrowser?.awaitEndpoint(0) ?: return null
        val result = mergeBrowserEndpoint(endpoint, info, source)
        if (result == endpoint) return null
        appendLog(
            ">>> [$source] 配对期间 mDNS 刷新端点 → " +
                "${result.ipAddresses.firstOrNull()}:${result.airPlayPort}",
        )
        return result
    }

    private fun txtValue(
        info: android.net.nsd.NsdServiceInfo,
        key: String,
    ): String? =
        info.attributes[key]
            ?.toString(Charsets.UTF_8)
            ?.trimEnd { it.code == 0 }
            ?.takeIf { it.isNotEmpty() }

    /**
     * 晚到端点优先：车机明确告知的端口/公钥优先于 mDNS 合成值，
     * 但 IP 列表取并集（0x4301 可能不带 IPv4，Audi MMI 0000 实测即如此）。
     */
    private fun preferEndpoint(
        late: Iap2SenderSession.CarPlayEndpoint,
        fallback: Iap2SenderSession.CarPlayEndpoint,
    ): Iap2SenderSession.CarPlayEndpoint =
        AirPlayEndpointPorts.preferAnnouncement(late, fallback).copy(
            ipAddresses = (late.ipAddresses + fallback.ipAddresses).distinct(),
            publicKey = late.publicKey ?: fallback.publicKey,
            deviceIdentifier = late.deviceIdentifier ?: fallback.deviceIdentifier,
            sourceVersion = late.sourceVersion ?: fallback.sourceVersion,
            advertisedFeatures = late.advertisedFeatures ?: fallback.advertisedFeatures,
        )

    /** BT 会话交接点：拿到 0x5703/0x4301 后两条路径流程一致——绑 WiFi → AirPlay 配对 → SETUP → 推流。 */
    private fun onCarPlayEndpoint(
        incoming: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        work: WorkEpoch.Ticket = connectionWork.capture(),
        sourceCurrent: () -> Boolean = { true },
        retryTicket: ConnectRetry.Ticket? = null,
    ) {
        val context = appContext ?: return
        val inviteGeneration = pendingCtrlInvite.currentGeneration()
        if (retryTicket != null && !mayRetry(incoming.ssid)) {
            showRetryStopped(work) { sourceCurrent() && connectRetry.isPending(retryTicket) }
            return
        }
        val memoryTarget = TargetDevicePrefs.get(context)?.address
        if (!work.isCurrent || !sourceCurrent() || compatSuppressed) {
            appendLog("CONNECT-DIAG: ignored late endpoint after terminal disconnect source=$source")
            return
        }
        val endpoint = selectFixedEndpoint(context, incoming) ?: return
        var accepted: WorkEpoch.Ticket? = null
        work.runIfCurrent {
            if (!compatSuppressed) {
                accepted = setupWork.replaceIf {
                    connectRetry.acceptSetup(retryTicket) {
                        sourceCurrent() && claimEndpointSetup(sessionStarting, hasActiveTransport())
                    }
                } ?: return@runIfCurrent
                if (endpoint !== rememberedEndpoint && endpoint.ssid.isNotEmpty()) freshWifiThisStart =
                    Iap2SenderSession.WifiConfiguration(endpoint.ssid, endpoint.passphrase, endpoint.channel, endpoint.securityType)
                rememberedSetup = if (rememberedWifi?.wifi?.let {
                    it.ssid == endpoint.ssid && it.passphrase == endpoint.passphrase && it.securityType == endpoint.securityType
                } == true) accepted else null
                preTcpHandover = io.github.shaonialife.carptocar.net.PreTcpHandover({ android.os.SystemClock.elapsedRealtime() })
            }
        }
        val setup = accepted
        if (setup == null) {
            if (isStreaming()) {
                appendLog(">>> [$source] 会话推流中——忽略冗余端点（接收端周期重连的重复 0x4301）")
            } else {
                appendLog(">>> [$source] 已有会话在处理中，忽略本次端点（等待上一轮结束）")
            }
            return
        }
        notifyConnectionStatusChanged()
        val flowScope = "connection=${work.diagnosticId} setup=${setup.diagnosticId} inviteGeneration=$inviteGeneration"
        appendLog("FLOW-DIAG: $flowScope event=SETUP_ACCEPTED source=$source port=${endpoint.airPlayPort} portSource=${endpoint.airPlayPortSource} " +
            "addressCount=${endpoint.ipAddresses.size} credentialsPresent=${endpoint.ssid.isNotEmpty()} memoryCredentialsMatch=${rememberedSetup === setup} " +
            "carLifeStreaming=${CarLifeHijack.isStreaming} videoRunning=${videoSender?.isRunning == true}")
        val attemptCancelled = { connectCancelled || !work.isCurrent || !setup.isCurrent }
        fun finishAttempt(retryReason: String? = null) {
            work.runIfCurrent {
                setup.runIfCurrent {
                    clearSessionStarting()
                    retryReason?.let(::scheduleConnectRetry)
                }
            }
        }
        val mutate = { action: () -> Unit ->
            var applied = false
            work.runIfCurrent { applied = setup.runIfCurrent(action) }
            applied
        }
        // 新轮次起步清取消标志：上一轮可能因「BT 链路断开」置位退出（见
        // onSenderLinkClosed）——能走到这里说明 BT 组件仍在运行（用户取消路径会
        // 停组件、被上方守卫拦截），该标志属于已退场的旧轮次，不清会误伤本轮。
        if (!mutate { connectCancelled = false }) return
        // 新一轮交接开始：清掉上一轮（可能中途失败）遗留的晚到端点暂存，
        // 否则它会在本轮的 drain 阶段覆盖掉本会话刚解析出的端点。
        mutate { pendingEndpointUpdate = null }
        // 阶段计时清零：从这里开始算「这次连接一共多久」。
        mutate { connectBudget.begin(source) }
        // 新一轮推流：邀请计数归零（日志里"本流第 N 次"才读得懂）。
        mutate { streamingInviteCount = 0; lastStreamingInviteAt = 0L }
        // 释放建链互斥，让晚到的 0x4301 可以直接接续。
        if (endpoint.ssid.isEmpty()) {
            appendLog(">>> [$source] 暂无热点信息，保持蓝牙连接等待车机下发凭据或端点")
            phaseHint = "等待车机连接信息"
            finishAttempt()
            watchForPendingStartSession(endpoint, source, work, setup)
            return
        }
        appendLog(
            ">>> [$source] 拿到接收端热点：SSID=${endpoint.ssid}；" +
                "密码=${if (endpoint.passphrase.isEmpty()) "(空)" else "已获取"}",
        )
        // 记下这一轮的完整端点：进程被系统冻结后车机不会再补发 0x4301，
        // 解冻恢复只能靠这份快照重走交接（见 onProcessResumed）。
        if (!mutate {
            lastGoodEndpoint = endpoint
            phaseHint = "正在确认热点地址"
            ssidSink?.invoke(endpoint.ssid)
        }) return
        // 诊断（老车机排查必看）：地址是 IPv4 还是只有 IPv6、TXT features 是否声明配对能力。
        // 奥迪 4xxx 两种「连不上」都源于这里——旧版日志里完全没有这两项。
        val addresses = endpoint.ipAddresses
        val hasIpv4 = addresses.any { EndpointHosts.isIpv4(it) }
        // 车机画像（信号收口点）：mDNS 侧信号到达——era 判定 + wifiGen 沿用 0x1D01 的结论
        // （本处没有收/发清单，classify 会给 UNKNOWN；代际快照的 merge 负责「保留已知」，
        //  所以同一台车「先 0x1D01 后 mDNS」的到达顺序不会被误判成换代）。
        val endpointProfile =
            ReceiverProfile.classify(
                ReceiverProfile.Signals(
                    features = endpoint.advertisedFeatures,
                    srcvers = endpoint.sourceVersion,
                ),
            )
        val pairingPolicy = endpointProfile.pairingPolicy
        appendLog(
            ">>> [$source] 端点诊断：地址=${addresses.ifEmpty { listOf("(无)") }}" +
                "（${if (hasIpv4) {
                    "IPv4"
                } else if (addresses.isEmpty()) {
                    "无地址"
                } else {
                    "仅 IPv6"
                }}）" +
                " features=" + (endpoint.advertisedFeatures?.let { "0x${it.toString(16)}" } ?: "未知") +
                " HomeKit配对=" + pairingPolicy.label,
        )
        appendLog(ReceiverProfile.describe(endpointProfile))
        // 一句话分派结论：0x1D01 与 mDNS 两个信号都到齐了，这时才说得清「本轮按哪一代跑」
        appendLog(ReceiverProfile.dispatchSummary(endpointProfile))
        // 代际快照（mDNS 侧）：AirPlay 特性位翻转（例如换固件后开始/停止声明 bit38）
        // 同样算换代——必须重算并作废旧 MFi 档，否则新一轮会卡在上代参数上。
        ProtocolGeneration
            .observe(
                appContext,
                endpointProfile.identityKey,
                endpointProfile,
                srcvers = endpoint.sourceVersion,
                features = endpoint.advertisedFeatures,
            )?.let { change ->
                appendLog(ProtocolGeneration.describe(change))
                ProtocolAudit.record(
                    ProtocolAudit.Code.ERA_SWITCHED,
                    detail = "${change.from.era}/${change.from.wifiGen}" +
                        " → ${change.to.era}/${change.to.wifiGen}",
                    evidence = "mDNS features=${change.to.featuresHex ?: "未知"} srcvers=${change.to.srcvers ?: "未知"}",
                )
            }
        // 先绑网络再解析端点：mDNS 组播跟随 bindProcessToNetwork 的网络，解析放前面
        // 只会拿到旧网络的结果（此前靠 resolveEndpointHost 内部重试掩盖，白等数秒）。
        // 绑定完成后再并行做三件事：ctrl 广播针对新网络重注册、后台发现 _airplay._tcp、
        // 等车机 ctrl 邀请（车机已发现我们的权威信号）。
        val continueWithNetwork: (Boolean) -> Unit = proceed@{ bound ->
            if (compatSuppressed || attemptCancelled() || pendingCtrlInvite.currentGeneration() != inviteGeneration) {
                appendLog("CONNECT-DIAG: ignored stale network continuation source=$source inviteGeneration=$inviteGeneration")
                return@proceed
            }
            appendLog("CONNECT-DIAG: $flowScope network-bound result=$bound source=$source network=${wifiConnector?.currentNetwork}")
            if (!bound) {
                phaseHint = ConnectionText.JOIN_WIFI
                appendLog(">>> [$source] 手机当前不在该热点，请在 Wi-Fi 设置中连接「${endpoint.ssid}」")
                // 这一轮到此为止（没有配对线程会接手），必须自己收尾，否则只有「本轮开始」。
                connectBudget.end(
                    cause = "手机没加入车机热点 \"${endpoint.ssid}\"",
                    keywords = "手机当前不在该热点 / 入网",
                )
                finishAttempt()
                return@proceed
            }
            // 网络绑定完成：ctrl 广播重新注册（落到车机所在网络），同时开始后台 mDNS 发现。
            // 两者都发生在等邀请期间，不额外占用时间。
            if (!mutate {
                ctrlAdvertiser?.ensureForNetwork(endpoint.ssid, force = true, network = wifiConnector?.currentNetwork)
                endpointBrowser?.resetCache()
                endpointBrowser?.start()
            }) return@proceed
            // 0x4301 自带完整地址+端口 = 接收端已明确告知「连这里」，无需等邀请
            // （DiPlay 测试台路径：本轮直接配对，省掉固定等待）。
            // IPv6 也算地址：奥迪 4xxx 的 0x4301 常只给 fe80::（旧判据只看 IPv4，
            // 会把这类端点当成「不完整」，白等 ctrl 邀请再退回网关兜底）。
            val endpointSelfContained =
                endpoint.airPlayPort > 0 && EndpointHosts.hasUsable(endpoint.ipAddresses)
            Bg.run("airplay-pairing") {
                if (attemptCancelled()) return@run
                val projection = ProjectionAttempt()
                var screenOwner: AirPlayClient? = null
                var audioRecorded = false
                // 发布和仅换屏都在同一组连接、SETUP 票据内调用。发布前失去首屏时由替换屏补接。
                fun attachCarLife() {
                    val transport = screenOwner ?: return
                    val target = videoSender ?: return
                    val current = {
                        !attemptCancelled() && currentClient === transport && projection.failure == null &&
                            !transport.authenticationFailed && transport.controlConnectionAlive
                    }
                    if (!current()) return
                    val audio = audioSender
                    val audioRunning = audio?.isRunning == true
                    fun reportAudioFailure() {
                        if (!current() || phaseHint == ConnectionText.AUDIO_FAILED) return
                        phaseHint = ConnectionText.AUDIO_FAILED
                        appendLog("CARLIFE: 主音频未就绪，暂停接管本机车联 audioRunning=${audio?.isRunning} recorded=$audioRecorded")
                        uiHintSink?.invoke(ConnectionText.AUDIO_FAILED)
                        val sender = videoSender ?: return
                        if (!sender.isRunning || sender.onSourceIdrWritten == null) return
                        Bg.run("audio-failure-notice") {
                            if (connectCancelled || videoSender !== sender || !sender.isRunning) return@run
                            sender.pushNotice(listOf(ConnectionText.AUDIO_FAILED))
                        }
                    }
                    when (projection.carLifeAction(target.isRunning, audioRunning, audioRecorded)) {
                        ProjectionAttempt.CarLifeAction.SKIP -> return
                        ProjectionAttempt.CarLifeAction.REPORT_AUDIO_FAILURE -> reportAudioFailure()
                        ProjectionAttempt.CarLifeAction.ATTACH -> {
                            phaseHint = null
                            if (CarLifeHijack.isEnabled(context)) {
                                CarLifeHijack.startAndAttach(
                                    context, projection, target,
                                    current = { current() && audioSender === audio && audio?.isRunning == true },
                                    onStopped = {
                                        mutate {
                                            if (audioSender === audio && audio?.isRunning != true) reportAudioFailure()
                                        }
                                    },
                                    log = ::appendLog,
                                )
                                if (audio?.isRunning != true) reportAudioFailure()
                            }
                        }
                    }
                }
                try {
                    if (attemptCancelled()) {
                        appendLog("AIRPLAY: 当前建链已取消或退役——中止配对")
                        finishAttempt()
                        return@run
                    }
                    if (endpointSelfContained) {
                        consumePendingInvite("完整端点", inviteGeneration)
                        appendLog("FLOW-DIAG: $flowScope event=CTRL_WAIT_SKIPPED reason=endpoint-complete portSource=${endpoint.airPlayPortSource}; not-an-invitation")
                        appendLog("AIRPLAY: 0x4301 端点完整（${endpoint.ipAddresses.firstOrNull()}:${endpoint.airPlayPort}）——直接配对，不等 ctrl 邀请")
                    } else {
                        // 等 ctrl 邀请（catplay CarPlayCtrlServer：邀请=车机已发现手机且
                        // AirPlay 窗口已开，收到即刻连接）。此前是「固定睡 1.6s 赌它已到」，
                        // 快的时候白等、慢的时候不够；改为事件驱动。
                        awaitCtrlInvite(endpoint.ssid, CTRL_INVITE_WAIT_MS, inviteGeneration, flowScope)
                    }
                    // awaitCtrlInvite 的超时仍允许继续，但旧用户轮次必须真正停止交接。
                    if (inviteGeneration != null && pendingCtrlInvite.currentGeneration() != inviteGeneration) {
                        appendLog("AIRPLAY: 用户连接轮次已改变——中止旧邀请交接")
                        return@run
                    }
                    // 端点解析放在邀请之后：车机的 `_airplay._tcp` 常在受邀后才上线，
                    // 且这一步最长 3s——必须在后台线程做，不能占住网络回调线程。
                    var effectiveEndpoint = resolveEndpointHost(endpoint, source)
                    appendLog("CONNECT-DIAG: endpoint resolved source=$source addressCount=${effectiveEndpoint.ipAddresses.size} port=${effectiveEndpoint.airPlayPort} portSource=${effectiveEndpoint.airPlayPortSource} cancelled=${attemptCancelled()}")
                    // 交接流程起步期间车机补发的 0x4301（比 mDNS 合成更权威）在此并入。
                    pendingEndpointUpdate?.let { late ->
                        pendingEndpointUpdate = null
                        effectiveEndpoint = preferEndpoint(late, effectiveEndpoint)
                        appendLog(
                            "AIRPLAY: 并入交接期间晚到的 0x4301 端点 → " +
                                "${effectiveEndpoint.ipAddresses.firstOrNull()}:${effectiveEndpoint.airPlayPort}",
                        )
                    }
                    if (attemptCancelled()) {
                        appendLog("AIRPLAY: 当前建链已取消或退役——中止配对")
                        finishAttempt()
                        return@run
                    }

                    // 车机没起 AirPlay 服务时的「叫醒」：端口连续拒绝 → 重发 0x4e0e + 0x4300
                    // 并重新公告 ctrl。限 3 次、每次间隔 ≥10s。
                    // 2026-11-06 19:31 现场：凭据拿到、入网成功、0x4300 也发了，但 7000 连续
                    // 15 次 ECONNREFUSED、ctrl 邀请 0 次、0x4301 不回——整轮 39 秒除了重试日志
                    // 什么都没做，车机也就一直停在「等 IAP2 信息」里没起投影。
                    var wakeCount = 0
                    var lastWakeAt = 0L
                    val wakeCarPlayWindow: (Int) -> Unit = { refused ->
                        mutate {
                            phaseHint = "正在重试 CarPlay"
                            val now = android.os.SystemClock.uptimeMillis()
                            if (wakeCount < CARPLAY_WAKE_MAX_TIMES && now - lastWakeAt >= CARPLAY_WAKE_GAP_MS) {
                                lastWakeAt = now
                                wakeCount++
                                val selected = currentClient?.currentEndpoint ?: effectiveEndpoint
                                val reason = "$flowScope connectFailures=$refused port=${selected.airPlayPort} portSource=${selected.airPlayPortSource}"
                                val nudged = bluetoothServer?.nudgeCarPlayAvailability(reason) == true ||
                                    bluetoothClient?.nudgeCarPlayAvailability(reason) == true
                                ctrlAdvertiser?.ensureForNetwork(
                                    endpoint.ssid,
                                    force = true,
                                    network = wifiConnector?.currentNetwork,
                                )
                                appendLog(
                                    "AIRPLAY: 候选入口连接连续失败（$reason）——" +
                                        "第 $wakeCount/$CARPLAY_WAKE_MAX_TIMES 次叫醒：" +
                                        (if (nudged) "已提交 0x4e0e+0x4300（可能排队，不代表车机已接受） + " else "无可用就绪 iAP2 会话，仅") +
                                        "请求重新公告 ctrl",
                                )
                            }
                        }
                        Unit
                    }

                    fun newClient() =
                        AirPlayClient(
                            effectiveEndpoint,
                            log = { line -> appendLog(if (line.startsWith("CONNECT-DIAG:") || line.startsWith("AIRPLAY: TCP")) "$line $flowScope" else line) },
                            context = context.applicationContext,
                            endpointRefresher = { current -> enrichEndpointFromBrowser(current, source) },
                            navigationSource = { CarLifeHijack.navigationActive },
                            onPortRefused = wakeCarPlayWindow,
                            onPairingProgress = { attempt, stage ->
                                mutate {
                                    phaseHint = if (attempt > 1) "重试 ${attempt - 1} · $stage" else "$stage"
                                }
                            },
                            retryTick = { attempt ->
                                mutate {
                                    // 配对重试期间车机仍可能没探测到 ctrl（Bonjour 漏掉首次公告）：
                                    // 周期性强制重播一次，并把 mDNS 现状写进日志——否则排查时
                                    // 只看得到「端口未开」的重试刷屏，无法判断是车机没邀请还是
                                    // 地址不对（2026-10-19 奥迪 0.1.7 日志就缺这两条信息）。
                                    ctrlAdvertiser?.ensureForNetwork(
                                        endpoint.ssid,
                                        force = true,
                                        network = wifiConnector?.currentNetwork,
                                    )
                                    val invites = ctrlAdvertiser?.inviteCount ?: 0
                                    val found = endpointBrowser?.awaitEndpoint(0)
                                    appendLog(
                                        "AIRPLAY: 第 $attempt 次尝试 $flowScope —— 已请求重新公告 ctrl（可能受冷却限制）；" +
                                            "车机邀请=$invites 次，mDNS _airplay._tcp=" +
                                            (found?.let { "${it.host?.hostAddress}:${it.port}" } ?: "未发现"),
                                    )
                                }
                                Unit
                            },
                        ).also { created ->
                            created.pairingCancellation = attemptCancelled
                            created.pairingRecovery = { recoveryState(endpoint.ssid) }
                            created.onAuthenticationComplete = {
                                mutate {
                                    if (currentClient === created && !created.authenticationFailed &&
                                        !sessionStarting.get() && videoSender?.isRunning == true && created.controlConnectionAlive
                                    ) {
                                        rememberConnectedWifi(context, endpoint, memoryTarget)
                                        connectRetry.reset()
                                    }
                                }
                            }
                            // 车机媒体键（iAP2 0x6802 通路）：方向盘/面板的上一曲、下一曲。
                            // 放在这里而不是调用点，保证重连重建 client 时也挂得上。
                            created.onMediaKey = { keyCode ->
                                if (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
                                    // 少数车机确实把 Voice Command 放在 HID 0x6802 的
                                    // Consumer 0xCF 上；留作兜底，和 requestSiri 共用一个状态机。
                                    voiceKey.onHidDown("iAP2 0x6802 0xCF")
                                } else {
                                    dispatchMediaKey(keyCode)
                                    appendLog("EVENT: 车机媒体键（iAP2 0x6802）→ keyCode=$keyCode 已注入")
                                }
                            }
                            // 0x6802 是状态式报告：松手时给空集合，语音键长按靠这个补 VR_STOP。
                            created.onHidKeysReleased = { usages ->
                                if (usages.any { ConsumerKeys.keyCodeFor(it) == KeyEvent.KEYCODE_VOICE_ASSIST }) {
                                    voiceKey.onHidUp("iAP2 0x6802 0xCF")
                                }
                            }
                            // 新会话重新跟踪语音键的按下与释放。
                            voiceKey.reset()
                            // 0x5001 NowPlayingUpdate 的数据源：优先系统媒体会话，兜底 CarLife
                            // 0x10035。读不到（null）时虚拟链路自动退化为空态。
                            created.nowPlayingSource = { buildNowPlaying() }
                        }
                    if (!mutate { retireSession() }) return@run
                    // 会话静默降噪（2026-10-10）：从交接点起暂停其它接收端的出站连接探测
                    // （典型：连着 DiPlay 测试台时不再噪音式探测 Audi）。会话结束/断开时解除。
                    mutate { BtSessionGate.sessionActive = true }
                    // 第一阶段：保持 BT 在位直接配对 + SETUP（协议上正确的形态）
                    phaseHint = "正在连接 CarPlay"
                    connectBudget.enter(ConnectStage.PAIRING)
                    val client = newClient()
                    if (attemptCancelled()) { client.dispose(); return@run }
                    if (!mutate {
                            currentClient = client
                        }
                    ) { client.dispose(); return@run }
                    drainPendingEndpoint(client)
                    // 候选地址全打出来：0x4301 与 mDNS 给的可能既不同族也不同值，
                    // 两者都只是候选，**身份判定靠 pair-verify 的 pk 签名**。连错屏/连不上时
                    // 这一行就是唯一能看出「按什么顺序试了哪些地址」的证据。
                    appendLog(
                        "AIRPLAY: 连接候选 ${EndpointHosts.describeCandidates(client.currentEndpoint.ipAddresses)}" +
                            "（身份判定只看 pk，与地址无关）",
                    )
                    // 按当前端点的能力选择起始路径。配对被拒、超时都不能推断车机只支持明文。
                    val pairingPolicy =
                        ReceiverProfile
                            .classify(
                                ReceiverProfile.Signals(
                                    features = client.currentEndpoint.advertisedFeatures,
                                    srcvers = client.currentEndpoint.sourceVersion,
                                ),
                            ).pairingPolicy
                    val txtNoPairing = pairingPolicy == ReceiverProfile.PairingPolicy.PLAINTEXT_ONLY
                    val pairedKeys = if (txtNoPairing) {
                        if (!client.reconnect()) return@run
                        null
                    } else {
                        connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.PAIRING) {
                            client.runPairing()
                        }
                    }
                    if (client.pairingUnsupported && !txtNoPairing) {
                        ProtocolAudit.record(
                            ProtocolAudit.Code.PAIRING_POLICY_MISMATCH,
                            detail = "画像判 $pairingPolicy（应配对），接收端不提供 /pair-setup",
                            evidence = "features=" +
                                (client.currentEndpoint.advertisedFeatures?.let { "0x${it.toString(16)}" } ?: "未知"),
                        )
                    }
                    if (attemptCancelled()) {
                        mutate { retireSession() }
                        appendLog("AIRPLAY: 当前建链已取消或退役——中止配对")
                        finishAttempt()
                        return@run
                    }
                    client.pairingTrouble?.takeIf { it.deterministic }?.let { trouble ->
                        uiHintSink?.invoke("配对失败：${trouble.advice}")
                    }
                    if (pairedKeys != null || txtNoPairing) {
                        phaseHint = "正在建立控制会话"
                        if (pairedKeys != null) appendLog("AIRPLAY: ✓ 配对完成")
                        val sessionKey = pairedKeys?.sharedSecret
                        connectBudget.enter(ConnectStage.SETUP)
                        val setup = connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.INITIAL_SETUP) {
                            client.runSetup()
                        }
                        if (setup != null) {
                            if (attemptCancelled() || currentClient !== client || !client.controlConnectionAlive) {
                                appendLog("CONNECT-DIAG: refusing retired SETUP result; no screen negotiation")
                                return@run
                            }
                            phaseHint = "正在协商画面参数"
                            connectBudget.enter(ConnectStage.FIRST_FRAME)
                            val hidProfiles = HidReportProfiles()
                            val touchGeneration = CarLifeHijack.beginTouchInput()
                            val touchContext = context.applicationContext
                            val touchSink = TouchReports.ContactSink { slot, x, y, down ->
                                TouchRouter.onContact(touchContext, slot, x, y, down, touchGeneration)
                            }
                            val eventChannelOk =
                                client.connectEventChannel(sessionKey, setup) { command ->
                                when (command["type"]) {
                                    "hidSendReport" -> {
                                        val uuid = command["uuid"]?.toString()
                                        val report = command["hidReport"] as? ByteArray ?: return@connectEventChannel
                                        val profile = hidProfiles.get(uuid, uuid?.let { setup.hidDescriptors[it] })
                                        if (profile.dispatchTouch(report, touchSink)) return@connectEventChannel

                                        if (attemptCancelled() || currentClient !== client) return@connectEventChannel
                                        val consumerUsage = profile.consumerUsage(report)
                                        if (consumerUsage != null) {
                                            val keyCode = ConsumerKeys.keyCodeFor(consumerUsage)
                                            if (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
                                                if (hidProfiles.pressVoice(uuid)) voiceKey.onHidDown("hidSendReport 0xCF")
                                            } else if (keyCode != 0) {
                                                dispatchMediaKey(keyCode)
                                                appendLog(
                                                    "EVENT: 车机媒体键 ${ConsumerKeys.nameOf(consumerUsage)}" +
                                                        "（uuid=$uuid usage=0x%02x → keyCode=$keyCode）"
                                                            .format(consumerUsage),
                                                )
                                            } else {
                                                appendLog(
                                                    "EVENT: 车机媒体键 ${ConsumerKeys.nameOf(consumerUsage)}" +
                                                        "（uuid=$uuid usage=0x%02x）无对应 Android 键，忽略"
                                                            .format(consumerUsage),
                                                )
                                            }
                                        } else if (hidProfiles.releaseVoice(uuid, profile, report)) {
                                            voiceKey.onHidUp("hidSendReport 0xCF")
                                        } else if (profile.keys == null) {
                                            appendLog("EVENT: 其他 HID 报告 uuid=$uuid bytes=${report.size}")
                                        }
                                    }

                                    "iAPSendMessage" -> {
                                        // 事件通道上的 iAP2 虚拟链路字节（车机先发 marker 开场）。
                                        // 喂给链路引擎：握手 → 触摸 HID（EA 车机控制已移除）。
                                        val params = command["params"] as? Map<*, *>
                                        val data = params?.get("data") as? ByteArray
                                        if (data == null) {
                                            appendLog("EVENT: iAPSendMessage 无 data（params=$params）")
                                        } else {
                                            client.onIapEventBytes(data)
                                        }
                                    }

                                    "requestSiri" -> {
                                        // 方向盘的语音键（2026-11-03 08:52 手机日志实测）：
                                        // 车机在事件通道发 type=requestSiri，params.siriAction =
                                        // 1 Prewarm（预热）/ 2 ButtonDown / 3 ButtonUp
                                        // —— 来自 Apple AirPlayCommon.h 的 AirPlaySiriAction。
                                        // 它**不走** 0x6802 HID 0xCF，所以 1.2.21 那条语音键
                                        // 链路在这台车上是死代码；这里才是真正的入口。
                                        val params = command["params"] as? Map<*, *>
                                        val raw = params?.get("siriAction")
                                        val action =
                                            when (raw) {
                                                is Number -> raw.toInt()
                                                else -> raw?.toString()?.trim()?.toIntOrNull()
                                            }
                                        voiceKey.onSiriAction(
                                            action,
                                            sendStopOnRelease = false,
                                        )
                                    }

                                    "forceKeyFrame" -> {
                                        // 车机解不出画面时会要 I 帧。必须立即响应：
                                        // 拖到下一个周期 I 帧（1s）车机可能一直卡在等帧状态。
                                        val forced = videoSender?.requestKeyFrame() == true
                                        appendLog(
                                            "EVENT: 车机请求关键帧（forceKeyFrame）→ " +
                                                if (forced) "请求已提交或合并，等待实际 IDR" else "当前源未就绪，请求未转交",
                                        )
                                    }

                                    "changeModes" -> {
                                        appendLog("EVENT-DIAG: changeModes request=" + command.filterKeys {
                                            it.toString() in setOf("params", "resources", "appStates", "reason")
                                        }.toString().take(800))
                                        // 车机请求资源仲裁（如用户在 MMI 上点了手机）：
                                        // 回 modesChanged 声明手机持有主屏/主音频
                                        if (!attemptCancelled() && currentClient === client) client.handleModeChange(command)
                                    }

                                    "requestUI" -> {
                                        if (!attemptCancelled() && currentClient === client) client.handleRequestUi()
                                    }
                                    else ->
                                        appendLog(
                                            // 未识别的命令必须带参数：车机的私有命令（如 requestUI）
                                            // 到底要什么，全在 params 里——只打 type 等于没打。
                                            "EVENT: 命令 type=${command["type"]} " +
                                                command.entries
                                                    .filter { it.key?.toString() != "type" }
                                                    .joinToString(" ") { (key, value) ->
                                                        "$key=" +
                                                            when (value) {
                                                                is ByteArray -> value.joinToString("") { "%02x".format(it) }
                                                                else -> value.toString().take(240)
                                                            }
                                                    }.take(600),
                                        )
                                }
                            }
                            if (!eventChannelOk) {
                                appendLog(
                                    "AIRPLAY: ⚠ 事件通道未建立——触摸/车机媒体键/资源仲裁本轮都收不到" +
                                        "（视频与音频仍可继续）",
                                )
                            }
                            // 资源声明（must）：真车对未声明资源的屏幕流 SETUP 直接 400
                            client.assertModes()
                            client.declareInputMode(setup.hidDeviceUuids)
                            val screen = connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.SCREEN_SETUP) { client.runScreenStream(sessionKey, setup.displayUuid) }
                            if (screen != null) {
                                // 地址取 client 真正连通的那个（配对期间可能被 mDNS 刷新过）：
                                // 视频数据端口与 keepAlive 都按它建 socket；IPv6 端点也算
                                // 可用地址（EndpointHosts 统一排序：IPv4 → 全局 IPv6 → 链路本地 IPv6）。
                                val host = client.activeHost ?: EndpointHosts.candidates(client.currentEndpoint.ipAddresses).firstOrNull()
                                if (host == null || attemptCancelled() || currentClient !== client) {
                                    appendLog("CONNECT-DIAG: no current screen endpoint; aborting this SETUP")
                                    return@run
                                }
                                val transport = client
                                val home = approachHome
                                val displayUuid = setup.displayUuid
                                val projectionCurrent = {
                                    !attemptCancelled() && currentClient === transport && projection.failure == null
                                }
                                fun recordStage(stage: String): RecordResult {
                                    if (!projectionCurrent() || !transport.controlConnectionAlive) return RecordResult.UNCONFIRMED
                                    return connectionTimeline.measure(io.github.shaonialife.carptocar.util.ConnectionTimeline.Stage.RECORD) {
                                        transport.record(stage)
                                    }
                                }
                                transport.onControlTerminated = { reason ->
                                    val sender = videoSender
                                    val published = projection.terminate(reason)
                                    // Closing the data socket also unblocks a cached GOP replay during attach.
                                    if (!attemptCancelled() && currentClient === transport) sender?.stop()
                                    notifyConnectionStatusChanged()
                                    // 端点可能已取得下一张 SETUP 票据。按投屏身份释放，不依赖异步重试的票据。
                                    if (published) CarLifeHijack.stop(projection)
                                    if (published) Bg.run("projection-ended") {
                                        mutate {
                                            if (sessionWanted && !connectCancelled && currentClient === transport) {
                                                retireSession()
                                                scheduleConnectRetry(reason)
                                            }
                                        }
                                    }
                                }
                                setup.keepAlivePort?.let { transport.startKeepAlive(host, it) }
                                transport.startFeedbackLoop()
                                val carCanvas = Q4HeadUnit.canvas
                                val (streamW, streamH) = carCanvas
                                val sessionTargetFps = Q4HeadUnit.MAX_FPS
                                TouchRouter.setCoordinateScale(streamW, streamH, streamW, streamH)
                                CarLifeHijack.setViewSize(streamW, streamH)
                                // 固定申请 Q4 画布。实际 SPS 尺寸仍由 CarLife 提供。
                                val hijackMode = CarLifeHijack.isEnabled(context)
                                val streamOutW: Int
                                val streamOutH: Int
                                if (hijackMode) {
                                    val (carW, carH) = CarLifeHijack.videoSize
                                    streamOutW = ((carW.coerceAtLeast(320)) / 2) * 2
                                    streamOutH = ((carH.coerceAtLeast(180)) / 2) * 2
                                } else {
                                    streamOutW = streamW
                                    streamOutH = streamH
                                }
                                appendLog("DISPLAY: Q4 ${streamW}×$streamH @${sessionTargetFps}fps，源 ${streamOutW}×$streamOutH")
                                appendLog("VIDEO: VideoConfig 画布声明 = ${VideoCanvasMode.describe()}")
                                fun startScreen(stream: AirPlayClient.ScreenStreamInfo, previous: VideoSender?): Boolean {
                                    val target = VideoSender(
                                        host = host,
                                        dataPort = stream.dataPort,
                                        frameCipher = stream.cipher,
                                        width = streamOutW,
                                        height = streamOutH,
                                        noticeSize = if (hijackMode) carCanvas else null,
                                        targetFps = sessionTargetFps,
                                        log = { line -> appendLog(line) },
                                        onRunningChanged = ::notifyConnectionStatusChanged,
                                        keepAliveWithStats = true,
                                        canvasSize = if (VideoCanvasMode.sizeFromCanvas) ({ carCanvas }) else null,
                                        viewAreaSize = if (VideoCanvasMode.writeViewport) ({ carCanvas }) else null,
                                        liveSize = if (hijackMode) ({ CarLifeHijack.videoSize }) else null,
                                        onEnded = { ended ->
                                            notifyConnectionStatusChanged()
                                            projection.screenFailed { renew ->
                                                Bg.run("screen-recovery") {
                                                    if (!projectionCurrent() || videoSender !== ended) return@run
                                                    val current = { projectionCurrent() && videoSender === ended && !transport.authenticationFailed }
                                                    CarLifeHijack.detach(ended, retainingControl = true)
                                                    val replacement = if (renew && current()) {
                                                        mutate { if (current()) phaseHint = "正在恢复画面" }
                                                        transport.recoverScreenStream(stream, sessionKey, displayUuid, current = current)
                                                    } else null
                                                    if (replacement == null || !current() || !startScreen(replacement, ended)) {
                                                        mutate {
                                                            if (projectionCurrent() && videoSender?.isRunning != true) {
                                                                ScreenDimmer.setSessionActive(false)
                                                                phaseHint = "画面已中断"
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                    )
                                    if (!mutate {
                                            if (projectionCurrent() && videoSender === previous) {
                                                videoSender = target
                                                if (hijackMode) CarLifeHijack.bindProjection(target)
                                            }
                                        } || videoSender !== target) return false
                                    if (!target.openDataPort()) {
                                        target.stop()
                                        return false
                                    }
                                    val activated = previous == null && activateScreen(
                                        controlReadyAtStart = transport.controlSessionReady,
                                        record = ::recordStage,
                                        awaitControl = {
                                            if (!transport.controlSessionReady && projectionCurrent()) phaseHint = "等待车机控制认证"
                                            transport.awaitControlSession(MIB3_CONTROL_WAIT_MS, projectionCurrent) && projectionCurrent()
                                        },
                                        assertModes = { transport.assertModes() },
                                        declareInput = { transport.declareInputMode(setup.hidDeviceUuids) },
                                    )
                                    if ((previous == null && !activated) || transport.authenticationFailed ||
                                        !transport.controlConnectionAlive || !projectionCurrent()) return false
                                    client.onResourceModesChanged = {
                                        if (projectionCurrent() &&
                                            videoSender === target && target.isRunning && client.screenRecoveryAllowed()) {
                                            target.resumeResourceHandover()
                                        }
                                    }
                                    target.onSourceIdrWritten = {
                                        if (projectionCurrent() && videoSender === target && target.isRunning) {
                                            target.onSourceIdrWritten = null
                                            projection.sourceWritten()
                                            val firstFrame = transport.markRealSourceStarted()
                                            notifyConnectionStatusChanged()
                                            if (firstFrame) {
                                                connectBudget.markStreaming()
                                                if (home != null) showApproachHome(home) {
                                                    projectionCurrent() && videoSender === target && target.isRunning
                                                }
                                            }
                                        }
                                    }
                                    target.onSourceHandover = { ticket ->
                                        appendLog("Q4-HANDOVER: queued generation=${ticket.generation} reason=${ticket.reason}; real IDR written, decode unconfirmed")
                                        Bg.run("q4-source-handover") {
                                            val alive = {
                                                projectionCurrent() &&
                                                    videoSender === target && target.isRunning && client.controlConnectionAlive
                                            }
                                            val result = runCatching {
                                                target.recoverSourceHandover(ticket, alive,
                                                    modes = { client.assertSourceScreenModes() },
                                                    record = { recordStage("source-handover") == RecordResult.ACCEPTED },
                                                    allowed = { client.screenRecoveryAllowed() })
                                            }
                                            appendLog("Q4-HANDOVER: generation=${ticket.generation} result=${result.getOrNull() ?: "FAILED:${result.exceptionOrNull()?.javaClass?.simpleName}"}; activation response is not decoder confirmation")
                                        }
                                    }
                                    // 手机休眠也消耗画面时效，不能在恢复调度时补发休眠前的积压。
                                    if (!projectionCurrent() || videoSender !== target ||
                                        !target.startPassthrough(android.os.SystemClock::elapsedRealtimeNanos)) {
                                        target.stop()
                                        return false
                                    }
                                    if (previous == null) {
                                        screenOwner = transport
                                        phaseHint = null
                                    }
                                    // 蓝牙交接归属整个 SETUP。仅换屏时不重复登记，晚到源按当时的发送器核对。
                                    if (activated) {
                                        transport.disableBluetoothAfterActivation(
                                            setup = setup,
                                            recordSucceeded = activated,
                                            source = { videoSender?.let(CarLifeHijack::bluetoothHandoffSource) },
                                            workCurrent = projectionCurrent,
                                            beforeSend = {
                                                BtSessionGate.links.activeToken()?.let { owner ->
                                                    BtSessionGate.expectBluetoothHandoff(owner) {
                                                        projectionCurrent() && transport.bluetoothDisableAccepted(setup) &&
                                                            transport.controlSessionReady
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    return mutate {
                                        if (projectionCurrent() && videoSender === target && target.isRunning) {
                                            projectionEstablished = true
                                            ScreenDimmer.setSessionActive(true)
                                            if (previous != null) attachCarLife()
                                        }
                                    } && projectionCurrent()
                                }
                                if (!startScreen(screen, null)) {
                                    projection.terminate("screen-start-failed")
                                    return@run
                                }
                                // 主音频失败保留 CarPlay 控制和提示图，禁止启动本机 CarLife。
                                //
                                // **等隧道控制会话（MFi）就绪再 SETUP**（2026-11-06 实车）：
                                // 抢在 MFi 前发，车机要 5097ms 才回应，同期 MFi 20B/32B 挑战
                                // 连续静默，控制会话晚 6 秒才起来，6011 同步包还被 ICMP 拒。
                                // 同源项目在 CL39 上就是「控制会话就绪——允许音频 SETUP」之后
                                // 才发，往返只有 172ms。等不到也不拆链：照常发，超时兜底。
                                val controlReady = sessionKey != null && client.awaitControlSession(AUDIO_CONTROL_SESSION_WAIT_MS, projectionCurrent)
                                if (!projectionCurrent() || !transport.controlConnectionAlive || transport.authenticationFailed) return@run
                                if (sessionKey != null) {
                                    appendLog(
                                        if (controlReady) {
                                            "AUDIO: 控制会话已就绪——开始音频 SETUP（不再抢在 MFi 前）"
                                        } else {
                                            "AUDIO: 等控制会话就绪超时（${AUDIO_CONTROL_SESSION_WAIT_MS}ms）" +
                                                "——照常音频 SETUP（不拆链）"
                                        },
                                    )
                                }
                                val audioStarted = startAudioChannel(context, client, sessionKey, host)
                                if (!audioStarted) client.navigationUnavailableReason = "主音频未启动"
                                if (audioStarted && currentClient === client) {
                                    val navigationLease = audioEpoch.capture(client)
                                    val alternate = if (navigationLease != null && sessionKey != null) {
                                        client.setupQ4AlternateAudio(sessionKey)
                                    } else {
                                        null
                                    }
                                    // P3873 可以在追加 SETUP 时启动接收线程，车内出声仍涉及平台路由。
                                    // 沿用已验证的追加激活顺序，保持 101 在 RECORD 成功之后启动。
                                    appendLog("AUDIO: 音频流已加入——补发 RECORD 激活（流后加入会话）")
                                    val recorded = recordStage("audio-added") == RecordResult.ACCEPTED
                                    audioRecorded = recorded
                                    appendLog("ALT-AUDIO-PROBE: SETUP accepted=${alternate != null}, RECORD accepted=$recorded")
                                    if (!recorded && alternate != null) client.navigationUnavailableReason = "导航 RECORD 未通过"
                                    if (recorded && alternate != null && navigationLease != null) {
                                        audioEpoch.commit(navigationLease) {
                                            val ducking = client.navigationPromptDucking(alternate.latencyMs)
                                            navigationAudioSender = NavigationAudioSender(host, alternate, ::appendLog, ducking).also { it.start() }
                                        }
                                    }
                                }
                            } else {
                                // 屏幕流 SETUP 失败：会话已经死了，但旧实现到这里什么都不说，
                                // 日志只剩一行「本轮小结」——用户看到的却是「连上了又断」。
                                appendLog(
                                    "AIRPLAY: 主屏流 SETUP 失败——本轮不会有画面（事件口" +
                                        (if (eventChannelOk) "已连上" else "不通") +
                                        "）",
                                )
                                phaseHint = ConnectionText.VIDEO_FAILED
                                uiHintSink?.invoke(ConnectionText.VIDEO_FAILED)
                                runCatching { client.close() }
                            }
                        } else {
                            // 会话级 SETUP 被拒（典型：接收端按设备过滤回 403，见
                            // AirPlayClient.runSetup 的 deviceID 说明）。主动关闭控制通道：
                            // 否则接收端要等约 45s 视频超时才拆 BT 链路，用户只看到
                            // 「连上之后自动断开」，无从判断是会话建立失败。
                            phaseHint = ConnectionText.SESSION_FAILED
                            appendLog("AIRPLAY: 会话建立失败——主动关闭控制通道，本轮结束")
                            uiHintSink?.invoke(ConnectionText.SESSION_FAILED)
                            runCatching { client.close() }
                        }
                    }
                } catch (error: Throwable) {
                    // 配对线程任何异常都不能留下「已有会话在处理中」的卡死状态
                    appendLog("AIRPLAY: 配对线程异常 - ${error.message ?: error.javaClass.simpleName}")
                } finally {
                    if (!work.isCurrent || !setup.isCurrent) {
                        appendLog("FLOW-DIAG: $flowScope event=SETUP_EXIT retired=true; successor state omitted")
                    }
                    work.runIfCurrent {
                        setup.runIfCurrent {
                            appendLog("FLOW-DIAG: $flowScope event=SETUP_EXIT retired=false cancelled=$connectCancelled " +
                                "controlAlive=${currentClient?.controlConnectionAlive == true} controlReady=${currentClient?.controlSessionReady == true} " +
                                    "videoRunning=${videoSender?.isRunning == true} carLifeStreaming=${CarLifeHijack.isStreaming} failure=${projection.failure}")
                            val active = currentClient
                            val linked = projection.publish(
                                controlAlive = active?.controlConnectionAlive == true,
                                screenStarted = active != null && active === screenOwner,
                            )
                            if (linked) {
                                // Transport is ready. Actual source delivery is tracked independently.
                                SessionTrace.markLinked()
                                attachCarLife()
                            } else {
                                if (active != null || videoSender != null) retireSession()
                            }
                            if (!linked) {
                                connectBudget.end(
                                    cause = phaseHint ?: "",
                                    keywords = "SETUP / /info / 配对 / 事件通道",
                                )
                            } else {
                                appendLog(connectBudget.summary())
                            }
                            finishAttempt()
                            if (!linked) {
                                BtSessionGate.sessionActive = false
                                // 收尾竞态：晚到 0x4301 若恰好在「配对已失败、互斥尚未释放」的
                                // 窗口内到达，会被暂存但没人消费。此处补投一次——车机等 15s
                                // 无人连入就拆链，错过这一投就是整轮失败（2026-10-18 分析）。
                                val pending = pendingEndpointUpdate
                                if (pending != null && !attemptCancelled()) {
                                    pendingEndpointUpdate = null
                                    appendLog(">>> 收尾时发现暂存的晚到 0x4301——立即按新端点重走一轮")
                                    Bg.run("late-endpoint-retry") {
                                        onCarPlayEndpoint(pending, "0x4301 晚到（本轮收尾补投）", work)
                                    }
                                } else {
                                    if (!wifiLinkLost) scheduleConnectRetry("本轮未建立会话")
                                }
                            } else {
                                // 起来了：重试计数归零，下次断链重新从 3s 起算
                                // Starting video alone must not replenish the MFi failure budget.
                                // A late successful response also resets it through the owner-scoped callback.
                                if (currentClient?.controlSessionReady == true) {
                                    rememberConnectedWifi(context, endpoint, memoryTarget)
                                    connectRetry.reset()
                                }
                            }
                        }
                    }
                }
            }
        }
        // 已绑定过网络（autoJoinCarWifi 刚绑好并重注册过）就不要再走一遍加入流程：
        // WifiCarPlayConnector 内部先 release() → bindProcessToNetwork(null)，
        // 会把刚注册好的 ctrl mDNS 广播打断，再等系统重建绑定。
        val wifiConfig =
            Iap2SenderSession.WifiConfiguration(
                endpoint.ssid,
                endpoint.passphrase,
                endpoint.channel,
                endpoint.securityType,
            )
        // 被动断开后的自动重绑要的是「完整凭据」，而 0x4301 里就有一份（BMW iD9 /
        // 通用车机根本不发 0x5703，AP 信息只走这条路）。旧实现只在 onWifiCredentials
        // 里记 lastCarWifi —— 这类车型上 onCarWifiLost 永远走「没凭据，只能提示」，
        // 1.2.10 加的自动重绑对它们等于不存在（只有 0x5703 车型才生效）。
        if (!mutate { lastCarWifi = wifiConfig }) return
        if (carWifiReady(endpoint.ssid)) {
            appendLog(">>> [$source] 已绑定车机热点 ${endpoint.ssid}，跳过重复绑定")
            continueWithNetwork(true)
        } else {
            // 端点先于 0x5703 到达（或上一轮换网失败）：同样走应用专属网络。
            // 不能再用「按 TRANSPORT_WIFI 盲绑当前任意 WiFi」——切网途中会绑到旧网络，
            // AirPlay 必然连不上，且会把无互联网热点留在系统默认网络里。
            connectBudget.enter(ConnectStage.WIFI)
            Bg.run("wifi-join-on-endpoint") {
                if (attemptCancelled()) return@run
                while (!attemptCancelled()) {
                    when (joinCarWifiSpecifier(wifiConfig, work = setup)) {
                        is WifiCarPlayConnector.JoinResult.Joined -> {
                            continueWithNetwork(true)
                            return@run
                        }

                        WifiCarPlayConnector.JoinResult.Unsupported -> {
                            // WEP 等无法用 specifier 表达：等用户在系统 WLAN 里连上后绑定
                            offerManualWifi(wifiConfig, setup, true)
                            waitForManualWifiThenContinue(wifiConfig, setup) { bound ->
                                continueWithNetwork(bound)
                            }
                            return@run
                        }

                        WifiCarPlayConnector.JoinResult.Unavailable -> {
                            // 复用、请求宽限与建议兜底均在同一入网门禁内；仅额外重试一次。
                            retryJoinCarWifiOnce(wifiConfig, setup, true)
                            if (carWifiReady(wifiConfig.ssid)) {
                                continueWithNetwork(true)
                            } else {
                                // If this was a backoff attempt, preserve its remaining budget.
                                finishAttempt(if (retryTicket?.attempt != null) "未能绑定车机热点" else null)
                            }
                            return@run
                        }
                    }
                }
                finishAttempt()
            }
        }
    }

    /** specifier 不可用时的手动兜底：轮询系统 WLAN 是否连上目标热点，而后绑定。 */
    private fun waitForManualWifiThenContinue(
        wifi: Iap2SenderSession.WifiConfiguration,
        work: WorkEpoch.Ticket,
        fromSetup: Boolean = true,
        onBound: (Boolean) -> Unit,
    ) {
        val cancelled = {
            connectCancelled || !work.isCurrent || hasActiveTransport() ||
                (!fromSetup && (sessionStarting.get() || projectionEstablished || lastCarWifi?.let { sameWifi(it, wifi) } != true))
        }
        if (cancelled()) return
        val deadline = android.os.SystemClock.uptimeMillis() + CAR_WIFI_BIND_WAIT_MS
        phaseHint = "等待连接车机热点"
        while (android.os.SystemClock.uptimeMillis() < deadline && !cancelled()) {
            if (carWifiReady(wifi.ssid) || currentWifiStatus().second == wifi.ssid) {
                if (cancelled()) return
                onBound(bindCarWifiAndRegister(wifi.ssid, work))
                return
            }
            sleepQuietly(1_000)
            if (Thread.currentThread().isInterrupted) break
        }
        if (cancelled()) return
        appendLog("WIFI: 等待系统关联目标热点超时")
        onBound(false)
    }
}
