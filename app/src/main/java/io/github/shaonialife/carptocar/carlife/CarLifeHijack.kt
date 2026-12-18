package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.ProjectionAttempt
import io.github.shaonialife.carptocar.Q4HeadUnit
import io.github.shaonialife.carptocar.bt.TargetDevicePrefs

import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.util.ConnectionResources

import android.content.Context
import io.github.shaonialife.carptocar.media.MediaSessionsState
import io.github.shaonialife.carptocar.video.FirstFramePolicy
import io.github.shaonialife.carptocar.video.VideoSender
import java.util.concurrent.atomic.AtomicBoolean

/** A watch belongs to one screen and one CarLife connection. Cached playback counts as delivery. */
internal class FirstFrameWatch(
    private val screen: Any,
    private val source: Any,
    private val received: Long,
    private val delivered: Long,
) {
    fun needsKeyFrame(sender: Any?, client: Any?, frameSeq: Long, framesDelivered: Long): Boolean =
        sender === screen && client === source && frameSeq > received && framesDelivered == delivered
}

/**
 * Q4 本机 CarLife 只在本轮 CarPlay 投屏就绪后接管。仅换屏期间缓存最近一个 GOP。
 */
object CarLifeHijack {

    private const val PREFS = "settings"

    /** 向 CarLife 引擎申请的编码帧率（60 = 跟手，30 = 省电）。 */
    private const val KEY_FPS = "carlife_fps"
    /**
     * 目标编码帧率。
     *
     * 实测结论（0.2.7）：CarLife 引擎把视频源钉在 20fps（50ms 定时器），98316 改到 30 反而
     * 掉到 15.4fps——33ms 轮询去取 50ms 才来一帧的源，拍频成 66ms。
     *
     * 0.2.9 方案 A 实测：把 98311 声明的 fps 直接拉到 60，看手机引擎回显的
     * `MD_VIDEO_ENC_INIT` 是否跟着变、以及实际推流帧率有没有提升。若引擎仍回 20，
     * 说明 98311 的 fps 确实只是回显、采集线程钉死 20，此路不通。
     *
     * 2026-10-25 结论：20fps 的根在**荣耀虚拟屏 `renderFrameRate`**，而它可由用户在
     * 「荣耀车联 → 设置 → 投屏显示设置 → 帧率」里选 60（默认档才是 20）。
     * 也就是说申请 60 不会被引擎/虚拟屏卡住，用户改完设置后实测就到 ~60fps。
     * 98316 那条「30 反而掉到 15.4fps」的老结论只对 20fps 源成立，源变 60 后不再适用，
     * 所以不要去动 98316，保持申请 60 即可。
     */
    private const val DEFAULT_FPS = 60

    /** 98386 连接类型（5=WiFi；1~4 为 USB 等其它档位，用于试更高编码档）。 */
    private const val KEY_CONNECT_TYPE = "carlife_connect_type"

    /** 逗号分隔的帧率变更命令候选 id，用于实测反推协议命令号。 */
    private const val KEY_PROBE_IDS = "fps_probe_ids"
    private const val DEFAULT_CONNECT_TYPE = 5

    /**
     * CONNECT_TYPE 探测开关（默认开）。
     *
     * 只影响「引擎把申请尺寸降档」的场景：首轮确认值等于申请值时探测当场结束，
     * 正常车机完全无感。降档时才会轮换 1~8 去撞档位表，一轮会话内跑完。
     */
    private const val KEY_CONNECT_TYPE_PROBE = "carlife_connect_type_probe"

    /** 上次探测结论（一行汇总），便于事后查看而不必翻日志。 */
    private const val KEY_CONNECT_TYPE_PROBE_RESULT = "carlife_connect_type_probe_result"

    /** 首轮始终先发 98386 再发 98311，开关只选择本地等待节奏。 */
    private const val KEY_ORDERED_INIT = "carlife_ordered_init"

    /** 会话稳定后是否补发 98386 和 98311。实际编码尺寸仍以 SPS 为准。 */
    private const val KEY_SETTLE_REINIT = "carlife_settle_reinit"

    /**
     * 一次性迁移标记 v1（历史）：曾把劫持对老安装强制开启一次。
     *
     * 2026-10-24 方向变更后被 v2 取代：v2 把被 v1 强开的劫持一次性关回去，
     * 默认画面来源回归 CarPToCarL 自绘桌面。
     */
    private const val KEY_MIGRATED_ON = "carlife_hijack_default_on_v1"

    /** 一次性迁移标记 v2：劫持回归 opt-in，默认关闭（只执行一次）。 */
    private const val KEY_MIGRATED_OFF_V2 = "carlife_hijack_default_off_v2"

    /**
     * 一次性迁移标记 v3：劫持回归默认开启（只执行一次）。
     *
     * 2026-10-24 起画面唯一来源就是「本地劫持原生 CarLife」（自绘桌面已移除），
     * 关着劫持 = 永远黑屏，所以默认改回开启。老安装若被 v2 关掉过，这里一次性打开。
     */

    /** 画面停摆检查间隔 / 判定阈值（毫秒）。 */
    private const val STALL_POLL_MILLIS = 2_000L
    private const val STALL_LOG_MILLIS = 8_000L

    private val running = AtomicBoolean(false)

    /**
     * 向 CarLife 引擎申请的编码帧率（98311 的 fps 字段 + 98316 帧率变更）。
     *
     * 初值取 [DEFAULT_FPS]（60）；[start] 时用偏好 `carlife_fps` 覆盖并 clamp 到 3..60。
     * 这只是「申请值」：实际出多少帧由荣耀虚拟屏的 `renderFrameRate` 决定。该值默认 20，
     * 但**用户可在手机端「荣耀车联 → 设置 → 投屏显示设置 → 帧率」改成 30 / 60 帧**
     * （2026-10-25 实测：选 60 后引擎确实吐 ~60fps）。所以这里申请 60 是对的，
     * 别为了「和虚拟屏一致」把它改成 20。
     */
    @Volatile
    private var requestedFps = DEFAULT_FPS

    /** 98386 里的 CONNECT_TYPE（默认 5=WiFi，可在偏好 carlife_connect_type 里改）。 */
    @Volatile
    private var connectType = 5

    /** 是否启用 CONNECT_TYPE 探测（偏好 `carlife_connect_type_probe`，默认关）。 */
    @Volatile
    private var connectTypeProbe = false

    /** 首轮初始化是否先等 98386 确认（偏好 `carlife_ordered_init`，默认开）。 */
    @Volatile
    private var orderedInit = true

    /**
     * 首帧之后是否补一次编码初始化（偏好 `carlife_settle_reinit`，默认关）。
     *
     * 13:53 实测：补的那条 98311 被引擎 1ms 内原样回显（1412x656@20），**没有重建**——
     * 引擎有活编码器时同样不认这个尺寸。留着只为复盘，默认关，别让它白掉几帧。
     */
    @Volatile
    private var settleReinit = false

    /** 帧率变更命令的候选 id（可由偏好覆盖）。 */
    private var probeIds: IntArray = CarLifeProtocol.FRAME_RATE_PROBE_IDS

    @Volatile
    private var client: CarLifeHuClient? = null
        set(value) {
            synchronized(touchLock) {
                resetTouchStateLocked()
                field = value
            }
            onNavigationChanged()
        }

    // 只采样当前 HU。握手期间已开始的导航在接入时同步，断开时一并释放。
    internal val navigationActive: Boolean get() = client?.navigationActive == true
    @Volatile internal var onNavigationChanged: () -> Unit = {}

    /** 当前会话的视频通道；为 null 时收到的帧只进 GOP 缓存。 */
    @Volatile
    private var sender: VideoSender? = null
    private val projectionOwner = ProjectionOwner<VideoSender>()

    /** 当前合并音频输出；生命周期线程更新，数据线程读取。 */
    @Volatile
    private var audioSink: CarLifeAudioSink? = null

    /** 最近一条 CarLife 媒体信息（0x10035，歌名/歌手/封面）。供 iAP2 0x5001 转发。 */
    @Volatile
    var latestMediaInfo: CarLifeMediaInfo? = null
        private set
    @Volatile private var nowPlayingState: CarLifeNowPlayingState? = null

    internal fun fallbackNowPlaying(includeArtwork: Boolean = true): io.github.shaonialife.carptocar.iap2.CarPlayNowPlaying? {
        val (info, value) = nowPlayingState?.snapshot() ?: return null
        return if (includeArtwork) value.copy(artworkSource = artworkFor(info)) else value.copy(artworkSource = null)
    }

    /** 媒体信息变化监听（歌名/歌手变化时触发）。 */
    private val mediaInfoListeners = java.util.concurrent.CopyOnWriteArrayList<(CarLifeMediaInfo) -> Unit>()

    fun addMediaInfoListener(listener: (CarLifeMediaInfo) -> Unit) {
        mediaInfoListeners.add(listener)
    }

    fun removeMediaInfoListener(listener: (CarLifeMediaInfo) -> Unit) {
        mediaInfoListeners.remove(listener)
    }

    /** Only control the source player. Never classify or discard samples in the merged audio stream. */
    fun handleMediaKey(keyCode: Int, fallback: () -> Unit): Boolean {
        if (!CarLifeMediaCommands.accepts(keyCode)) return false
        val hu = client?.takeIf { it.isRunning } ?: return false
        val queued = CarLifeMediaCommands.enqueue(
            isCurrent = { client === hu && hu.isRunning },
            onRetired = { logSink?.invoke("MEDIA-CONTROL: key=$keyCode skipped=source-retired") },
        ) {
            val liveState = runCatching { MediaSessionsState.activeController?.playbackState?.state }.getOrNull()
            val playing = when (liveState) {
                android.media.session.PlaybackState.STATE_PLAYING -> true
                android.media.session.PlaybackState.STATE_PAUSED, android.media.session.PlaybackState.STATE_STOPPED -> false
                else -> MediaSessionsState.nowPlaying?.playing
                    ?: (nowPlayingState?.snapshot()?.second?.status == io.github.shaonialife.carptocar.iap2.Iap2NowPlaying.STATUS_PLAYING)
            }
            val result = CarLifeMediaCommands.dispatch(keyCode, playing,
                session = { key ->
                    val action = MediaSessionsState.transportActionFor(key)
                    client === hu && hu.isRunning && action >= 0 && MediaSessionsState.dispatchTransport(action)
                },
                enqueueHardKey = { key -> client === hu && hu.enqueueHardKey(key) },
                pauseMedia = { client === hu && hu.isRunning && hu.sendPauseMedia() },
            ) ?: return@enqueue
            logSink?.invoke("MEDIA-CONTROL: command=${if (result.play) "play" else "pause"} session=${result.sessionSent} " +
                "hardKeyQueued=${result.hardKeyQueued} pauseCommandWritten=${result.pauseSent}")
            if (!result.submitted && client === hu) {
                logSink?.invoke("MEDIA-CONTROL: key=$keyCode submission=failed fallback=system")
                fallback()
            }
        }
        if (!queued) logSink?.invoke("MEDIA-CONTROL: key=$keyCode queue=full fallback=system")
        return queued
    }

    private fun scopedPlaybackSnapshot(): CarLifePlaybackSnapshot? = runCatching {
        if (!MediaSessionsState.accessGranted || sender?.isRunning != true) return null
        val controller = MediaSessionsState.activeController ?: return null
        val info = latestMediaInfo
        val title = controller.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
        val matches = info != null && info.song.isNotBlank() && info.song.trim().equals(title?.trim(), ignoreCase = true)
        val state = controller.playbackState
        val playing = when (state?.state) {
            android.media.session.PlaybackState.STATE_PLAYING -> true
            android.media.session.PlaybackState.STATE_PAUSED, android.media.session.PlaybackState.STATE_STOPPED -> false
            else -> null
        }
        val now = android.os.SystemClock.uptimeMillis()
        val changed = state?.lastPositionUpdateTime?.takeIf { it > 0 }?.let {
            now - (android.os.SystemClock.elapsedRealtime() - it).coerceAtLeast(0)
        } ?: Long.MIN_VALUE
        CarLifePlaybackSnapshot(playing, now, changed, matches, controller.packageName)
    }.getOrNull()

    /** 会话日志出口（开始接管时注入）。 */
    @Volatile
    private var logSink: ((String) -> Unit)? = null

    // 生命周期操作按 this → touchLock → 发送队列加锁；输入不取 this，不等待 attach 回放。
    // touchLock 内仅更新手势、客户端及视图尺寸，或把指令交给队列。写出与回调在锁外。
    private val touchLock = Any()
    private val touchState = TouchPressState()
    private var viewW = 0
    private var viewH = 0

    // ---- 双指（HID 槽 1）----
    //
    // 单点消息 0x68002/3/4 的负载是 CarlifeTouchSinglePoint{x,y}，没有指针概念，
    // 第二根手指无从表达。旧实现直接 `if (slot != 0) return true` 把它吞掉，
    // 所以双指缩放完全没反应。双指手势改走复合动作 0x68001
    // （负载 CarlifeTouchAction{action,x,y}，action 是原始 MotionEvent 动作码，
    // 指针索引在高字节），单指仍走已验证的单点通道，互不影响。

    /** 槽 1 是否按住。 */
    private var slot1Down = false

    /** 槽 1 最近坐标（视频域）。 */
    private var slot1X = 0
    private var slot1Y = 0

    /** 切到复合动作后，即使第二指先抬起也保留到整笔结束。 */
    private var multiActive = false

    /** 按下点（视频坐标），用于短促点击的坐标回吸。 */
    private var downX = 0
    private var downY = 0

    /** 本次按下的起始时刻（点击判定用）。 */
    private var tapStartedAt = 0L


    /** 未开启音频通道时被丢弃的 PCM 累计字节（限频提示）。 */
    private var audioDroppedBytes = 0L
    private var lastAudioDropLog = 0L

    private val gopLock = Any()
    private val gop = CarLifeVideoGop()
    private var waitingForPicture: CarLifeHuClient.FrameKind? = null
    @Volatile private var activeSourceIdentity: CarLifeSourceEvidence? = null
        set(value) = synchronized(gopLock) {
            if (field !== value) {
                resetVideoInputLocked()
                field = value
            }
        }

    private fun resetVideoInputLocked() {
        gop.clear()
        waitingForPicture = null
        sender?.resetSourceQueue()
        hasDeliveredVideo = false
        stallSince = 0L
    }

    internal enum class Phase { IDLE, WAITING, NEGOTIATING, WAITING_VIDEO, STREAMING }
    internal enum class RecoveryHint { AUTO_OPEN_OFF, RETURN_TO_APP, STILL_WAITING, OPEN_MANUALLY, RETRY_AVAILABLE }

    // WAITING 也可能是握手失败后的重拨。只有尚未接通过控制端口的启动流程能提供恢复入口。
    private var waitingGate: CarLifeLaunchGate? = null
    @Volatile internal var recoveryHint: RecoveryHint? = null
        private set
    @Volatile internal var manualLaunchTicket: Any? = null
        private set

    /** 仅在接管锁内发布，通知和界面读取快照，无需等待接管线程。 */
    private fun updateRecovery(gate: CarLifeLaunchGate?) {
        val hint = gate?.recoveryHint()
        if (waitingGate === gate && recoveryHint == hint) return
        waitingGate = gate
        manualLaunchTicket = if (hint == RecoveryHint.RETRY_AVAILABLE) Any() else null
        if (recoveryHint == hint) return
        recoveryHint = hint
        SessionController.notifyConnectionStatusChanged()
    }

    @Synchronized
    internal fun requestManualLaunch(ticket: Any): Boolean {
        val gate = waitingGate ?: return false
        if (ticket !== manualLaunchTicket || !gate.requestManualLaunch()) return false
        updateRecovery(gate)
        return true
    }

    @Synchronized
    internal fun onAppBackgrounded() {
        val gate = waitingGate ?: return
        if (gate.withdrawManual()) updateRecovery(gate)
    }

    @Synchronized
    internal fun onAutoOpenChanged() {
        val gate = waitingGate ?: return
        gate.withdrawQueued()
        updateRecovery(gate)
    }

    private fun clearLaunchRequests() {
        waitingGate?.withdrawQueued()
        updateRecovery(null)
    }

    @Volatile private var negotiating = false
    /** 仅描述手机侧进度。首次本地写出另计，车机解码仍需实车确认。 */
    internal val phase: Phase
        get() = when {
            !running.get() -> Phase.IDLE
            negotiating -> Phase.NEGOTIATING
            client?.isRunning != true -> Phase.WAITING
            activeSourceIdentity?.hasPicture != true -> Phase.WAITING_VIDEO
            else -> Phase.STREAMING
        }

    val isStreaming: Boolean get() = phase == Phase.STREAMING

    internal fun bluetoothHandoffSource(owner: VideoSender): (() -> Boolean)? {
        val hu = client ?: return null
        val source = activeSourceIdentity ?: return null
        return source.lease {
            running.get() && client === hu && hu.isRunning && activeSourceIdentity === source &&
                sender === owner && owner.isRunning && projectionOwner.isCurrent(owner)
        }
    }

    /** 当前接管会话的源端数据。 */
    internal fun outputStatus(): CarLifeHuClient.OutputStatus? {
        val source = client?.takeIf { running.get() && it.isRunning } ?: return null
        return source.outputStatus().takeIf { client === source && source.isRunning && running.get() }
    }

    @Volatile private var mediaPrompt = MediaQualityPrompt()

    internal fun mediaQualityOffer(muted: Boolean): MediaQualityPrompt.Offer? {
        val source = activeSourceIdentity ?: return null
        val output = outputStatus()
        return mediaPrompt.offer(source, output, muted).takeIf { activeSourceIdentity === source }
    }

    @Synchronized
    internal fun answerMediaQuality(shown: MediaQualityPrompt.Offer, reconnect: Boolean): Boolean {
        if (warmScope.isClosed || SessionController.connectCancelled) return false
        return mediaPrompt.answer(shown, mediaQualityOffer(muted = false), reconnect)
    }

    /** 本地写入视频通道的帧数。 */
    @Volatile
    var framesDelivered: Long = 0
        private set

    @Volatile internal var hasDeliveredVideo = false
        private set(value) {
            if (field == value) return
            field = value
            io.github.shaonialife.carptocar.SessionController.notifyConnectionStatusChanged()
        }
    private var deliverWindowStart = 0L
    private var deliverWindowFrames = 0
    private var deliverWindowBytes = 0
    private val receivedPictures = ReceivedPictures()

    /** 本次停摆的起点（0 = 当前没在停摆）。用于「只记一次 + 恢复时报时长」。 */
    @Volatile
    private var stallSince = 0L

    /** 只计当前 CarLife 源的非空输入。 */
    @Volatile
    private var frameSeq = 0L

    /** 车机通道是否已接上（画面正在直通）。 */
    val isAttached: Boolean get() = sender != null

    /** 劫持是否活跃（兼容旧调用点：触摸路由据此切换目标）。 */
    val isActive: Boolean get() = running.get() && client?.isRunning == true

    /**
     * 车机语音键 → CarLife 硬键（0x68008）。
     *
     * [keycode] 取 [CarLifeProtocol.HardKey.VR_START]（起识别）或
     * [CarLifeProtocol.HardKey.VR_STOP]（长按松手时收尾），由触摸通道写出。
     */
    fun sendVoiceKey(keycode: Int = CarLifeProtocol.HardKey.VR_START): Boolean =
        client?.enqueueHardKey(keycode) ?: false

    /** Negotiated encoder size; decoder config prefers each access unit's SPS. */
    val videoSize: Pair<Int, Int>
        get() = client?.negotiatedSize ?: (1280 to 720)


    /**
     * 码流**实际**分辨率（SPS 解析值）；还没解析到 SPS 时返回 null。
     *
     * 与 [videoSize] 的区别：那是「跟引擎谈定的档位」，引擎可能按白名单降档编码
     * （申请 1412×654 实编 1280×720，2026-10-29 日志实证）。界面要显示「真实在推
     * 多少」，必须用这个；没确认就返回 null，绝不能拿协商值冒充实际值。
     */
    val actualStreamSize: Pair<Int, Int>?
        get() = client?.let { if (it.videoSizeConfirmed) it.videoSize else null }

    /** Q4 始终启用本地 CarLife 接管，忽略历史设置。 */
    @Suppress("UNUSED_PARAMETER")
    fun isEnabled(context: Context): Boolean = true

    private var projection: ProjectionAttempt? = null

    /** 同轮换屏复用工作线程。失效检查只读票据和链路状态，不反向取得建链工作锁。 */
    @Synchronized
    internal fun startAndAttach(
        context: Context,
        owner: ProjectionAttempt,
        target: VideoSender,
        current: () -> Boolean,
        onStopped: () -> Unit,
        log: (String) -> Unit,
    ) {
        if (!current() || !target.isRunning || !projectionOwner.isCurrent(target)) return
        if (!running.get()) {
            projection = owner
            startWorker(context, owner, current, onStopped, log)
        }
        if (projection === owner && current()) attach(target, log)
    }

    private fun startWorker(
        context: Context,
        owner: ProjectionAttempt,
        current: () -> Boolean,
        onStopped: () -> Unit,
        log: (String) -> Unit,
    ) {
        running.set(true)
        val scope = ConnectionResources()
        warmScope = scope
        artworkRepository = io.github.shaonialife.carptocar.media.ArtworkRepository(log = log).also { scope.own(it) }
        mediaArtworkEncodingCache = io.github.shaonialife.carptocar.media.ArtworkEncodingCache()
        logSink = log
        val app = context.applicationContext
        val (canvasWidth, canvasHeight) = Q4HeadUnit.canvas
        log("CARLIFE: Q4 固定申请画布 $canvasWidth×$canvasHeight（含重连）")
        requestedFps = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_FPS, DEFAULT_FPS)
            .coerceIn(3, 60)
        connectType = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_CONNECT_TYPE, DEFAULT_CONNECT_TYPE)
            .coerceIn(1, 8)
        connectTypeProbe = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONNECT_TYPE_PROBE, false)
        if (connectTypeProbe) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_CONNECT_TYPE_PROBE_RESULT, null)
                ?.let { log("CARLIFE: 上次 CONNECT_TYPE 探测结论：$it") }
        }
        orderedInit = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ORDERED_INIT, true)
        settleReinit = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SETTLE_REINIT, false)
        probeIds = context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROBE_IDS, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.toIntArray()
            ?.takeIf { it.isNotEmpty() }
            ?: CarLifeProtocol.FRAME_RATE_PROBE_IDS

        val prompt = MediaQualityPrompt()
        mediaPrompt = prompt
        scope.start("carlife-hijack") {
            try {
                workerLoop(scope, app, prompt, current)
            } finally {
                if (!scope.isClosed) {
                    stop(owner)
                    onStopped() // 释放接管锁后才允许复核连接、SETUP 票据。
                }
            }
        }
        startStallWatchdog(scope)
    }

    /** 接屏时一次移交最新可解码的 GOP。缓存和实时输入共用队列，网络写入不占用交接锁。 */
    private fun attach(videoSender: VideoSender, log: (String) -> Unit) {
        if (!running.get() || !videoSender.isRunning || !projectionOwner.isCurrent(videoSender)) {
            log("CONNECT-DIAG: skipped attachment of ended or retired video owner")
            return
        }
        val attachAt = android.os.SystemClock.uptimeMillis()
        val attachSource = client
        val attachIdentity = activeSourceIdentity
        val deliveredBeforeAttach = framesDelivered
        logSink = log
        videoSender.sourceKeyFrameRequest = { _, current, complete ->
            val keyFrameSource = client
            val keyFrameScope = warmScope
            val alive = { current() && !keyFrameScope.isClosed && client === keyFrameSource &&
                sender === videoSender && projectionOwner.isCurrent(videoSender) && keyFrameSource?.isRunning == true }
            if (keyFrameSource == null || !alive()) false else {
                keyFrameScope.start("carlife-request-idr") {
                    val ok = runCatching { if (alive()) keyFrameSource.requestSourceKeyFrame(alive) else false }.getOrDefault(false)
                    complete(ok)
                } != null
            }
        }
        if (!running.get() || !videoSender.isRunning || !projectionOwner.isCurrent(videoSender)) return
        val receivedBeforeLive = frameSeq
        val cachedFrames: Int
        val cachedBytes: Int
        val sameSource: Boolean
        val gopAgeMs: Long
        val pictureAgeMs: Long
        val replay: Boolean
        synchronized(gopLock) {
            val now = android.os.SystemClock.elapsedRealtime()
            cachedFrames = gop.frames.size
            cachedBytes = gop.bytes
            sameSource = attachIdentity != null && gop.source === attachIdentity && attachSource?.isRunning == true
            gopAgeMs = now - gop.firstAt
            pictureAgeMs = now - gop.lastAt
            sender = videoSender
            replay = FirstFramePolicy.shouldReplay(
                firstFrameIsConfiguredIdr = cachedFrames > 0,
                sameSource = sameSource,
                latestPictureAgeMs = pictureAgeMs,
                gopAgeMs = gopAgeMs,
            ) && videoSender.enqueueSourceGop(gop.frames, pictureAgeMs) { size ->
                if (sender === videoSender && running.get() && activeSourceIdentity === attachIdentity && attachIdentity?.hasPicture == true) {
                    noteDelivered(size)
                }
            }
            gop.clear()
            // 首次接管由下方 HU 采用后的 onSourceRestart 登记交接；锁内不等待提示图写入。
        }
        runCatching { log("PATH-DIAG: videoAttach cachedFrames=$cachedFrames cachedBytes=$cachedBytes replay=$replay sameSource=$sameSource lastSourceAgeMs=${pictureAgeMs.takeIf { cachedFrames > 0 }} cachedGopAgeMs=${gopAgeMs.takeIf { cachedFrames > 0 }}") }
        if (!replay && attachSource?.isRunning == true && framesDelivered == deliveredBeforeAttach) {
            videoSender.requestMissingSourceIdr()
            startFirstFrameWatchdog(warmScope, videoSender, attachSource, 3_000L, receivedBeforeLive, deliveredBeforeAttach)
        }
        runCatching { log("PATH-DIAG: videoAttach event=END durationMs=${android.os.SystemClock.uptimeMillis() - attachAt} senderRunning=${videoSender.isRunning}; write success is not display confirmation") }
    }


    /** 接屏 3 秒或换源 4 秒后，仅同一源有新输入却零送达时补请求关键帧。 */
    private fun startFirstFrameWatchdog(
        scope: ConnectionResources,
        videoSender: VideoSender,
        hu: CarLifeHuClient,
        delayMs: Long,
        received: Long,
        delivered: Long,
    ) {
        val watch = FirstFrameWatch(videoSender, hu, received, delivered)
        scope.start("carlife-first-frame") {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return@start
            }
            synchronized(this) {
                if (running.get() && hu.isRunning && videoSender.isRunning && projectionOwner.isCurrent(videoSender) &&
                    watch.needsKeyFrame(sender, client, frameSeq, framesDelivered)) {
                    videoSender.requestKeyFrame()
                }
            }
        }
    }

    /** 只换屏幕时结束当前手势，保留事件通道的触摸代次，直到下次绑定或整轮退役。 */
    @Synchronized
    fun detach(owner: VideoSender?, retainingControl: Boolean = false) {
        if (retainingControl) {
            if (owner == null || !projectionOwner.isCurrent(owner)) return
        } else {
            if (owner != null && !projectionOwner.end(owner)) return
            if (owner == null) projectionOwner.clear()
        }
        clearLaunchRequests()
        synchronized(touchLock) {
            releaseTouchLocked()
            if (!retainingControl) touchState.newSession()
        }
        synchronized(gopLock) { sender = null }
        hasDeliveredVideo = false
    }

    @Synchronized
    fun bindProjection(owner: VideoSender) {
        if (owner !== sender) clearLaunchRequests()
        projectionOwner.bind(owner)
    }

    /** 控制结束回调只能关闭自己的投屏。整轮退役同时作废触摸代次和排队拉起。 */
    @Synchronized
    internal fun stop(owner: ProjectionAttempt? = null) {
        if (owner != null && projection !== owner) return
        projection = null
        detach(null)
        synchronized(touchLock) { running.set(false) }
        negotiating = false
        warmScope.close()
        artworkRepository = null
        mediaArtworkEncodingCache = null
        mediaArtwork = null
        latestMediaInfo = null
        nowPlayingState?.reset()
        nowPlayingState = null
        io.github.shaonialife.carptocar.media.NavigationNowPlaying.clear()
        client?.stop()
        client = null
        activeSourceIdentity?.retire()
        activeSourceIdentity = null
        audioSink?.stop()
        audioSink = null
        logSink = null
    }

    // ---- 后台主循环 ----

    @Volatile private var warmScope = ConnectionResources()

    private fun workerLoop(scope: ConnectionResources, app: Context, prompt: MediaQualityPrompt, current: () -> Boolean) {
        val settings = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val zeroFrameRecovery = ZeroFrameRecoveryBudget()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var dial = 0
        var failedHandshakes = 0
        fun live() = !scope.isClosed && running.get() && current()
        fun usableScreen() = sender?.let { it.isRunning && projectionOwner.isCurrent(it) } == true
        fun autoOpen() = settings.getBoolean(CarLifeLauncher.AUTO_OPEN, true)
        var launchGate = CarLifeLaunchGate(autoOpen = ::autoOpen) { live() && usableScreen() }
        while (live()) {
            val attempt = ++dial
            val gate = launchGate
            val sink: CarLifeAudioSink
            val mediaState = CarLifeNowPlayingState()
            val sourceIdentity = CarLifeSourceEvidence({ android.os.SystemClock.uptimeMillis() }, zeroFrameRecovery)
            synchronized(this) {
                if (!live()) return
                sink = CarLifeAudioSink(logSink ?: {})
                audioSink = sink
                nowPlayingState = mediaState
                io.github.shaonialife.carptocar.media.NavigationNowPlaying.begin(sourceIdentity)
            }
            val hu = CarLifeHuClient(
                targetProvider = { TargetDevicePrefs.get(app) },
                host = "127.0.0.1",
                // routeAudio → sink.write → feedPcm 返回前已消费或复制；GOP 视频仍独立持有数组。
                borrowPcmInput = true,
                log = { line -> logSink?.invoke(line) },
                onVideoFrame = { data, kind, ts ->
                    if (!scope.isClosed && activeSourceIdentity === sourceIdentity) {
                        onFrame(data, kind, ts, sourceIdentity)
                    }
                },
                onVideoReaderEnded = {
                    synchronized(gopLock) {
                        if (!scope.isClosed && activeSourceIdentity === sourceIdentity) {
                            sourceIdentity.readerEnded()
                            resetVideoInputLocked()
                        }
                    }
                },
                requestZeroFrameRecovery = { idle, hasFrame, retries ->
                    live() && activeSourceIdentity === sourceIdentity &&
                        zeroFrameRecovery.acquire(idle, hasFrame, retries, usableScreen())
                },
                onVideoParams = { w, h, f -> if (!scope.isClosed) logSink?.invoke("CARLIFE: 手机编码参数 ${w}x$h@$f") },
                // SPS 是码流的真相：确认后立刻告诉上层（界面显示、落盘快照都跟着它）。
                onStreamSize = { w, h ->
                    val (width, height) = Q4HeadUnit.canvas
                    if (!scope.isClosed) logSink?.invoke("DISPLAY: 实际码流 ${w}×$h，Q4 画布 ${width}×$height")
                },
                onAudioFormat = { rate, channels -> if (!scope.isClosed && audioSink === sink) sink.configure(rate, channels) },
                onAudioPcm = { pcm, size -> if (!scope.isClosed && audioSink === sink) routeAudio(sink, pcm, size) },
                // 9241 独立语音只进 101。媒体 PCM 仍由上面的 onAudioPcm 处理。
                onTtsPcm = { pcm, size, rate, channels, bits, generation, type ->
                    if (!scope.isClosed && audioSink === sink) {
                        SessionController.routeQ4NavigationAudio(
                            pcm, size, rate, channels, bits, sourceIdentity, generation, type,
                        )
                    }
                },
                onAudioGate = { active -> if (!scope.isClosed && nowPlayingState === mediaState) {
                    mediaState.gate(active)
                    onEngineAudioGate(active)
                } },
                // 音频沉默看门狗判据：音乐会话确实在播 = 此刻「应该」有声，
                // 9240 却连续零 PCM 才是异常。读不到会话（null）时按「不确定」放行不重连。
                audioExpected = ::scopedPlaybackSnapshot,
                onMediaInfo = { info -> if (!scope.isClosed && nowPlayingState === mediaState) {
                    mediaState.media(info)
                    onMediaInfo(info)
                } },
                onHudTurn = { event -> if (!scope.isClosed) io.github.shaonialife.carptocar.media.NavigationNowPlaying.receive(sourceIdentity, event) },
                onNavigationChanged = { onNavigationChanged() },
                onMediaProgress = { value -> if (!scope.isClosed && nowPlayingState === mediaState) mediaState.progress(value) },
                requestedFps = requestedFps,
                initialConnectType = connectType,
                probeIds = probeIds,
                connectTypeProbe = connectTypeProbe,
                orderedInit = orderedInit,
                settleReinit = settleReinit,
                onProbeResult = { line ->
                    logSink?.invoke("CARLIFE: [探测] $line")
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_CONNECT_TYPE_PROBE_RESULT, line)
                        .apply()
                },
            )
            val cleanup = AutoCloseable { hu.stop() }
            val connected = try {
                scope.own(cleanup) &&
                    hu.start(
                        quietWhenUnavailable = true,
                        connectionAttempts = failedHandshakes + 1,
                        onControlConnected = {
                            // 先撤单，不等接管锁。主线程即使正复核屏幕和设置，也不能再提交。
                            gate.connected()
                            synchronized(this) {
                                if (waitingGate === gate) clearLaunchRequests()
                                if (live()) negotiating = true
                            }
                            if (live()) logSink?.invoke("CARLIFE-DIAG: connected dial=$attempt elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                        },
                        keepStarting = ::live,
                    )
            } catch (error: Exception) {
                hu.stop()
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (!scope.isClosed) logSink?.invoke("CARLIFE: 接管中止 - ${error.message}")
                false
            }
            if (connected) {
                failedHandshakes = 0
            } else if (hu.controlConnected) {
                failedHandshakes++
            }
            var attachedScreen: VideoSender? = null
            val presence = if (!hu.controlConnected && live()) CarLifeLauncher.presence(app) else null
            val adopted = synchronized(this) {
                if (!live()) return@synchronized false
                negotiating = false
                if (presence != null) {
                    val queued = gate.shouldQueue(hu.controlRefused, presence.foregroundUnlocked)
                    updateRecovery(gate)
                    if (queued || attempt == 1 || attempt % 10 == 0) {
                        logSink?.invoke("CARLIFE-DIAG: waiting port=7240 dial=$attempt refused=${hu.controlRefused} " +
                            "autoOpen=${autoOpen()} queued=$queued $presence")
                    }
                    if (queued) queueLaunch(app, gate, sender)
                }
                if (!connected || !hu.isRunning) false
                else {
                    client = hu
                    activeSourceIdentity = sourceIdentity
                    attachedScreen = sender
                    true
                }
            }
            if (adopted) {
                attachedScreen?.let { target ->
                    val received = frameSeq
                    val delivered = framesDelivered
                    target.onSourceRestart("CarLife 会话重建（引擎重连）")
                    startFirstFrameWatchdog(scope, target, hu, 4_000L, received, delivered)
                }
                if (live()) logSink?.invoke("CARLIFE: 版本协商完成，等待本机 CarLife 首帧")
                hu.startVideoReaders()
            } else if (!scope.isClosed && hu.controlConnected) {
                logSink?.invoke("CARLIFE: 握手失败，1500ms 后重试（确认 CarLife 停在「正在连接」）")
            }
            // 让原工作线程串行关闭旧 HU，保留 CarPlay、视频发送端及当前工作作用域。
            while (live() && hu.isRunning && !prompt.requestedFor(sourceIdentity)) {
                sleep(500)
            }
            sourceIdentity.retire()
            hu.stop()
            scope.release(cleanup)
            sink.stop()
            synchronized(this) {
                if (scope.isClosed) return
                if (nowPlayingState === mediaState) {
                    nowPlayingState = null
                    mediaState.reset()
                    io.github.shaonialife.carptocar.media.NavigationNowPlaying.end(sourceIdentity)
                }
                if (client === hu) {
                    if (prompt.takeReconnect(sourceIdentity)) {
                        launchGate = gate.forManualReconnect()
                        logSink?.invoke("CARLIFE: 已修改媒体输出设置，仅重连本机 CarLife")
                    }
                    client = null
                    activeSourceIdentity = null
                }
                if (audioSink === sink) audioSink = null
            }
            if (live()) sleep(1500)
        }
    }

    private fun queueLaunch(app: Context, gate: CarLifeLaunchGate, screen: VideoSender?) {
        val ticket = gate.queuedTicket ?: return
        app.mainExecutor.execute {
            synchronized(this) {
                if (waitingGate !== gate || gate.queuedTicket !== ticket) return@synchronized
                if (screen !== sender) gate.withdrawQueued()
                val presence = CarLifeLauncher.presence(app)
                val attempt = gate.takeQueued(presence.foregroundUnlocked)
                if (attempt != null) {
                    val result = CarLifeLauncher.open(app, SessionController::appendLog)
                    gate.recordResult(result)
                    logSink?.invoke("CARLIFE-DIAG: launch=$attempt result=$result refusals=${gate.refusals} $presence")
                }
                updateRecovery(gate)
            }
        }
    }

    /**
     * 引擎音频开停信号（0x30002 开始 / 0x30003 停止）。
     *
     * 真机时间线（2026-10-26）：来电时引擎发 0x30003，之后音频整段归零；挂断并恢复播放
     * 才发 0x30002。停过一段再恢复时，车机手里的 RTP↔NTP 锚点已经超时，恢复瞬间开头
     * 几百毫秒容易被丢——所以恢复时补发一轮同步包重新对齐。这里**不拦 PCM**：
     * 万一信号语义判断有误，音频照常转发，不会因为猜错把声音弄没。
     */
    private fun onEngineAudioGate(active: Boolean) {
        if (!active) {
            io.github.shaonialife.carptocar.SessionController.audioSender?.beginIdleFill()
            return
        }
        val audio = io.github.shaonialife.carptocar.SessionController.audioSender
        if (audio != null && audio.isRunning) {
            audio.endIdleFill()
            audio.resyncAnchor("引擎音频恢复")
        } else {
            logSink?.invoke("CARLIFE: 引擎音频恢复，但音频通道未在运行——跳过重新对齐")
        }
    }

    /**
     * 画面源停摆看门狗（只观测，不干预）。
     *
     * 来电时手机侧画面被通话界面占用（系统安全窗口不可录），CarLife 引擎几乎不出帧，
     * 车机表现为**黑屏**。这里 8 秒没有新帧就记一条带时长的日志，恢复时再记一条，
     * 用来区分「引擎真没画面」与「链路/车机侧解码问题」——两者处置完全不同。
     * 不主动重建编码器：通话期间根本没有画面可编，硬重建只会把水搅浑。
     */
    private fun startStallWatchdog(scope: ConnectionResources) {
        scope.start("carlife-stall-watch") {
            while (running.get() && !scope.isClosed) {
                try { Thread.sleep(STALL_POLL_MILLIS) } catch (_: InterruptedException) { return@start }
                if (!running.get() || scope.isClosed) return@start
                if (client == null) continue
                if (sender == null || !isStreaming) continue
                val lastSourceFrameAt = activeSourceIdentity?.lastFrameAt ?: continue
                val now = android.os.SystemClock.uptimeMillis()
                val age = io.github.shaonialife.carptocar.video.StallJudge.frameAgeMs(lastSourceFrameAt, now)
                if (age < STALL_LOG_MILLIS) continue
                if (stallSince == 0L) {
                    stallSince = lastSourceFrameAt
                    logSink?.invoke("CARLIFE: 画面源停摆 ${age / 1000}s（最后帧龄，低帧率心跳不判停摆）")
                }
            }
        }
    }

    /** 一节视频帧：有会话就直通，没有就缓存（从关键帧开始）。 */
    private fun onFrame(
        data: ByteArray,
        kind: CarLifeHuClient.FrameKind,
        sourceTimestampMs: Long,
        sourceIdentity: CarLifeSourceEvidence,
    ) {
        val keyFrame = kind == CarLifeHuClient.FrameKind.IDR
        synchronized(gopLock) {
            if (activeSourceIdentity !== sourceIdentity || !running.get() || client?.isRunning != true) return
            if (data.isNotEmpty()) frameSeq++
            if (kind == CarLifeHuClient.FrameKind.METADATA) return
            if (sourceIdentity.frame(data.size, kind)) {
                logSink?.invoke("CARLIFE: ✓ 收到带 SPS/PPS 的首个 IDR（${data.size}B）")
            }
            val stalledSince = stallSince
            if (kind.isPicture && stalledSince > 0) {
                stallSince = 0
                logSink?.invoke("CARLIFE: 画面源恢复（停摆 ${(sourceIdentity.lastFrameAt - stalledSince) / 1000} 秒）")
            }
            receivedPictures.record(kind, data.size)
            val target = sender ?: run {
                gop.add(data, kind, sourceIdentity, android.os.SystemClock.elapsedRealtime())
                return
            }
            if (kind == CarLifeHuClient.FrameKind.NO_PICTURE || kind == CarLifeHuClient.FrameKind.MISSING_REFERENCE) {
                // SPS、PPS 可分包到达。只有图像确实缺参考时才申请一次，不因参数包重启正常编码。
                if (waitingForPicture == CarLifeHuClient.FrameKind.MISSING_REFERENCE) return
                if (waitingForPicture == null) target.resetSourceQueue()
                waitingForPicture = kind
                if (kind == CarLifeHuClient.FrameKind.MISSING_REFERENCE) target.requestMissingSourceIdr()
                return
            }
            if (keyFrame) waitingForPicture = null
            target.enqueueSourceH264(data, sourceTimestampMs, keyFrame) { size ->
                if (sender === target && running.get() && activeSourceIdentity === sourceIdentity && sourceIdentity.hasPicture) noteDelivered(size)
            }
        }
    }

    /** 首次成功写出只建立基线。此后每 10s 对照同一时段的输入和写出，包含缓存中实际写出的画面。 */
    private fun noteDelivered(bytes: Int) {
        framesDelivered++
        deliverWindowFrames++
        deliverWindowBytes += bytes
        val now = android.os.SystemClock.uptimeMillis()
        if (!hasDeliveredVideo) {
            receivedPictures.snapshot { _, _, _ -> }
            hasDeliveredVideo = true
            deliverWindowStart = now
            deliverWindowFrames = 0
            deliverWindowBytes = 0
            logSink?.invoke("CARLIFE: ✓ 已开始向车机送帧（首帧 ${bytes}B）")
            return
        }
        if (now - deliverWindowStart < 10_000) return
        val elapsed = now - deliverWindowStart
        val fps = deliverWindowFrames * 1000f / elapsed
        val bps = deliverWindowBytes * 8_000L / elapsed
        receivedPictures.snapshot { frames, keys, bytes ->
            logSink?.invoke(
                "CARLIFE: 车机送帧中 %.1f fps · %.2f Mbps · 均帧 %d KB ｜ 收到 %.1f fps · %d 帧 / IDR %d 个 · %.2f Mbps（%dms）".format(
                    fps, bps / 1_000_000f, deliverWindowBytes / deliverWindowFrames.coerceAtLeast(1) / 1024,
                    frames * 1000.0 / elapsed, frames, keys, bytes * 8_000L / elapsed / 1_000_000f, elapsed,
                ),
            )
        }
        deliverWindowStart = now
        deliverWindowFrames = 0
        deliverWindowBytes = 0
    }

    /** 会话建立时由 SessionController 写入车机视图尺寸（触摸报文坐标系）。 */
    fun setViewSize(
        width: Int,
        height: Int,
    ) = synchronized(touchLock) {
        viewW = width
        viewH = height
    }

    /**
     * PCM 的去向判定：**只有音频通道真的在跑时才本机播放**。
     *
     * 本次连接若没勾「开启声音」，AirPlay 音频流不存在，本地播放只会从手机喇叭
     * 外放（用户不想要、也白耗电），所以直接丢弃并限频提示。
     */
    private fun routeAudio(
        sink: CarLifeAudioSink,
        pcm: ByteArray,
        size: Int,
    ) {
        val routed = io.github.shaonialife.carptocar.SessionController.audioSender?.isRunning == true
        if (routed) {
            sink.write(0, 0, pcm, size)
            return
        }
        audioDroppedBytes += size
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAudioDropLog >= AUDIO_DROP_LOG_MS) {
            lastAudioDropLog = now
            logSink?.invoke(
                "CARLIFE: 收到 CarLife 音频 ${audioDroppedBytes / 1024}KB，但本次连接未开启声音" +
                    "（「启动连接」弹窗里勾选后即可出声）；已丢弃",
            )
            audioDroppedBytes = 0
        }
    }

    /** 收到 CarLife 媒体信息（歌名/歌手/封面）：记录并广播，供 iAP2 0x5001 转发。 */
    @Volatile private var artworkRepository: io.github.shaonialife.carptocar.media.ArtworkRepository? = null
    @Volatile private var mediaArtworkEncodingCache: io.github.shaonialife.carptocar.media.ArtworkEncodingCache? = null
    @Volatile private var mediaArtwork: Pair<CarLifeMediaInfo, io.github.shaonialife.carptocar.media.ArtworkSource?>? = null
    private var mediaArtworkRevision = 0L

    internal fun artworkFor(info: CarLifeMediaInfo): io.github.shaonialife.carptocar.media.ArtworkSource? =
        mediaArtwork?.takeIf { it.first === info }?.second

    private fun onMediaInfo(info: CarLifeMediaInfo) {
        val key = listOf(info.source, info.songId, info.song, info.artist, info.album, info.duration.toString()).joinToString("\u0001")
        val encodingCache = mediaArtworkEncodingCache
        val source = artworkRepository?.source(key, ++mediaArtworkRevision) {
            info.albumArt?.let { bytes ->
                if (encodingCache == null) io.github.shaonialife.carptocar.media.ArtworkEncoder.loadBytes(bytes)
                else encodingCache.bytes(bytes) { io.github.shaonialife.carptocar.media.ArtworkEncoder.loadBytes(bytes) }
            }
        }
        mediaArtwork = info to source
        latestMediaInfo = info
        mediaInfoListeners.forEach { runCatching { it(info) } }
    }

    // ---- 触控回传（车机 → 手机）----

    /** 事件连接独占的触摸代次；旧 reader 即使晚到也不得操作下一轮手势。 */
    @Synchronized
    fun beginTouchInput(): Long = synchronized(touchLock) {
        releaseTouchLocked()
        touchState.newSession()
    }

    /**
     * 处理一次车机触摸报文。返回 true = 已被劫持链路消费（调用方不要再走虚拟屏注入）。
     *
     * **坐标一律原样透传**（车机 display 坐标，即 viewW×viewH 域）。
     *
     * 引擎侧 `CarlifeTouchManager.dispatchTouchEvent` 拿到的 x/y 会自己乘
     * `getTouchXOffset()`：mix 连接下是 `CastConfig.width / mContainerWidth`，
     * 普通投屏下是 `手机屏宽 / mContainerWidth`——也就是说**引擎的输入域就是车机容器坐标，
     * 换算由它完成**。我们若先按码流 SPS 分辨率再缩一次，等于二次缩放：
     * 码流 1280×720、车机画布 1412×654 时横竖向各缩 10%，拖拽位移同比变小、
     * 松手落点偏移（v0.2.15 引入的问题，v0.2.17 撤销）。
     */
    fun handleTouch(slot: Int, x: Int, y: Int, down: Boolean): Boolean =
        handleTouch(slot, x, y, down, 0L)

    fun handleTouch(
        slot: Int,
        x: Int,
        y: Int,
        down: Boolean,
        generation: Long,
    ): Boolean = synchronized(touchLock) {
        if (generation != 0L && !touchState.isCurrent(generation)) return true
        val hu = client
        if (!running.get() || hu == null || !hu.isRunning) {
            // 旧客户端可能刚停下，也可能已清空。即使没有可写通道，仍要接收本代主指释放。
            if (slot == 0 && !down) touchState.reset()
            return false
        }
        if (slot !in 0..1 || viewW <= 0 || viewH <= 0) return true

        val tx = x.coerceIn(0, viewW - 1)
        val ty = y.coerceIn(0, viewH - 1)
        if (slot == 1) {
            onSecondPointer(hu, tx, ty, down)
            return true
        }

        // 连续按住即同一手势。只在点击边界读单调时钟，不对 MOVE 限频或按间隔补 UP。
        when (touchState.accept(down)) {
            TouchPressState.Change.DOWN -> {
                downX = tx
                downY = ty
                tapStartedAt = System.nanoTime() / 1_000_000L
                hu.touchDown(tx, ty)
            }
            TouchPressState.Change.MOVE -> {
                if (multiActive) hu.touchAction(CarLifeProtocol.TouchAction.MOVE, tx, ty)
                else hu.touchMove(tx, ty)
            }
            TouchPressState.Change.UP -> {
                val isTap = !multiActive &&
                    kotlin.math.abs(tx - downX) <= TAP_MAX_DRIFT_PX &&
                    kotlin.math.abs(ty - downY) <= TAP_MAX_DRIFT_PX &&
                    System.nanoTime() / 1_000_000L - tapStartedAt <= TAP_MAX_MS
                finishGesture(hu, if (isTap) downX else tx, if (isTap) downY else ty)
            }
            TouchPressState.Change.IDLE -> Unit
        }
        true
    }

    /**
     * 第二根手指（HID 槽 1）。
     *
     * 按下 → 整笔手势切到复合动作通道，先发 `ACTION_POINTER_DOWN | (1 shl 8)`；
     * 移动 → 发 `ACTION_MOVE`（带该手指坐标）；抬起 → `ACTION_POINTER_UP | (1 shl 8)`。
     * 之后第一根手指仍由 [handleTouch] 的槽 0 分支继续走复合通道，直到整笔结束。
     */
    private fun onSecondPointer(
        hu: CarLifeHuClient,
        tx: Int,
        ty: Int,
        down: Boolean,
    ) {
        val act = CarLifeProtocol.TouchAction
        if (!down) {
            if (!slot1Down) return
            slot1Down = false
            if (multiActive && touchState.pressed) {
                hu.touchAction(act.withPointer(act.POINTER_UP, 1), slot1X, slot1Y)
            }
            return
        }
        if (!touchState.pressed) return
        if (!slot1Down) {
            slot1Down = true
            slot1X = tx
            slot1Y = ty
            // 通用双槽设备可在主指仍按住时反复落下第二指，每次都需要新的 POINTER_DOWN。
            multiActive = true
            hu.touchAction(act.withPointer(act.POINTER_DOWN, 1), tx, ty)
            return
        }
        if (tx == slot1X && ty == slot1Y) return
        slot1X = tx
        slot1Y = ty
        hu.touchAction(act.MOVE, tx, ty)
    }

    private fun releaseTouchLocked() {
        // 前端已收到 UP 时，队列中仍可能积压旧点击。由唯一写线程按实际写出的状态收尾。
        client?.retireTouchInput()
        resetTouchStateLocked()
    }

    private fun resetTouchStateLocked() {
        touchState.retireGesture()
        slot1Down = false
        multiActive = false
    }

    private fun finishGesture(hu: CarLifeHuClient, ux: Int, uy: Int) {
        val act = CarLifeProtocol.TouchAction
        if (multiActive) {
            if (slot1Down) {
                hu.touchAction(act.withPointer(act.POINTER_UP, 1), slot1X, slot1Y)
                slot1Down = false
            }
            hu.touchAction(act.UP, ux, uy)
            multiActive = false
        } else {
            hu.touchUp(ux, uy)
        }
    }

    /** 点击判定：按住时长上限（毫秒）。 */
    private const val TAP_MAX_MS = 350L

    /** 点击判定：允许的手指抖动（视频像素）。 */
    private const val TAP_MAX_DRIFT_PX = 8

    /** 「音频被丢弃」提示的限频（毫秒）。 */
    private const val AUDIO_DROP_LOG_MS = 10_000L

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
