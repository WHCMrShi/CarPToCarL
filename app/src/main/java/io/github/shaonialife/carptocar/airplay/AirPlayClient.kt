package io.github.shaonialife.carptocar.airplay

import android.content.Context
import android.os.SystemClock
import io.github.shaonialife.carptocar.audio.NavigationPromptDucking
import io.github.shaonialife.carptocar.audio.AudioSender
import io.github.shaonialife.carptocar.Q4HeadUnit
import io.github.shaonialife.carptocar.iap2.AndroidPhoneSource
import io.github.shaonialife.carptocar.iap2.CarPlayNowPlaying
import io.github.shaonialife.carptocar.iap2.Iap2Csm
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import io.github.shaonialife.carptocar.net.EndpointHosts
import io.github.shaonialife.carptocar.util.ConnectionResources
import io.github.shaonialife.carptocar.protocol.ProtocolAudit
import io.github.shaonialife.carptocar.util.DeviceIdentity
import io.github.shaonialife.carptocar.util.SessionTrace
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AirPlay 客户端（Phase 2）：
 *  - /info 能力清单拉取与 bplist 解析
 *  - /pair-setup + /pair-verify 完整配对（持久 RTSP 连接上顺序 POST TLV8）
 * 控制器长期身份（ed25519 + 配对 ID）首次生成后存入 SharedPreferences。
 * 后续在此叠加 SETUP/RECORD 流媒体会话。
 */
class AirPlayClient(
    initialEndpoint: Iap2SenderSession.CarPlayEndpoint,
    private val log: (String) -> Unit,
    private val context: Context? = null,
    /**
     * 配对窗口内的端点刷新器（每轮重试前调用，必须非阻塞）：返回并入 mDNS 新结果后的
     * 端点，null = 无新信息。Audi MIB3 的 `_airplay._tcp` 常在首次解析之后才上线，
     * 早期实现只在配对前查一次，失败后只能对着网关兜底地址空转到 120s 窗口耗尽。
     */
    private val endpointRefresher: ((Iap2SenderSession.CarPlayEndpoint) -> Iap2SenderSession.CarPlayEndpoint?)? = null,
    /**
     * 配对重试期间的低频钩子（每 ~10s 一次，必须非阻塞）：主控用它重新公告 ctrl mDNS
     * 并报告 mDNS 发现状态。
     *
     * 为什么需要：2026-10-19 奥迪 0.1.7 日志里车机**始终没有探测 ctrl、也没广播
     * `_airplay._tcp`**，而我们在 4s 邀请窗口超时后只对着网关 `:7000` 空转 54s
     * （`ECONNREFUSED`），期间既不再公告、也不报告「mDNS 一条都没发现」。
     * 车机的 Bonjour 可能错过首次公告；周期性重播给它是真实 iPhone 的做法
     * （catplay 每 1s force_announce）。
     */
    private val retryTick: ((attempt: Int) -> Unit)? = null,
    /** 仅报告实际阶段和本轮尝试次数，不改变重试节奏。 */
    private val onPairingProgress: ((attempt: Int, stage: String) -> Unit)? = null,
    /**
     * 接收端端口**连续拒绝**时的高频钩子（每 3 次拒绝调用一次，必须非阻塞）。
     *
     * 2026-11-06 19:31 现场：`0x5703` 热点凭据拿到了、入网成功、`0x4300` 也发了，但车机的
     * AirPlay 服务始终没起——`_airplay._tcp` 不广播、ctrl 邀请 0 次、7000 连续 15 次
     * `ECONNREFUSED`，整轮 39 秒白等。固件里 `trySendCarPlayStartSession` 的跳过条件之一
     * 就是 *"AirPlay server is not yet started"*：车机停在「设备还在场、等 IAP2 信息」的分支，
     * 而 Phase 1 之后我们不再敲它。
     *
     * 主控用它做「叫醒」：重发 `0x4e0e + 0x4300` 并重新公告 ctrl mDNS（限次、限频）。
     */
    private val onPortRefused: ((refused: Int) -> Unit)? = null,
    private val navigationSource: () -> Boolean = { false },
    /** Request-duration observation; injectable for JVM socket tests. */
    private val requestClock: () -> Long = { SystemClock.uptimeMillis() },
) {

    /**
     * 当前使用的接收端端点。0x4301 晚到 / mDNS 后上线时由主控热更新；
     * 配对循环每轮重试都重新读取，改动在下一轮即生效。
     */
    @Volatile
    private var endpoint: Iap2SenderSession.CarPlayEndpoint = initialEndpoint

    /** 端点代数：ensureConnected 用它检测「连接途中端点被换掉」，避免把新端点的请求发到旧地址。 */
    @Volatile
    private var endpointGeneration = 0

    @Volatile private var socket: Socket? = null
    private val connectionLock = Any()
    private val closeLock = Any()
    @Volatile private var lifecycleGeneration = 0L
    @Volatile private var closingConnection = false
    @Volatile private var resources = ConnectionResources()
    @Volatile private var disposed = false
    @Volatile internal var onControlTerminated: ((String) -> Unit)? = null
    private var feedbackScope: ConnectionResources? = null // connectionLock
    private var activeScreen: ScreenStreamInfo? = null // connectionLock

    private class BluetoothDisableSession(val scope: ConnectionResources, val deviceId: String) {
        var setup: SetupInfo? = null // connectionLock，只有本轮声明蓝牙能力才可交接
        var accepted = false // connectionLock，仅表示该命令收到 200
        @Volatile var readiness: BluetoothDisableReadiness? = null
        val queued = AtomicBoolean()
        val attempted = AtomicBoolean()
    }

    private class BluetoothDisableReadiness(
        val source: () -> (() -> Boolean)?,
        val workCurrent: () -> Boolean,
        val beforeSend: () -> Unit,
        val iap2Ready: () -> Boolean,
    )

    @Volatile private var bluetoothDisableSession: BluetoothDisableSession? = null

    internal fun bluetoothDisableAccepted(setup: SetupInfo): Boolean = synchronized(connectionLock) {
        val session = bluetoothDisableSession ?: return false
        session.setup === setup && session.accepted && resources === session.scope && controlConnectionAlive
    }

    private fun scopeFor(owner: Socket): ConnectionResources? = synchronized(connectionLock) {
        resources.takeIf { socket === owner && !owner.isClosed && !it.isClosed }
    }

    private fun owns(owner: Socket, scope: ConnectionResources): Boolean =
        socket === owner && resources === scope && !scope.isClosed && !owner.isClosed

    private var cSeq = 0

    val controlConnectionAlive: Boolean get() = synchronized(connectionLock) {
        !cancelled && !disposed && !closingConnection && !resources.isClosed &&
            socket?.let { it.isConnected && !it.isClosed } == true
    }

    private fun setupOwnerAlive(generation: Long): Boolean = synchronized(connectionLock) {
        lifecycleGeneration == generation && controlConnectionAlive
    }

    private fun checkSetupOwner(generation: Long, phase: String): Boolean {
        if (setupOwnerAlive(generation)) return true
        log("CONNECT-DIAG: setup aborted phase=$phase reason=control-retired generation=$generation current=$lifecycleGeneration")
        return false
    }

    /**
     * 最近一次成功连上接收端时使用的地址（字符串形式，IPv6 链路本地地址带 `%<iface>`）。
     *
     * 车机（尤其奥迪）的 `_airplay._tcp` / 0x4301 常常只给 **IPv6 link-local**；
     * 旧实现只认 IPv4（`contains('.')`），这类端点会被当成「无地址」，退回
     * 网关:7000 兜底——4xxx 固件的车机网关/端口未必是 .1:7000，于是永远连不上。
     * 现在按 catplay 的做法直接使用 Bonjour/0x4301 给的地址，IPv4 优先、IPv6 兜底，
     * 并把**真正连通的地址**交给视频/音频/事件通道（它们必须与配对走同一地址）。
     */
    @Volatile
    var activeHost: String? = null
        private set

    /** 连通地址的解析结果（视频/音频端口复用同一 InetAddress，避免二次解析失败）。 */
    @Volatile
    private var activeAddress: InetAddress? = null

    /**
     * 计时服务（初始 SETUP 通告端口；车机 NTP ping 它同步媒体时钟）。
     * 懒启动、跨重试常驻（close() 不停它——UDP socket 无会话状态）。
     */
    private val timingServer = TimingServer(log)

    /** pair-verify 之后启用：所有后续 RTSP 报文整体加密封装。 */
    private var cipher: ControlCipher? = null

    @Volatile internal var navigationUnavailableReason: String? = null

    // ---- 对外流程 ----

    /** 仅在收到 TLV 错误码时记录原因。已配对设备通过 verify 后清除。 */
    @Volatile
    var pairingTrouble: PairingTrouble? = null
        private set

    /** 配对接口返回不支持的状态，供端点能力对照。 */
    @Volatile
    var pairingUnsupported: Boolean = false
        private set

    /** 为画像明确仅支持明文的接收端建立控制连接。 */
    fun reconnect(timeoutMillis: Int = 5_000): Boolean = ensureConnected(timeoutMillis)

    /**
     * 配对：先试 pair-setup（注册长期公钥）→ pair-verify（派生控制密钥）；
     * 若 pair-setup 被 **403** 拒绝（真车 Audi MIB3 实测：iAP2 阶段已完成 MFi 信任，
     * 不接受匿名 SRP 配对窗口），则改走「已配对设备快路径」直接 pair-verify。
     * 每次重试都换全新 TCP 连接（部分接收端按连接维护状态机）。
     *
     * 不预热 /info：真车实测（2026-10-11）车机对未配对连接上的 /info 应答 455
     * 且此后同连接上的 pair-setup 被 403；Apple 客户端与 catplay 均直接进配对。
     * 配对请求头按 catplay PairingHelperTx 逐字对齐（X-Apple-HKP / X-Apple-PD）。
     */

    /** 取消标志（会话退役时置位）：配对重试循环立即退出，不再跑满等待窗口。 */
    @Volatile
    var cancelled: Boolean = false

    @Volatile var pairingCancellation: () -> Boolean = { false }
    /** 首次连接返回 null，沿用原有配对节奏。 */
    internal var pairingRecovery: () -> PairingRecovery? = { null }
    private fun pairingStopped(): Boolean = cancelled || disposed || Thread.currentThread().isInterrupted || pairingCancellation()

    /** 配对重试循环是否仍在跑（主控据此判断「晚到端点」应热更新还是忽略）。 */
    @Volatile
    var pairingInProgress: Boolean = false
        private set

    /**
     * 最近一次 [close] **打断在飞请求**的时刻（`SystemClock.uptimeMillis()`；0 = 从没发生）。
     *
     * 本机打断只重试同一阶段，不作为车机拒绝配对的依据。
     */
    @Volatile
    private var interruptedExchangeAtUptime: Long = 0L

    /** 当前端点（主控合并晚到端点时用作兜底，避免 0x4301 不带 IP 时把可用地址抹掉）。 */
    val currentEndpoint: Iap2SenderSession.CarPlayEndpoint get() = endpoint

    /** 端点公告只影响下一次拨号。配对或控制请求之间的空闲不能证明原通道失效。 */
    @Synchronized
    fun updateEndpoint(
        newEndpoint: Iap2SenderSession.CarPlayEndpoint,
        reason: String,
    ): Boolean {
        val old = endpoint
        val unchanged =
            old.ipAddresses == newEndpoint.ipAddresses &&
                old.airPlayPort == newEndpoint.airPlayPort &&
                old.publicKey == newEndpoint.publicKey &&
                old.deviceIdentifier == newEndpoint.deviceIdentifier
        if (unchanged) {
            // A fallback becoming an announced port changes provenance, not the live socket.
            endpoint = newEndpoint
            return false
        }
        endpoint = newEndpoint
        endpointGeneration++
        log("AIRPLAY: 端点更新（$reason），下次连接使用新地址")
        return true
    }

    /** Do not let a refresh computed before a late 0x4301 overwrite that newer announcement. */
    @Synchronized
    private fun updateRefreshedEndpoint(
        expected: Iap2SenderSession.CarPlayEndpoint,
        refreshed: Iap2SenderSession.CarPlayEndpoint,
    ): Boolean {
        if (endpoint !== expected) return false
        return updateEndpoint(refreshed, "配对期间 mDNS 刷新")
    }

    fun runPairing(windowMillis: Long = PAIRING_WINDOW_MILLIS): PairVerifyClient.ControlKeys? {
        val started = SystemClock.elapsedRealtime()
        log("CONNECT-DIAG: client=${System.identityHashCode(this)} pairing-start budgetMs=$windowMillis addressCount=${endpoint.ipAddresses.size} port=${endpoint.airPlayPort} portSource=${endpoint.airPlayPortSource}")
        pairingInProgress = true
        try {
            val result = runPairingLoop(windowMillis)
            log("CONNECT-DIAG: client=${System.identityHashCode(this)} pairing-result keysPresent=${result != null} unsupported=$pairingUnsupported")
            return result
        } finally {
            log("CONNECT-DIAG: client=${System.identityHashCode(this)} pairing-exit elapsedMs=${SystemClock.elapsedRealtime() - started} cancelled=$cancelled unsupported=$pairingUnsupported")
            pairingInProgress = false
        }
    }

    private fun runPairingLoop(windowMillis: Long): PairVerifyClient.ControlKeys? {
        val identity = loadOrCreateIdentity()
        log("AIRPLAY: 控制器身份 pairingId=${identity.pairingId}")
        // 车机 AirPlay 窗口是「用户点车机上的手机图标 / 收到 ctrl 邀请后才开」的
        // （Audi 实测：端口从 Connection refused 变为开放）。因此重试采用时限制：
        // 每 2s 看一次端点和邀请。恢复时网关连续拒绝只降低拨号频率，不延长配对窗口。
        val deadline = SystemClock.elapsedRealtime() + windowMillis
        val gatewayRetry = GatewayRetry()
        var attempt = 0
        // 原有的唤醒钩子统计连接失败，网关退避另外核对实际拒绝。
        var refusedStreak = 0
        // 「退避」只多给一次重试机会：够了（一次退避基本就是车机刚被上一次中断搅了状态机），
        // 又不会在一台「其实已配对、只是回退避码」的车机上把 120s 窗口空转掉。
        var backoffRetried = false
        while (SystemClock.elapsedRealtime() < deadline && !pairingStopped()) {
            // 每轮重试前吸收一次 mDNS 新结果：网关兜底地址连不通时，车机的
            // _airplay._tcp 可能已经在后台发现到，及时换过去比空转 120s 强。
            val refreshBase = endpoint
            endpointRefresher?.invoke(refreshBase)?.let { refreshed ->
                updateRefreshedEndpoint(refreshBase, refreshed)
            }
            val recovery = pairingRecovery()
            when (gatewayRetry.next(SystemClock.elapsedRealtime(), endpoint, recovery)) {
                GatewayRetry.Action.STOP -> return null
                GatewayRetry.Action.WAIT -> {
                    Thread.sleep(2_000)
                    continue
                }
                GatewayRetry.Action.DIAL -> Unit
            }
            attempt++
            runCatching { onPairingProgress?.invoke(attempt, "连接 CarPlay 服务") }
            // 低频钩子：主控据此重新公告 ctrl mDNS（车机 Bonjour 可能漏掉首次公告）
            if (attempt == 1 || attempt % RETRY_TICK_ATTEMPTS == 0) {
                runCatching { retryTick?.invoke(attempt) }
            }
            close()
            var refused: Iap2SenderSession.CarPlayEndpoint? = null
            val connected = ensureConnected(2_000) { refused = it }
            gatewayRetry.afterAttempt(SystemClock.elapsedRealtime(), refused, recovery)
            if (!connected) {
                if (pairingStopped() || pairingRecovery() == PairingRecovery.ABSENT) return null
                refusedStreak++
                if (refusedStreak % PORT_REFUSED_WAKE_EVERY == 0) {
                    runCatching { onPortRefused?.invoke(refusedStreak) }
                        .onFailure { log("CONNECT-DIAG: recovery callback failed type=${it.javaClass.simpleName}") }
                }
                if (attempt == 1 || attempt % 5 == 0) {
                    log("AIRPLAY: 第 $attempt 次尝试未连通")
                }
                Thread.sleep(2_000)
                continue
            }
            if (pairingStopped()) return null
            refusedStreak = 0
            // 本轮起点：用于判定失败到底是车机给的，还是我们自己 close() 掐断的。
            val attemptStartedAt = SystemClock.uptimeMillis()
            val transport = TlvTransport { path, body -> postPairing(path, body) }
            try {
                val setupStatus =
                    try {
                        runCatching { onPairingProgress?.invoke(attempt, "配对 CarPlay") }
                        PairSetupClient(identity, transport, log).run()
                        null
                    } catch (rejected: PairingRejectedException) {
                        // 车机明确回了错误码：这是**协议层**的拒绝，不是「端口没开」。
                        // 先落一条带错误码的日志（旧代码这里只有「M4 缺少 proof」这种误导文案），
                        // 再按错误语义决定「改走已配对快路径」还是「本轮到此为止」。
                        val trouble = troubleOf(rejected)
                        pairingTrouble = trouble
                        log("AIRPLAY: ${trouble.text}——${trouble.advice}")
                        // 分派规则见 [pairSetupNext]：退避要先重试同一阶段，绝不能顺着往下
                        // 做 pair-verify（那里只会回 Error=2，把好身份误记成「车机不认」）。
                        when (pairSetupNext(rejected.code, backoffRetried)) {
                            PairSetupNext.PAIRED_FAST_PATH -> "403"
                            PairSetupNext.TERMINAL -> "terminal"
                            PairSetupNext.RETRY_SAME_STAGE -> "backoff"
                            PairSetupNext.CONTINUE_VERIFY -> "failed"
                        }
                    } catch (error: IOException) {
                        // 被本机打断（端点热更新 / 重连 / 用户取消）：错误码不是车机给的，
                        // 既不能退避也不能据此判「车机拒绝」，直接重来一轮。
                        if (interruptedExchangeAtUptime >= attemptStartedAt) {
                            log(
                                "AIRPLAY: pair-setup 被本机打断（${error.message}）" +
                                    "——不计入车机拒绝，重试",
                            )
                            pairingTrouble = null
                            continue
                        }
                        val message = error.message.orEmpty()
                        val forbidden = message.contains("403")
                        val unsupported = PAIRING_UNSUPPORTED_STATUS.any { message.contains(it) }
                        log(
                            "AIRPLAY: pair-setup " +
                                when {
                                    forbidden -> "被 403 拒绝（车机不接受匿名配对——iAP2 已完成信任）→ 转已配对快路径"
                                    unsupported -> "不被支持（$message）"
                                    else -> "失败（$message）"
                                },
                        )
                        if (unsupported) {
                            pairingUnsupported = true
                            close()
                            return null
                        }
                        if (forbidden) "403" else "failed"
                    }
                if (setupStatus == "terminal") {
                    // pair-setup 被确定性拒绝且不值得走快路径（例如 MAX_PEERS / MAX_TRIES）：
                    // 继续在本轮重试只会拿到同一个错误码，直接交还调用方。
                    close()
                    return null
                }
                // 403 后旧连接的状态机不可用：换全新连接走快路径
                if (setupStatus == "403") {
                    close()
                    if (!ensureConnected(2_000)) continue
                    val fastPathTransport = TlvTransport { path, body -> postPairing(path, body) }
                    val receiverStaticKey = endpoint.publicKey?.let(::hexToBytes)
                    runCatching { onPairingProgress?.invoke(attempt, "验证配对身份") }
                    val keys = PairVerifyClient(identity, fastPathTransport, log).run(receiverStaticKey)
                    cipher = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                    log("AIRPLAY: 控制通道加密已启用（已配对快路径）")
                    // 快路径成功 = 车机其实认得我们：pair-setup 那次拒绝只是「不用再注册」，
                    // 清掉记录，避免下游把这次会话当失败去做退避。
                    pairingTrouble = null
                    return keys
                }
                if (setupStatus == "backoff") {
                    // 车机要求退避（常见于上一次 pair-setup 被打断、它刚清过 SRP 状态机）。
                    // 此时**不能**顺着往下做 pair-verify：那一步只会回 Error=2，而 Error=2 在
                    // PairingPolicy 里会被判为确定性失败，导致本轮提前结束。
                    backoffRetried = true
                    close()
                    log(
                        "AIRPLAY: pair-setup 要求退避——${PAIR_SETUP_BACKOFF_MS}ms 后重试同一阶段" +
                            "（不抢先做 pair-verify：那里只会回 Error=2，把好身份误记成「车机不认」）",
                    )
                    Thread.sleep(PAIR_SETUP_BACKOFF_MS)
                    continue
                }
                val receiverStaticKey = endpoint.publicKey?.let(::hexToBytes)
                runCatching { onPairingProgress?.invoke(attempt, "验证配对身份") }
                val keys = PairVerifyClient(identity, transport, log).run(receiverStaticKey)
                // pair-verify 之后双方立即启用加密（接收端在 M4 应答后开启）
                cipher = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                log("AIRPLAY: 控制通道加密已启用")
                pairingTrouble = null
                return keys
            } catch (rejected: PairingRejectedException) {
                // 走到这里的是 pair-verify 段的拒绝（pair-setup 段的在里层单独处理），
                // 典型现场：`pair-verify` M4 回 `{Error:2, State:4}` —— 车机不认这台手机的
                // 配对身份。旧代码把它当成功，于是派生出两把对不上的密钥，加密 SETUP 被
                // 静默丢弃 10s，最后降级明文（无共享密钥 → 没有声音、没有触摸）。
                // 但**本机打断**（端点热更新 / 重连）造成的失败不是车机的结论：尤其不能
                // 把随之而来的 Error=2 记成「确定性拒绝」。
                if (interruptedExchangeAtUptime >= attemptStartedAt) {
                    log("AIRPLAY: pair-verify 被本机打断（${rejected.message}）——不计入车机拒绝，重试")
                    pairingTrouble = null
                    continue
                }
                val trouble = troubleOf(rejected)
                pairingTrouble = trouble
                log("AIRPLAY: 配对第 $attempt 次尝试失败 - ${trouble.text}")
                if (rejected.deterministic) {
                    log("AIRPLAY: 车机确定性拒绝配对（${trouble.text}）——本轮停止重试：${trouble.advice}")
                    close()
                    return null
                }
                // 非确定性（BACKOFF/BUSY/未知码）：让车机喘一口，别 2s 一次猛刷它的状态机。
                Thread.sleep(if (rejected.code == PairingErrorCode.BACKOFF) 5_000L else 1_000L)
            } catch (error: IOException) {
                val message = error.message.orEmpty()
                if (interruptedExchangeAtUptime >= attemptStartedAt) {
                    log("AIRPLAY: 配对第 $attempt 次尝试被本机打断（$message）——不计入车机拒绝，重试")
                    pairingTrouble = null
                    continue
                }
                log("AIRPLAY: 配对第 $attempt 次尝试失败 - $message")
                if (PAIRING_UNSUPPORTED_STATUS.any { message.contains(it) }) {
                    pairingUnsupported = true
                    log("AIRPLAY: 接收端不提供 HomeKit 配对通道——停止本轮重试")
                    close()
                    return null
                }
                // 403 退避（真机抓包：车机首连被拒后需 18~20s 才进入可接受状态，
                // 期间高频重试除徒增车机负载外可能一直重置其就绪状态机）；
                // 其余失败维持快速轮询等端口开放
                Thread.sleep(pairingRetryBackoffMs(message))
            }
        }
        log("AIRPLAY: 配对最终失败（接收端 RTSP 无应答）")
        return null
    }

    /** 把带错误码的拒绝翻译成「定性结果 + 一句人话」，日志与界面共用同一份文案。 */
    private fun troubleOf(error: PairingRejectedException): PairingTrouble =
        PairingTrouble(
            stage = error.stage,
            code = error.code,
            rawCode = error.rawCode,
            deterministic = error.deterministic,
            advice = PairingPolicy.advice(error.stage, error.code),
        )

    /** 拉取并解析 /info（注意：接收端在活跃会话期间可能不应答）。 */
    fun fetchInfo(timeoutMillis: Int = 5_000): Map<*, *>? {
        if (!ensureConnected()) return null
        return try {
            val (statusLine, body) = requestInfo(timeoutMillis)
            log("AIRPLAY: ✓ /info [$statusLine] body=${body.size} 字节")
            if (body.isEmpty()) return null
            val root = BinaryPlist.parse(body)
            if (root is Map<*, *>) {
                logInfoSummary(root)
                root
            } else {
                null
            }
        } catch (error: IOException) {
            log("AIRPLAY: /info 失败 - ${error.message}")
            null
        }
    }

    /**
     * KeepAlive UDP 心跳（对照 catplay KeepAliveClient）：向车机 keepAlivePort 发 4 字节
     * 随机 UDP，每 5 秒发送，无协议应答。P3873 在低功耗保活路径上独立等待 beacon。
     */
    fun startKeepAlive(
        host: String,
        port: Int,
    ) {
        if (port <= 0) return
        val owner = socket ?: return
        val scope = scopeFor(owner) ?: return
        scope.start("airplay-keepalive", unique = true) worker@ {
            var udp: java.net.DatagramSocket? = null
            try {
                udp = java.net.DatagramSocket()
                if (!scope.own(udp)) return@worker
                val address = java.net.InetAddress.getByName(host)
                val random = SecureRandom()
                val payload = ByteArray(4)
                val packet = java.net.DatagramPacket(payload, payload.size, address, port)
                while (owns(owner, scope) && udp?.isClosed == false) {
                    random.nextBytes(payload)
                    udp.send(packet)
                    Thread.sleep(KEEPALIVE_INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
            } catch (error: IOException) {
                log("AIRPLAY: keepAlive 结束 - ${error.message}")
            } finally {
                udp?.close()
            }
        }
    }

    private enum class RequestStage { PREPARE, WRITE, WAIT_REPLY, WAIT_TIMEOUT }

    private class RequestProgress {
        var stage = RequestStage.PREPARE
        var sentAt = 0L
    }

    /** 每代一个反馈任务。P3873 在收到请求时计入会话活动，手机等不到应答不代表连接已断。 */
    fun startFeedbackLoop() = startFeedbackLoop(intervalMillis = 1_000)

    internal fun startFeedbackLoop(intervalMillis: Int) {
        require(intervalMillis > 0)
        val (owner, scope) = synchronized(connectionLock) {
            val owner = socket ?: return
            val scope = resources
            if (!owns(owner, scope) || cancelled || disposed || closingConnection || feedbackScope === scope) return
            feedbackScope = scope
            owner to scope
        }
        scope.start("airplay-feedback") {
            val progress = RequestProgress()
            var firstResponse = true
            while (owns(owner, scope) && !cancelled && !disposed && !Thread.currentThread().isInterrupted) {
                evaluateBluetoothDisable(scope)
                progress.stage = RequestStage.PREPARE
                try {
                    val response = request(
                        "POST", "/feedback", ByteArray(0), intervalMillis,
                        expectedScope = scope, progress = progress,
                    )
                    if (!owns(owner, scope) || cancelled || disposed) break
                    if (firstResponse) {
                        firstResponse = false
                        log("AIRPLAY: feedback #1 [${response.statusLine}]")
                    }
                } catch (error: IOException) {
                    // poll 已等满一周期，旧 CSeq 已撤销。迟到的应答不会投给下一轮。
                    if (progress.stage == RequestStage.WAIT_TIMEOUT) continue
                    if (progress.stage == RequestStage.WRITE && owns(owner, scope) &&
                        !cancelled && !disposed && !Thread.currentThread().isInterrupted) {
                        log("CONNECT-DIAG: feedback ended stage=WRITE error=${error.javaClass.simpleName}")
                        closeConnection(owner, scope, "feedback-write-failed")
                    }
                    break
                }
                try {
                    val delay = intervalMillis - (requestClock() - progress.sentAt)
                    if (delay > 0) Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    fun close() {
        closeConnection()
    }

    /** 先退役当前连接与资源，再锁外通知会话所有者。建链中的连接没有反馈所有者。 */
    private fun closeConnection(
        owner: Socket? = null,
        scope: ConnectionResources? = null,
        reason: String? = null,
        reader: Int? = null,
    ) {
        val (notify, retiredGeneration) = synchronized(closeLock) {
            val currentThreadInterrupted = Thread.currentThread().isInterrupted
            val (closing, callback) = synchronized(connectionLock) {
                if (owner != null && (socket !== owner || resources !== scope || closingConnection ||
                        (reader != null && readerGeneration != reader))) return
                val callback = onControlTerminated.takeIf {
                    reason != null && feedbackScope === scope && !cancelled && !disposed &&
                        !currentThreadInterrupted
                }
                lifecycleGeneration++
                closingConnection = true
                val owned = ArrayList<AutoCloseable>()
                owned.add(resources)
                socket?.let(owned::add)
                eventCommandSocket?.let(owned::add)
                iapLink?.let(owned::add)
                feedbackScope = null
                bluetoothDisableSession = null
                activeScreen = null
                socket = null
                eventCommandSocket = null
                eventCommandCipher = null
                iapLink = null
                cipher = null
                activeHost = null
                activeAddress = null
                owned to callback
            }
            try {
                onResourceModesChanged = null
                synchronized(resourceModes) {
                    modesDeclared = false
                    resourceModes.updatePhone(false)
                }
                val inFlight = pendingResponses.isNotEmpty()
                log("CONNECT-DIAG: client=${System.identityHashCode(this)} close pairing=$pairingInProgress disposed=$disposed cancelled=$cancelled pending=${pendingResponses.size}")
                // 不持有请求写锁关 socket：写阻塞时必须先关闭 IO 才能解除阻塞。
                closing.forEach { runCatching { it.close() } }
                synchronized(rtspWriteLock) {
                    readerSocket = null
                    readerThread = null
                    readerGeneration++
                }
                failAllPending("控制通道关闭")
                if (inFlight) {
                    interruptedExchangeAtUptime = requestClock()
                    if (pairingInProgress) {
                        log("AIRPLAY: 本次 close() 打断了在飞的配对交换——按本机打断处理")
                    }
                }
            } finally {
                synchronized(connectionLock) { closingConnection = false }
            }
            callback to lifecycleGeneration
        }
        if (notify != null && reason != null && synchronized(connectionLock) {
                lifecycleGeneration == retiredGeneration && resources === scope && socket == null &&
                    !cancelled && !disposed && onControlTerminated === notify
            }) {
            notify(reason)
        }
    }

    /** 永久退役实例；普通 close 仍允许同实例配对重试。 */
    fun dispose() {
        onAuthenticationComplete = null
        synchronized(connectionLock) {
            disposed = true
            cancelled = true
            onControlTerminated = null
            // 与 SETUP 的启动互斥：永久退役后不得再创建计时端口。
            timingServer.stop()
        }
        close()
        controlIapTx.shutdownNow()
    }

    /** P3873 只更新文本输入状态，每阶段用首个有效设备声明一次即可。 */
    internal fun declareInputMode(uuids: List<String>) {
        val uuid = uuids.firstOrNull { it.isNotBlank() } ?: return
        val sent =
            postEventCommand(
                linkedMapOf(
                    "type" to "hidSetInputMode",
                    "params" to linkedMapOf("hidInputMode" to 0L, "uuid" to uuid),
                ),
            )
        log("AIRPLAY: hidSetInputMode(事件通道) uuid=$uuid mode=0 ok=$sent")
    }

    // ---- 事件通道命令发送（对照 DiPlay sendCommandLocked）----
    // 车机命令双向都走事件通道 socket 上的 POST /command（不是 RTSP 控制连接！）：
    // iAPSendMessage（虚拟链路字节）、hidSetInputMode、modesChanged 等。
    // 异步 fire-and-forget：不等应答（DiPlay 同款写法），独立 CSeq 计数。

    @Volatile
    private var eventCommandSocket: Socket? = null

    /** null = 明文事件通道（et=NONE 的老车机会话，catplay `EventsServer::unencrypted`）。 */
    @Volatile
    private var eventCommandCipher: ControlCipher? = null

    private val eventCommandLock = Any()
    private var eventCseq = 0

    /** 未知请求（非 /command 的合法请求）累计数：前 10 条留痕后静默。 */
    @Volatile
    private var unknownEventRequests = 0

    /** 无法解析的 /command 按长度和前八字节去重，最多保留四种。 */
    private val badEventSignatures = LinkedHashSet<String>()

    /** 事件通道建立后由 connectEventChannel 调用。cipher=null 表示明文通道。 */
    private fun registerEventCommandChannel(socket: Socket, cipher: ControlCipher?, scope: ConnectionResources): Boolean {
        val previous = synchronized(connectionLock) {
            if (resources !== scope || scope.isClosed) return false
            eventCommandSocket.also {
                eventCommandSocket = socket
                eventCommandCipher = cipher
            }
        }
        if (previous !== socket) runCatching { previous?.close() }
        return true
    }

    /** 在事件通道上发 POST /command（通道加密时加密）。通道未就绪时返回 false。 */
    fun postEventCommand(command: Map<String, Any?>): Boolean {
        val socket = eventCommandSocket ?: return false
        val cipher = eventCommandCipher
        return try {
            synchronized(eventCommandLock) {
                eventCseq++
                val body = BinaryPlist.encode(command)
                val head =
                    "POST /command RTSP/1.0\r\n" +
                        "Content-Type: application/x-apple-binary-plist\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "CSeq: $eventCseq\r\n\r\n"
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                io.github.shaonialife.carptocar.util.RtspDump.tx("POST /command", head, body)
                SessionTrace.rtsp(
                    SessionTrace.Dir.TX,
                    "airplay-event",
                    head,
                    body,
                )
                val bytes = cipher?.encrypt(plaintext) ?: plaintext
                socket.getOutputStream().apply {
                    write(bytes)
                    flush()
                }
            }
            true
        } catch (error: IOException) {
            log("EVENT: 命令发送失败 - ${error.message}")
            false
        }
    }

    /**
     * 事件通道请求应答：只对**车机的请求**回 RTSP/1.0 200 OK，并 echo 其 CSeq
     * （DiPlay buildResponse 同款，对照 RtspMessage.kt:76）。踩坑记录（2026-10-11）：
     * 此前对一切入向消息都回 200——对"应答"回应答与 DiPlay 形成乒乓：DiPlay 把我们的
     * 多余应答解析成请求（"RTSP/1.0" 当 method 剥掉后 protocol 取到第三 token），
     * 回出畸形行 "OK 200 OK"；我们再回 → 无限回声，日志雪崩且空耗加密通道。
     * 通道写与 postEventCommand 共用一把锁，避免两线程加密帧交叉。
     */
    private fun respondEventRequest(cseq: String?) {
        val socket = eventCommandSocket ?: return
        val cipher = eventCommandCipher
        try {
            synchronized(eventCommandLock) {
                val head =
                    "RTSP/1.0 200 OK\r\nContent-Length: 0\r\n" +
                        (cseq?.let { "CSeq: $it\r\n" } ?: "") + "\r\n"
                SessionTrace.rtsp(SessionTrace.Dir.TX, "airplay-event", head)
                val plaintext = head.toByteArray(Charsets.US_ASCII)
                socket.getOutputStream().apply {
                    write(cipher?.encrypt(plaintext) ?: plaintext)
                    flush()
                }
            }
        } catch (_: IOException) {
        }
    }

    private val resourceModes = ResourceModes()
    private var modesDeclared = false
    private val modeWriteLock = Any()
    private val modeUpdateQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var modeAttemptedVersion = -1L
    @Volatile internal var onResourceModesChanged: (() -> Unit)? = null
    internal fun markRealSourceStarted(): Boolean = resourceModes.markSourceStarted()
    internal val realSourceStarted: Boolean get() = resourceModes.sourceStarted
    internal fun screenRecoveryAllowed(): Boolean = resourceModes.canRecoverScreen()

    internal fun onNavigationChanged() {
        synchronized(resourceModes) {
            // 配对阶段只更新状态，首次声明之前不主动发包。
            if (!resourceModes.updateNavigation(navigationSource()) || !modesDeclared) return
        }
        scheduleModeUpdate()
    }

    internal fun handleModeChange(command: Map<*, *>) {
        resourceModes.change((command["params"] as? Map<*, *>) ?: command)
        log("RESOURCE-DIAG: change version=${resourceModes.snapshot().version} screenRecoveryAllowed=${screenRecoveryAllowed()}")
        scheduleModeUpdate()
    }
    internal fun handleRequestUi() {
        resourceModes.requestUi()
        log("RESOURCE-DIAG: requestUI version=${resourceModes.snapshot().version}; temporary borrowers retained")
        scheduleModeUpdate()
    }
    private fun scheduleModeUpdate() {
        val owner = socket ?: return
        val generation = lifecycleGeneration
        val scope = resources
        if (!modeUpdateQueued.compareAndSet(false, true)) return
        val current = { socket === owner && !owner.isClosed && !cancelled && !disposed && lifecycleGeneration == generation && !scope.isClosed }
        val thread = scope.start("airplay-resource-modes") {
            try {
                while (current()) {
                    val snapshot = synchronized(modeWriteLock) {
                        if (!current()) return@start
                        val latest = resourceModes.snapshot()
                        val ok = sendModes(latest)
                        modeAttemptedVersion = latest.version
                        log("RESOURCE-DIAG: response version=${latest.version} transportAccepted=$ok; peer display unconfirmed")
                        latest
                    }
                    if (current()) onResourceModesChanged?.invoke()
                    if (resourceModes.snapshot().version == snapshot.version) break
                }
            } finally {
                modeUpdateQueued.set(false)
                if (current() && resourceModes.snapshot().version != modeAttemptedVersion) scheduleModeUpdate()
            }
        }
        if (thread == null) modeUpdateQueued.set(false)
    }
    /** Q4 实车要求先声明资源再 SETUP 屏幕流，否则返回 400。 */
    fun assertModes(): Boolean = synchronized(modeWriteLock) {
        val snapshot = synchronized(resourceModes) {
            modesDeclared = true
            resourceModes.updateNavigation(navigationSource())
            resourceModes.snapshot()
        }
        sendModes(snapshot)
    }
    internal fun assertSourceScreenModes(): Boolean = synchronized(modeWriteLock) {
        if (!resourceModes.prepareScreenRecovery()) false else sendModes(resourceModes.snapshot())
    }
    private fun sendModes(snapshot: ResourceModes.Snapshot): Boolean {
        val body = BinaryPlist.encode(linkedMapOf("type" to "modesChanged", "params" to snapshot.params))
        return try {
            val (statusLine, _) = request("POST", "/command", body, contentType = "application/x-apple-binary-plist")
            log("AIRPLAY: modesChanged version=${snapshot.version} resources=${snapshot.params["resources"]} appStates=${snapshot.params["appStates"]} [$statusLine]")
            statusLine.contains("200")
        } catch (error: IOException) {
            log("AIRPLAY: modesChanged 失败 - ${error.message}")
            false
        }
    }

    /**
     * SETUP #1：发送会话信息，接收 eventPort/timingPort/enabledFeatures。
     *
     * features 必须发「完整 iPhone 能力清单」：接收端计算
     * enabledFeatures = 车机支持 ∩ 手机提议，**不在提议里的能力一律不启用**。
     * 2026-10-11 奥迪实测教训：只提议 ["videoPlayback"] 时车机返回
     * enabledFeatures=[]（视频管线未启用），随后的屏幕流 SETUP 被 400。
     * 清单对照 catplay（真车验证的发送端，含 viewAreas/uiContext 等视频必需项）。
     */
    fun runSetup(): SetupInfo? = runSetup(::setupDeviceId)

    internal fun runSetup(resolveDeviceId: () -> String): SetupInfo? {
        val setupGeneration = lifecycleGeneration
        val setupScope = resources
        log("CONNECT-DIAG: client=${System.identityHashCode(this)} setup-start encrypted=${cipher != null} cancelled=$cancelled disposed=$disposed")
        // 计时端口：catplay 真车实现始终绑定真实 UDP timing server 通告给车机
        // （媒体时钟同步源）；timingPort=0 曾是我们的屏幕流 400 头号嫌疑。
        val timingPort = synchronized(connectionLock) {
            if (cancelled || disposed || Thread.currentThread().isInterrupted) return null
            if (timingServer.start()) timingServer.port else 0
        }
        if (timingPort == 0) {
            log("AIRPLAY: 计时服务未启动（继续，但媒体时钟无法同步）")
        }
        val deviceId = resolveDeviceId()
        val handoff = BluetoothDisableSession(setupScope, deviceId)
        val body = buildSessionSetupBody(deviceId, timingPort, encrypted = cipher != null)
        log(
            "AIRPLAY: 初始 SETUP body=${body.size}B timingPort=$timingPort " +
                "deviceID=$deviceId 加密=${if (cipher != null) "是" else "否（et=NONE）"}",
        )
        val response =
            try {
                // 请求 URI 用相对路径 `/setup`（catplay AirPlayRtspClient::initial_setup 同款）：
                // 部分老固件（210.81 时代）只认相对 URI，发绝对 `rtsp://host:port/` 会 404/400。
                request(
                    "SETUP",
                    "/setup",
                    body,
                    contentType = "application/x-apple-binary-plist",
                    expectedScope = setupScope,
                    beforeWrite = {
                        // 同一 TCP 上重新 SETUP 也必须先退役旧命令及其应答。
                        synchronized(connectionLock) {
                            if (!setupOwnerAlive(setupGeneration)) throw IOException("SETUP 所属连接已退役")
                            bluetoothDisableSession = handoff
                        }
                    },
                )
            } catch (error: IOException) {
                log("AIRPLAY: SETUP 失败 - ${error.message}")
                return null
            }
        val (statusLine, responseBody) = response
        if (!statusLine.contains("200")) {
            log("AIRPLAY: SETUP 应答 [$statusLine]（自报 deviceID=$deviceId）")
            // 接收端拒绝时**必须**把响应头与正文打出来：403 的成因（设备过滤 /
            // 不接受加密会话 / 已在会话中）只能从接收端的措辞区分，只打状态行
            // 等于把排障信息丢掉（2026-10-24 WinPlay 403 无法归因即此）。
            runCatching {
                log("AIRPLAY: SETUP 响应头 ${response.diagnosticHead}")
                if (responseBody.isNotEmpty()) {
                    val text =
                        responseBody
                            .toString(Charsets.UTF_8)
                            .filter { it == '\n' || it == '\r' || it in ' '..'~' }
                            .take(300)
                    log(
                        "AIRPLAY: SETUP 响应体 ${responseBody.size}B 文本=" +
                            (text.ifBlank { "(非文本)" }) +
                            " hex=" + responseBody.take(96).joinToString(" ") { "%02x".format(it) },
                    )
                }
            }
            if (statusLine.contains("403")) {
                // 403 的两类成因按可能性排序：设备过滤（WinPlay 等「只接受指定
                // iPhone」）最常见，其次是接收端不接受的配对/信任状态。把本机
                // 蓝牙地址直接打出来，用户对照接收端设置即可自查。
                log(
                    "AIRPLAY: 403 排查——接收端若启用了设备过滤，请在接收端选择本机蓝牙地址 " +
                        "$deviceId" +
                        if (deviceId == DeviceIdentity.PLACEHOLDER_MAC) {
                            "（当前是占位值：未能解析真实蓝牙 MAC）"
                        } else {
                            ""
                        },
                )
            }
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody)
            } catch (error: IllegalArgumentException) {
                log("AIRPLAY: SETUP 应答 plist 解析失败（${responseBody.size} 字节）")
                null
            } as? Map<*, *>
        if (root == null) {
            log("AIRPLAY: SETUP 应答不是字典")
            return null
        }
        // 画布与音频配置固定。显示 UUID 和 HID 描述符取自当前会话。
        val (infoStatus, infoMap) = loadInfoWithDiagnostics()
        if (!checkSetupOwner(setupGeneration, "after-info")) return null
        synchronized(resourceModes) {
            resourceModes.initializeAppStates(infoMap?.get("modes") as? Map<*, *>, navigationSource())
        }
        val display = (infoMap?.get("displays") as? List<*>)?.firstOrNull() as? Map<*, *>
        val displayUuid = display?.get("uuid") as? String
        val parsedHidUuids = ArrayList<String>()
        // uuid → HID 描述符（媒体键记录需按下标取 Usage，触摸记录不需要但一并留存）
        val parsedHidDescriptors = HashMap<String, ByteArray>()
        infoMap?.let { root ->
            val summarizedLists = setOf("displays", "audioFormats", "audioLatencies")
            val summary =
                root.entries.joinToString("; ") { (key, value) ->
                    if (key in summarizedLists) "$key=[${(value as? List<*>)?.size ?: "?"}项]" else "$key=${value.toString().take(200)}"
                }
            log("AIRPLAY: /info 字段: $summary")
            for (hidKey in listOf("hidDevices", "hids", "hid")) {
                (root[hidKey] as? List<*>)?.forEachIndexed { index, h ->
                    log("AIRPLAY: /info $hidKey[$index]=$h")
                    if (h is Map<*, *>) {
                        // 奥迪实测：uuid 是字符串 "0"/"1"（13:38 诊断 uuidClass=String）；
                        // DiPlay 是整数。统一转字符串，hidSetInputMode/hidSendReport 原样回传
                        val uuid =
                            when (val raw = h["uuid"]) {
                                is Number -> raw.toString()
                                is String -> raw
                                else -> null
                            }
                        if (uuid != null) parsedHidUuids += uuid
                        (h["hidDescriptor"] as? ByteArray)?.let { descriptor ->
                            log(
                                "AIRPLAY: hidDescriptor[$index] ${descriptor.size}B hex=" +
                                    descriptor.take(96).joinToString(" ") { "%02x".format(it) },
                            )
                            // 媒体键（Consumer Control）的 Usage 数组顺序只能从描述符得到：
                            // Array 报告的字节是「下标」而非 Usage ID（见 ConsumerKeys 注释）
                            if (uuid != null) parsedHidDescriptors[uuid] = descriptor
                        }
                    }
                }
            }
        }
        log("AIRPLAY: hidDevices 解析结果 uuids=$parsedHidUuids")
        val info =
            SetupInfo(
                eventPort = portOf(root["eventPort"]),
                timingPort = portOf(root["timingPort"]),
                keepAlivePort = root["keepAlivePort"]?.let(::portOf)?.takeIf { it != 0 },
                enabledFeatures = (root["enabledFeatures"] as? List<*>)?.map { it.toString() }.orEmpty(),
                displayUuid = displayUuid,
                hidDeviceUuids = parsedHidUuids,
                hidDescriptors = parsedHidDescriptors,
            )
        synchronized(connectionLock) {
            if (!checkSetupOwner(setupGeneration, "publish")) return null
            if (bluetoothDisableSession !== handoff || resources !== setupScope) return null
            // bluetoothIDs 是车机能力声明。命令只能使用手机本轮 SETUP 的原始 deviceID。
            if (statusLine.split(' ').getOrNull(1) == "200" && infoStatus.split(' ').getOrNull(1) == "200" &&
                DeviceIdentity.normalize(deviceId) != null &&
                (infoMap?.get("bluetoothIDs") as? List<*>)?.any { it is String && DeviceIdentity.normalize(it) != null } == true
            ) {
                handoff.setup = info
            }
            navigationUnavailableReason = null
        }
        log(
            "AIRPLAY: ✓ SETUP 完成 eventPort=${info.eventPort} timingPort=${info.timingPort} " +
                "keepAlive=${info.keepAlivePort ?: "无"} features=${info.enabledFeatures} " +
                "display=${Q4HeadUnit.display} displayUuid=${info.displayUuid}",
        )
        return info
    }

    /**
     * 拉 `/info` 并做完整取证（状态行 / body 长度 / 解析异常 / 原始 hex）。
     *
     * 此前的写法是 `catch (_: Exception) { null }`——车机一拒绝就彻底静默（2026-10-20
     * 宝马 iD9：`/info 字段` 那行日志根本没出现，只有 `uuids=[]` 和 `displayUuid=null`）。
     * 会话内被拒时再补一次**独立短连接**探测：接收端的 AirPlay 服务通常允许未绑定
     * 会话的 `/info`（能力查询），而活跃会话内的 `/info` 反而常被按 455/403 拒掉。
     */
    private fun loadInfoWithDiagnostics(): Pair<String, Map<*, *>?> {
        var statusLine = "未请求"
        var body = ByteArray(0)
        try {
            val first = requestInfo()
            statusLine = first.statusLine
            body = first.body
            if (!statusLine.contains("200") || body.isEmpty()) {
                log("AIRPLAY: /info 首次 [$statusLine] body=${body.size}B → 800ms 后重试一次")
                Thread.sleep(800)
                ensureConnected(2_000)
                val retry = requestInfo(5_000)
                log("AIRPLAY: /info 重试 [${retry.statusLine}] body=${retry.body.size}B")
                if (retry.statusLine.contains("200") && retry.body.isNotEmpty()) {
                    statusLine = retry.statusLine
                    body = retry.body
                }
            }
        } catch (error: Exception) {
            log("AIRPLAY: /info 请求异常 - ${error.javaClass.simpleName}: ${error.message}")
        }
        parseInfoBody(statusLine, body)?.let { return statusLine to it }
        scheduleSideProbe()
        return statusLine to null
    }

    /**
     * 延后 [delayMillis] 再走侧信道 `/info`。
     *
     * 为什么不当场探：会话刚建立的头 20 秒正是最关键取证窗口（车机订阅、每秒 `/command`、
     * 隧道 CSM）。万一副连接让车机把主会话拆了，我们就丢掉整轮证据。延后探测即使出事，
     * 也能带着完整日志回来定位。
     *
     * 探到 HID 设备时补发输入模式。本轮显示屏几何保持不变。
     */
    private fun scheduleSideProbe(delayMillis: Long = 25_000) {
        val owner = socket ?: return
        val scope = scopeFor(owner) ?: return
        scope.start("info-side-probe") {
                try { Thread.sleep(delayMillis) } catch (_: InterruptedException) { return@start }
                if (!owns(owner, scope)) return@start
                val info = probeInfoOnSideConnection(scope = scope) ?: return@start
                if (!owns(owner, scope)) return@start
                val uuids =
                    (info["hidDevices"] as? List<*>).orEmpty().mapNotNull { entry ->
                        val hid = entry as? Map<*, *> ?: return@mapNotNull null
                        when (val raw = hid["uuid"]) {
                            is Number -> raw.toString()
                            is String -> raw
                            else -> null
                        }
                    }
                if (uuids.isEmpty()) {
                    log("AIRPLAY: 侧信道 /info 成功但车机未声明 HID 设备 → 触摸不走 AirPlay HID 通路")
                    return@start
                }
                log("AIRPLAY: 侧信道拿到 HID 设备 → 补发 hidSetInputMode")
                runCatching { declareInputMode(uuids) }
        }
    }

    /** `/info` 报文 → 字典。失败时把原因与原始 hex 落日志。 */
    private fun parseInfoBody(
        statusLine: String,
        body: ByteArray,
    ): Map<*, *>? {
        log("AIRPLAY: /info 应答 [$statusLine] body=${body.size}B")
        if (body.isEmpty()) return null
        val info =
            try {
                val result = BinaryPlist.parseRecovered(body)
                result.note?.let { log("AIRPLAY: /info $it") }
                result.value as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                log("AIRPLAY: /info plist 解析失败 - ${error.message}")
                log("AIRPLAY: /info 原始体（${body.size}B）hex=" + hexDump(body, 320))
                null
            }
        if (info == null) return null
        logInfoSummary(info)
        return info
    }

    /**
     * 独立短连接探测 `/info`（不加密、不带会话）：会话内被拒时的兜底。
     *
     * 只新建一条 TCP，发 `GET /info` 读完一条报文就关闭——不碰控制通道的状态机，
     * 车机若不认（455/403/超时）只是白跑一趟，不会影响已经跑起来的视频流。
     */
    private fun probeInfoOnSideConnection(timeoutMillis: Int = 4_000, scope: ConnectionResources = resources): Map<*, *>? {
        if (cancelled || disposed || Thread.currentThread().isInterrupted) return null
        val target = endpoint
        if (target.airPlayPort <= 0) return null
        val host =
            activeHost ?: EndpointHosts.candidates(target.ipAddresses).firstOrNull() ?: return null
        var probe: Socket? = null
        return try {
            log("AIRPLAY: /info 侧信道探测 → $host:${target.airPlayPort}（独立短连接，不碰会话）")
            probe = Socket()
            if (!scope.own(probe)) return null
            probe.connect(InetSocketAddress(resolveAddress(host), target.airPlayPort), timeoutMillis)
            probe.soTimeout = timeoutMillis
            val payload = BinaryPlist.encode(linkedMapOf<String, Any?>())
            val head =
                "GET /info RTSP/1.0\r\n" +
                    "CSeq: 1\r\n" +
                    "User-Agent: AirPlay/$SENDER_SOURCE_VERSION\r\n" +
                    "Content-Type: application/x-apple-binary-plist\r\n" +
                    "Content-Length: ${payload.size}\r\n\r\n"
            probe.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII) + payload)
                flush()
            }
            val input = probe.getInputStream()
            val collected = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var expected = -1
            while (true) {
                val count =
                    try {
                        input.read(chunk)
                    } catch (_: java.net.SocketTimeoutException) {
                        -1
                    }
                if (count < 0) break
                collected.write(chunk, 0, count)
                val bytes = collected.toByteArray()
                if (expected < 0) {
                    val separator = indexOf(bytes, HEAD_SEPARATOR)
                    if (separator >= 0) {
                        val (_, contentLength) =
                            parseRtspHead(String(bytes, 0, separator, Charsets.ISO_8859_1))
                        expected = separator + HEAD_SEPARATOR.size + contentLength
                    }
                }
                if (expected >= 0 && bytes.size >= expected) break
            }
            val bytes = collected.toByteArray()
            val separator = indexOf(bytes, HEAD_SEPARATOR)
            if (separator < 0) {
                log("AIRPLAY: /info 侧信道无有效应答（${bytes.size}B，车机可能只服务已绑定会话）")
                return null
            }
            val headText = String(bytes, 0, separator, Charsets.ISO_8859_1)
            val (line, contentLength) = parseRtspHead(headText)
            val bodyStart = separator + HEAD_SEPARATOR.size
            val infoBody = bytes.copyOfRange(bodyStart, minOf(bodyStart + contentLength, bytes.size))
            return parseInfoBody("侧信道 $line", infoBody)
        } catch (error: Exception) {
            log("AIRPLAY: /info 侧信道失败 - ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            probe?.let { scope.release(it) }
            runCatching { probe?.close() }
        }
    }

    class SetupInfo(
        val eventPort: Int,
        val timingPort: Int,
        val keepAlivePort: Int?,
        val enabledFeatures: List<String>,
        val displayUuid: String?,
        val hidDeviceUuids: List<String> = emptyList(),
        /**
         * uuid → HID 描述符。媒体键（Consumer Control）的 Array 报告字节是 Usage 数组下标，
         * 必须解析描述符才能得到正确映射（奥迪实测：按下「下一首」收 0x05=usages[5]=0xB5）。
         */
        val hidDescriptors: Map<String, ByteArray> = emptyMap(),
    )

    /** 屏幕流协商结果。 */
    class ScreenStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        /** 帧加密方式：ChaCha20（已配对）或 AES-128-CTR（未配对会话）。 */
        val cipher: StreamFrameCipher,
    )

    private var sendIapCount = 0

    /**
     * 手机→车机 iAP2 消息：事件通道 iAPSendMessage 命令（对照 DiPlay sendIapMessage，
     * params 信封 + data 字节，catplay CommandIApSendMessage 同款）。
     */
    fun sendIap(data: ByteArray): Boolean {
        val sent =
            postEventCommand(
                linkedMapOf(
                    "type" to "iAPSendMessage",
                    "params" to linkedMapOf<String, Any?>("data" to data),
                ),
            )
        sendIapCount++
        if (sendIapCount <= 10) {
            log(
                "IAPLINK: tx(事件通道) ${data.size}B ok=$sent hex=" +
                    data.joinToString(" ") { "%02x".format(it) }.take(120),
            )
        }
        return sent
    }

    // ---- 事件通道上的虚拟 iAP2 链路 ----
    //
    // P3873 不支持 type 130。实际链路在事件通道收包，在控制通道发包。

    @Volatile
    private var iapLink: VirtualIap2Link? = null

    /**
     * 车机媒体键回调（方向盘/面板的上一曲、下一曲）。
     *
     * 通路：事件通道 → iAPSendMessage → iAP2 控制会话 `0x6802 AccessoryHIDReport`
     * → [ConsumerKeys] 映射成 Android KeyEvent → 本回调。由 SessionController 注入
     * `dispatchMediaKey`（与 HID 直投那条路合并处理）。
     */
    var onMediaKey: ((Int) -> Unit)? = null

    /**
     * 车机 HID 报告「全松开」时本次释放的 usage 集合（1.2.22）。
     *
     * 由 [VirtualIap2Link] 在状态式报告的下跳沿给出，SessionController 据此判断是否
     * 需要给语音键补 `KEYCODE_VR_STOP`（仅长按时）。
     */
    var onHidKeysReleased: ((Set<Int>) -> Unit)? = null

    /**
     * 「正在播放」信息提供者（歌名/歌手/专辑/播放状态），供虚拟 iAP2 链路的 0x5001
     * NowPlayingUpdate 使用。由 SessionController 在会话建立时注入（数据源 = CarLife
     * 内置播放器经 0x10035 推来的歌名）。null = 始终发空态。
     */
    var nowPlayingSource: (() -> CarPlayNowPlaying?)? = null

    @Volatile internal var authenticationFailed = false
        private set
    @Volatile internal var onAuthenticationComplete: (() -> Unit)? = null

    private fun completeMfiIfCurrent(owner: Socket, scope: ConnectionResources, generation: Long) {
        val notify = synchronized(closeLock) {
            if (!owns(owner, scope) || lifecycleGeneration != generation || cancelled || disposed || authenticationFailed) return
            onAuthenticationComplete
        }
        notify?.invoke()
    }

    private fun failMfiIfCurrent(owner: Socket, scope: ConnectionResources, generation: Long) {
        synchronized(closeLock) {
            if (!owns(owner, scope) || lifecycleGeneration != generation || cancelled || disposed || authenticationFailed) return
            // VirtualIap2Link 已关闭认证失败的隧道。已有 RTSP 和媒体流保留各自的生命周期。
            authenticationFailed = true
        }
    }

    /** 虚拟链路唯一实例（出站路由/三形态语义见 [VirtualIap2Link]）。 */
    private fun obtainIapLink(): VirtualIap2Link =
        iapLink ?: synchronized(this) {
            val scope = resources
            val owner = socket
            val generation = lifecycleGeneration
            iapLink
                ?: VirtualIap2Link(
                    log = { line -> log(line) },
                    sendEventIap = ::sendIap,
                    sendControlIap = ::postControlIap,
                    alive = { resources === scope && !scope.isClosed && socket?.isClosed == false },
                    nowPlayingProvider = { nowPlayingSource?.invoke() },
                    onAuthenticationFailure = {
                        scope.start("airplay-mfi-failure") {
                            if (owner != null) failMfiIfCurrent(owner, scope, generation)
                        }
                    },
                    onAuthenticationComplete = {
                        scope.start("airplay-mfi-complete") {
                            if (owner != null) completeMfiIfCurrent(owner, scope, generation)
                        }
                    },
                ).also {
                    if (context != null) it.attachPhoneSource(AndroidPhoneSource(context.applicationContext, log)) { active ->
                        val publish = synchronized(resourceModes) {
                            generation == lifecycleGeneration && resources === scope && !scope.isClosed &&
                                resourceModes.updatePhone(active) && modesDeclared
                        }
                        if (publish) scheduleModeUpdate()
                    }
                    if (!scope.own(it) || resources !== scope) { it.close(); return@also }
                    it.onMediaKey = { keyCode -> onMediaKey?.invoke(keyCode) }
                    it.onHidKeysReleased = { usages -> onHidKeysReleased?.invoke(usages) }
                    it.begin()
                    iapLink = it
                }
        }

    /** 车机 iAPSendMessage 字节入口（SessionController 事件命令处理器调用）。 */
    fun onIapEventBytes(data: ByteArray) {
        obtainIapLink().onCarBytes(data)
    }

    /**
     * iAP2 控制会话是否已就绪（链路 NORMAL **且** MFi 应答完成）。
     *
     * 未建链路时返回 false——不在这里 `obtainIapLink()`，否则一个只读判断会把
     * 链路提前创建出来，改变 `armMib3` 的布防时机。
     */
    val controlSessionReady: Boolean
        get() = iapLink?.controlSessionReady == true

    /** 只在当前传输仍可用时等待 iAP2。超时由屏幕激活和音频协商各自处理。 */
    fun awaitControlSession(timeoutMs: Long, current: () -> Boolean): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            if (!current() || !controlConnectionAlive) return false
            if (controlSessionReady) return true
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return current() && controlConnectionAlive && controlSessionReady
    }

    /** 歌名变化时主动补推一次 0x5001（见 [VirtualIap2Link.pushNowPlaying]）。 */
    fun pushNowPlaying(newTurn: Boolean = false) {
        // 媒体轮询不得在断开后创建新的虚拟链路/节拍线程。
        iapLink?.pushNowPlaying(newTurn)
    }

    /**
     * MIB3 布防：屏幕流 SETUP 成功后调用——主动经**控制通道** POST /command 发一次
     * DETECT，随后等车机 SYN（真机 Frida 时序，详见 [VirtualIap2Link.armMib3]）。
     * 明文会话（pre-HomeKit 老车机）没有 WiFi 隧道语义，跳过。
     */
    private fun armMib3VirtualLink() {
        if (cipher == null) return
        obtainIapLink().armMib3()
    }

    /**
     * 控制通道 iAPSendMessage 出站（MIB3）：手机侧 iAP2 链路帧**必须**走 RTSP 控制
     * 连接上的 POST /command——写在事件通道上时 MIB3 根本不读（DiPlay 宽容，奥迪
     * 不宽容；AADisplay Frida 结论）。串行执行器：不阻塞链路节拍线程，与
     * /feedback 心跳共用 request() 的 CSeq/写锁（线程安全设计见 AirPlayClient）。
     */
    private val controlIapTx =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "mib3-iap-tx").apply { isDaemon = true }
        }

    fun postControlIap(frame: ByteArray) {
        val scope = resources
        if (disposed || cancelled || scope.isClosed) return
        try {
            controlIapTx.execute {
                if (disposed || cancelled || resources !== scope || scope.isClosed) return@execute
                try {
                    val body =
                        BinaryPlist.encode(
                            linkedMapOf(
                                "type" to "iAPSendMessage",
                                "params" to linkedMapOf<String, Any?>("data" to frame),
                            ),
                        )
                    val (statusLine, reply) =
                        request(
                            "POST",
                            "/command",
                            body,
                            contentType = "application/x-apple-binary-plist",
                            expectedScope = scope,
                            traceBody = !Iap2Csm.containsPhoneUpdate(frame),
                        )
                    if (statusLine.split(' ').getOrNull(1) != "200") {
                        log("IAPLINK: control tx bytes=${frame.size} status=[$statusLine] replyBytes=${reply.size}")
                    }
                    // 车机可能把链路字节直接塞在应答体里（而不是另发事件通道）：认出来就喂给
                    // 链路引擎，别让它白躺在响应里。
                    if (reply.isNotEmpty() && looksLikeIapLink(reply)) {
                        log("IAPLINK: 控制通道应答内含链路字节 ${reply.size}B → 喂给链路引擎")
                        iapLink?.onCarBytes(reply)
                    }
                } catch (error: IOException) {
                    log("IAPLINK: 控制通道 POST 失败 - ${error.message}")
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            if (!disposed) throw error
        }
    }

    /** 应答体的十六进制前缀（诊断用，截断到 24 字节）。 */
    private fun hexPrefix(
        bytes: ByteArray,
        limit: Int = 24,
    ): String = bytes.take(limit).joinToString(" ") { "%02x".format(it) } + if (bytes.size > limit) "…" else ""

    /**
     * 报文全量十六进制（故障取证用）：默认最多 480 字节、每行 48 字节。
     * 排查车机 plist 解不出来时，只给 24 字节前缀看不到出错的对象，必须给全文。
     */
    private fun hexDump(
        bytes: ByteArray,
        limit: Int = 480,
        perLine: Int = 48,
    ): String {
        if (bytes.isEmpty()) return "（空）"
        val shown = minOf(bytes.size, limit)
        val builder = StringBuilder(shown * 3)
        var index = 0
        while (index < shown) {
            if (index > 0) builder.append("\n    ")
            val end = minOf(index + perLine, shown)
            for (position in index until end) {
                builder.append("%02x".format(bytes[position]))
                if (position != end - 1) builder.append(' ')
            }
            index = end
        }
        if (bytes.size > shown) builder.append(" …（共 ${bytes.size}B，只显示前 $shown）")
        return builder.toString()
    }

    /** 应答体是否是 iAP2 链路帧（marker 0xFF55 / 同步包 0xFF5A）。 */
    private fun looksLikeIapLink(bytes: ByteArray): Boolean =
        bytes.size >= 6 &&
            bytes[0] == 0xFF.toByte() &&
            (bytes[1] == 0x5A.toByte() || bytes[1] == 0x55.toByte())

    /** 音频流协商结果（RTP over UDP；密钥同视频流规则，盐用音频连接 ID）。 */
    class AudioStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        val controlPort: Int,
        val streamKey: ByteArray,
        /** 两路 PCM 均为 48 kHz。 */
        val sampleRate: Int = 48_000,
        val latencyMs: Long = 0L,
    )

    /**
     * 端口解析：plist 端口是 u16，但部分固件按 2 字节有符号整数编码（>32767 读出为负），
     * 所以先取低 16 位再返回。
     */
    private fun portOf(value: Any?): Int {
        val raw =
            when (value) {
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull() ?: 0
                else -> 0
            }
        return raw and 0xFFFF
    }

    private companion object {
        const val RTSP_TIMEOUT_MS = 10_000

        /** 主屏视频流类型。 */
        const val SCREEN_STREAM_TYPE = 110L

        /** 主音频流类型（DiPlay STREAM_TYPE_MAIN_AUDIO；PCM 通路）。 */
        const val AUDIO_STREAM_TYPE = 100L

        /** 音频格式位：PCM 48000Hz 16bit 立体声（catplay AudioFormat 定义 1<<15）。 */
        const val AUDIO_FORMAT_PCM_48K_STEREO = 1L shl 15

        /** 音频格式位：PCM 44100Hz 16bit 立体声（1<<11；48k 不可用时的回退）。 */
        const val AUDIO_FORMAT_PCM_44K_STEREO = 1L shl 11

        /** AAC-LC 44100Hz 立体声（1<<22；catplay `AAC_LC_44100_STEREO`）。 */
        const val AUDIO_FORMAT_AAC_LC_44K_STEREO = 1L shl 22

        private const val AUDIO_TYPE_TELEPHONY = "telephony"

        /**
         * SETUP 里的 iPhone 能力清单（接收端按「车机支持 ∩ 提议」计算 enabledFeatures，
         * 缺失的能力整个功能被关——2026-10-11 奥迪实测：videoPlayback 单独提议时
         * 视频管线未启用、屏幕流 400）。清单对照 catplay 真车发送端。
         */
        val CONTROLLER_FEATURES =
            listOf(
                "uiContext",
                "viewAreas",
                "cornerMasks",
                "focusTransfer",
                "h.264Level5.1",
                "mainBuffered",
                "altScreen",
                "enhancedSiri",
                "hevc",
                "sessionManagement",
                "logTransfer",
                "iAPChannel",
                "vehicleStateProtocol",
                "videoPlayback",
            )

        /** 等车机打开 AirPlay 窗口的总时长（用户在车机上点手机图标的等待窗口）。 */
        private const val PAIRING_WINDOW_MILLIS = 120_000L

        /** 配对重试期间调用 [retryTick] 的间隔（次）：每轮回 2s，10 次 ≈ 每 20s 重新公告一次。 */
        private const val RETRY_TICK_ATTEMPTS = 10

        /** 端口每连续拒绝这么多次，就请主控「叫醒」一次车机（约 6s 一次，主控另有 10s/3 次限流）。 */
        private const val PORT_REFUSED_WAKE_EVERY = 3

        /**
         * pair-setup 回 `Error=3`（退避）后等多久再重试**同一阶段**。
         *
         * 5s 是 HomeKit 规范给的最小退避粒度，也够车机把被打断的 SRP 状态机收干净；
         * 关键是这段时间内**不要**改走 pair-verify（那条路只会回 Error=2）。
         */
        private const val PAIR_SETUP_BACKOFF_MS = 5_000L

        /** 配对接口返回这些状态时结束本轮，不改变接收端的配对策略。 */
        private val PAIRING_UNSUPPORTED_STATUS = listOf("404", "405", "455", "501")

        /** 发送端自报的 AirPlay 版本（catplay 真车验证值，iOS 15.0.2 时代；勿用车机的版本）。 */
        private const val SENDER_SOURCE_VERSION = "566.25.21"

        /**
         * UDP keepAlive 间隔。catplay 用 10s，但那是它自家接收端的口径；真车（奥迪
         * MMI 0000）看门狗同为 10s，等长即必输（sleep 抖动让心跳晚 1ms 到）。
         */
        private const val KEEPALIVE_INTERVAL_MS = 5_000L

        /** 读线程结束/连接关闭时投递给等待者的哨兵状态行（非真实 RTSP 应答）。 */
        private const val RTSP_CLOSED_MARK = "__closed__"

        /** 屏幕流延迟（catplay c2a car_manager 实测值）。 */
        private const val SCREEN_LATENCY_MS = 25L

        /** RTSP 报文头结束分隔符与头部字段正则（请求/应答两条重组路径共用，勿再内联）。 */
        private val HEAD_SEPARATOR = "\r\n\r\n".toByteArray(Charsets.US_ASCII)


        private val CSEQ_REGEX = Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)

        /** 解析 RTSP 报文头：首行 + Content-Length（两条重组路径共用）。 */
        fun parseRtspHead(headText: String): Pair<String, Int> = RtspStreamDecoder.parseHead(headText)

        fun indexOf(
            source: ByteArray,
            target: ByteArray,
        ): Int {
            outer@ for (index in 0..source.size - target.size) {
                for (offset in target.indices) {
                    if (source[index + offset] != target[offset]) continue@outer
                }
                return index
            }
            return -1
        }
    }

    /** Q4 P3873 的两个下行 PCM 流。主路和辅路的请求字段不同，端口由本次 SETUP 分配。 */
    internal fun setupQ4MediaAudio(sharedSecret: ByteArray): AudioStreamInfo? =
        setupPcm(sharedSecret, AUDIO_STREAM_TYPE)

    internal fun setupQ4AlternateAudio(sharedSecret: ByteArray): AudioStreamInfo? {
        navigationUnavailableReason = null
        return setupPcm(sharedSecret, 101L)
    }

    private fun setupPcm(sharedSecret: ByteArray, type: Long): AudioStreamInfo? {
        val latencyMs = Q4HeadUnit.PCM_PREBUFFER_MS
        val media = type == AUDIO_STREAM_TYPE
        val tag = if (media) "AUDIO" else "ALT-AUDIO-PROBE"
        fun failed(reason: String): AudioStreamInfo? {
            log("$tag: SETUP type=$type $reason")
            if (!media) navigationUnavailableReason = reason
            return null
        }

        val host = receiverHost() ?: return failed("未取得车机地址")
        val connectionId = (SecureRandom().nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
        val stream = linkedMapOf<String, Any>(
            "type" to type,
            "streamConnectionID" to connectionId,
            "audioFormat" to if (media) AUDIO_FORMAT_PCM_48K_STEREO else (1L shl 14),
        )
        if (media) stream["audioType"] = "media"
        stream["audioLatencyMs"] = latencyMs
        if (media) {
            stream["input"] = false
            stream["supportsRTPPacketRedundancy"] = false
            stream["supportsHighAccuracyTimestamps"] = false
            stream["spf"] = AudioSender.SAMPLES_PER_PACKET.toLong()
        }
        val body = BinaryPlist.encode(linkedMapOf("streams" to listOf(stream)))
        log("$tag: SETUP type=$type PCM48 s16 channels=${if (media) 2 else 1} latencyMs=$latencyMs")
        val started = requestClock()
        return try {
            val (status, response) = request(
                "SETUP",
                "rtsp://$host:${endpoint.airPlayPort}/",
                body,
                timeoutMillis = if (media) 8_000 else 3_000,
                contentType = "application/x-apple-binary-plist",
            )
            val elapsed = requestClock() - started
            val code = status.split(' ').getOrNull(1)
            if (code != "200") return failed("车机拒绝音频 SETUP（$code，${elapsed}ms）")
            val reply = BinaryPlist.parse(response) as? Map<*, *>
            val audio = (reply?.get("streams") as? List<*>)
                ?.filterIsInstance<Map<*, *>>()
                ?.singleOrNull {
                    (it["type"] as? Number)?.toLong() == type &&
                        (it["streamConnectionID"] as? Number)?.toLong() == connectionId
                } ?: return failed("车机应答未匹配本次音频流")
            val port = portOf(audio["dataPort"])
            if (port == 0) return failed("车机未分配音频端口")
            val controlPort = portOf(audio["controlPort"])
            val streamKey = AirPlayCrypto.hkdfSha512(
                sharedSecret,
                "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            )
            log("$tag: SETUP type=$type accepted=true dataPort=$port controlPort=$controlPort elapsedMs=$elapsed")
            AudioStreamInfo(connectionId, port, controlPort, streamKey, latencyMs = latencyMs)
        } catch (error: IOException) {
            failed("音频 SETUP 通信失败（${error.javaClass.simpleName}）")
        } catch (error: IllegalArgumentException) {
            failed("音频 SETUP 应答无效")
        }
    }

    /**
     * 车机麦克风上行**探针**：开一路 `input=true` 的音频流，只数数据报，不解密、不解码。
     *
     * 为什么先做探针而不是直接写全链路：车机 `/info` 的四路音频档都声明了输入位图
     * （compatibility `in=0x54`、default/telephony `in=0x30000050`、speechRecognition
     * `in=0x20000040`），只能证明它**声明愿意**把麦克风推给手机；**实际推不推**必须现场验。
     * 如果它根本不推，后面解密 / 解码 / 灌进 CarLife 的活全是白工。
     *
     * 输入流的端口方向与输出流**相反**：这一路是「车机 → 我们」，所以 `dataPort` /
     * `controlPort` 必须由我们在 SETUP 里声明自己的端口，车机照着这个端口往回发。
     * 也因此不能复用 [startAudioChannel]（那边我们是主动方，端口是车机给的）。
     *
     * @return 监听窗口内收到的数据报个数（0 = 车机没推）
     */
    fun probeMicrophoneInput(
        audioType: String,
        formatBit: Long,
        sampleRate: Int,
        listenMillis: Long = 6_000,
    ): Int {
        val host = endpoint.ipAddresses.firstOrNull()
        if (host == null) {
            log("MIC: 无端点地址，跳过本次探针")
            return 0
        }
        val dataSocket = runCatching { DatagramSocket(0) }.getOrNull()
        if (dataSocket == null) {
            log("MIC: 本地 UDP 端口绑定失败，跳过本次探针")
            return 0
        }
        val controlSocket = runCatching { DatagramSocket(0) }.getOrNull()
        val connectionId = (SecureRandom().nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
        return try {
            dataSocket.soTimeout = 500
            runCatching { dataSocket.receiveBufferSize = 256 * 1024 }
            controlSocket?.let {
                it.soTimeout = 500
                runCatching { it.receiveBufferSize = 64 * 1024 }
            }
            val stream =
                linkedMapOf<String, Any>(
                    "type" to AUDIO_STREAM_TYPE,
                    "streamConnectionID" to connectionId,
                    "audioFormat" to formatBit,
                    "audioType" to audioType,
                    "audioLatencyMs" to 250L,
                    // 与下行相反：这一路是车机把麦克风推给我们
                    "input" to true,
                    "dataPort" to dataSocket.localPort.toLong(),
                    "supportsRTPPacketRedundancy" to false,
                    "supportsHighAccuracyTimestamps" to false,
                )
            controlSocket?.let { stream["controlPort"] = it.localPort.toLong() }
            val body = BinaryPlist.encode(linkedMapOf("streams" to listOf(stream)))
            log(
                "MIC: 试探输入流 audioType=$audioType format=0x${formatBit.toString(16)} " +
                    "${sampleRate}Hz 本机 dataPort=${dataSocket.localPort}" +
                    " controlPort=${controlSocket?.localPort}",
            )
            val (statusLine, responseBody) =
                request(
                    "SETUP",
                    "rtsp://$host:${endpoint.airPlayPort}/",
                    body,
                    timeoutMillis = 8_000,
                    contentType = "application/x-apple-binary-plist",
                )
            log("MIC: SETUP [$statusLine]")
            if (!statusLine.contains("200")) {
                // 车机拒绝输入流 = 此路彻底不通，不必再看下一组组合
                log("MIC: 车机拒绝输入流——$statusLine")
                return -1
            }
            val parsed = runCatching { BinaryPlist.parse(responseBody) as? Map<*, *> }.getOrNull()
            log("MIC: SETUP 应答=$parsed")

            val deadline = SystemClock.uptimeMillis() + listenMillis
            val buf = ByteArray(4_096)
            var datagrams = 0
            var totalBytes = 0L
            while (SystemClock.uptimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                if (runCatching { dataSocket.receive(packet) }.isFailure) continue
                datagrams += 1
                totalBytes += packet.length
                if (datagrams == 1) {
                    val head =
                        buf.copyOfRange(0, minOf(16, packet.length))
                            .joinToString(" ") { "%02x".format(it) }
                    log(
                        "MIC: 首个数据报 ${packet.length}B from " +
                            "${packet.address}:${packet.port} head=$head",
                    )
                }
            }
            if (datagrams == 0) {
                log("MIC: ${listenMillis}ms 内没有数据报——这一组车机没推")
            } else {
                log("MIC: ✓ ${listenMillis}ms 内收到 $datagrams 个数据报 / $totalBytes B——车机在推麦克风")
            }
            datagrams
        } catch (error: Exception) {
            log("MIC: 探针异常 - ${error.message}")
            0
        } finally {
            runCatching { dataSocket.close() }
            runCatching { controlSocket?.close() }
        }
    }

    internal fun navigationPromptDucking(latencyMs: Long): NavigationPromptDucking {
        val scope = resources
        return NavigationPromptDucking(latencyMs) { duck ->
            val type = if (duck) "duckAudio" else "unduckAudio"
            val params = linkedMapOf<String, Any?>("durationMs" to 500L)
            if (duck) params["volume"] = -20.0
            val body = BinaryPlist.encode(linkedMapOf("type" to type, "params" to params))
            var attempted = false
            try {
                val (status, _) = request(
                    "POST", "/command", body,
                    timeoutMillis = 1_000,
                    contentType = "application/x-apple-binary-plist",
                    expectedScope = scope,
                    beforeWrite = {
                        attempted = true
                        log("NAV-PROMPT: write-attempt $type durationMs=500${if (duck) " volumeDb=-20" else ""}")
                    },
                )
                log("NAV-PROMPT: RX $type [$status]")
                status.split(' ').getOrNull(1) == "200"
            } catch (error: IOException) {
                log("NAV-PROMPT: $type result=${if (attempted) "unknown" else "not-written"}: ${error.message}")
                if (attempted) null else false
            }
        }
    }

    /**
     * SETUP #2：协商主屏视频流（type 110）。streamConnectionID 由客户端指定，
     * 两端各自按会话加密方式派生流密钥；接收端开 TCP 数据端口并在应答里返回。
     *
     * [sessionKey]：pair-verify 派生的共享密钥；null = 未配对会话（`et=NONE`），
     * 按 catplay 走 AES-128-CTR + 全零会话密钥。
     */
    fun runScreenStream(
        sessionKey: ByteArray?,
        displayUuid: String? = null,
    ): ScreenStreamInfo? = setupScreenStream(sessionKey, displayUuid, null, RTSP_TIMEOUT_MS) { true }

    /** 仅由已写失败的屏幕流发起。P3873 按类型释放，空 streams 会结束整个会话。 */
    internal fun recoverScreenStream(
        previous: ScreenStreamInfo,
        sessionKey: ByteArray?,
        displayUuid: String?,
        timeoutMillis: Int = RTSP_TIMEOUT_MS,
        current: () -> Boolean,
    ): ScreenStreamInfo? = setupScreenStream(sessionKey, displayUuid, previous, timeoutMillis, current)

    private fun setupScreenStream(
        sessionKey: ByteArray?,
        displayUuid: String?,
        previous: ScreenStreamInfo?,
        timeoutMillis: Int,
        current: () -> Boolean,
    ): ScreenStreamInfo? {
        val owner = socket ?: return null
        val scope = scopeFor(owner) ?: return null
        fun valid() = owns(owner, scope) && current()
        if (!valid()) return null
        if (previous != null) {
            val teardown = BinaryPlist.encode(mapOf("streams" to listOf(mapOf("type" to SCREEN_STREAM_TYPE))))
            val response = try {
                request("TEARDOWN", "/", teardown, timeoutMillis,
                    contentType = "application/x-apple-binary-plist", expectedScope = scope,
                    beforeWrite = {
                        if (!valid()) throw IOException("屏幕恢复已取消")
                        synchronized(connectionLock) {
                            // 只有当前流能发起一次释放。应答丢失时不能重试并误拆后继流。
                            if (!owns(owner, scope) || activeScreen !== previous) throw IOException("屏幕流已退役")
                            activeScreen = null
                        }
                    })
            } catch (_: IOException) {
                return null
            }
            if (response.statusLine.split(' ').getOrNull(1) != "200" || !valid()) return null
        }
        val random = SecureRandom()
        var connectionId: Long
        do {
            connectionId = random.nextLong() and Long.MAX_VALUE or 1L
        } while (connectionId == previous?.streamConnectionId)
        val streamUuid =
            displayUuid ?: java.util.UUID
                .randomUUID()
                .toString()
        log(
            "AIRPLAY: 主屏流 SETUP uuid=$streamUuid " +
                if (displayUuid == null) {
                    "（⚠️ /info 未提供 displayUuid，只能用随机值——车机可能收下流却不绑到任何屏）"
                } else {
                    "（来自 /info displays[].uuid）"
                },
        )
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>(
                                "type" to SCREEN_STREAM_TYPE, // 110 = 主屏（100 是音频，DiPlay 会开 UDP 端口）
                                "streamConnectionID" to connectionId,
                                // 真实 iPhone / catplay 发送端：uuid 与 latencyMs 都必带。
                                // uuid 必须是接收端 /info displays[] 声明的显示屏 UUID（真车会校验；
                                // 随机值曾致 Audi 直接 400 拆会话）。latencyMs=25 为 catplay 实测值。
                                "uuid" to streamUuid,
                                "latencyMs" to SCREEN_LATENCY_MS,
                            ),
                        ),
                ),
            )
        // 请求路径与 catplay 完全一致：流 SETUP 走 "/"（初始 SETUP 走 "/setup"）。
        // 部分接收端（Audi 固件）对路径敏感，路径不符会整包 400。
        val response =
            try {
                request(
                    "SETUP",
                    "/",
                    body,
                    timeoutMillis,
                    contentType = "application/x-apple-binary-plist",
                    expectedScope = scope,
                    beforeWrite = { if (!valid()) throw IOException("屏幕流所属会话已退役") },
                )
            } catch (error: IOException) {
                log("AIRPLAY: 流协商失败 - ${error.message}")
                return null
            }
        val (statusLine, responseBody) = response
        if (!valid()) return null
        if (statusLine.split(' ').getOrNull(1) != "200") {
            log(
                "AIRPLAY: 流协商应答 [$statusLine]（响应头：${response.diagnosticHead}）\n" +
                    "  ↳ 请求体(${body.size}B)=" + body.joinToString("") { "%02x".format(it) },
            )
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                null
            } ?: run {
                log("AIRPLAY: 流协商应答解析失败")
                return null
            }
        val streams =
            root["streams"] as? List<*> ?: run {
                log("AIRPLAY: 流协商应答缺少 streams")
                return null
            }
        val screen = streams.singleOrNull() as? Map<*, *>
        val dataPort = portOf(screen?.get("dataPort"))
        if (screen == null || dataPort == 0 ||
            ("type" in screen && (screen["type"] as? Number)?.toLong() != SCREEN_STREAM_TYPE) ||
            ("streamConnectionID" in screen && (screen["streamConnectionID"] as? Number)?.toLong() != connectionId)) {
            log("AIRPLAY: 主屏流被拒绝（streams=$streams）")
            return null
        }
        val cipher =
            if (sessionKey != null) {
                StreamFrameCipher.ChaCha(AirPlayStreamKeys.chachaStreamKey(sessionKey, connectionId))
            } else {
                val (key, iv) = AirPlayStreamKeys.aesStreamKeys(AirPlayStreamKeys.ZERO_SESSION_KEY, connectionId)
                StreamFrameCipher.AesCtr(key, iv)
            }
        log(
            "AIRPLAY: ✓ 主屏流协商成功 dataPort=$dataPort connId=$connectionId " +
                "加密=${if (cipher is StreamFrameCipher.ChaCha) "ChaCha20" else "AES-128-CTR（未配对会话）"}",
        )
        // MIB3：屏幕流 SETUP 200 拿到 dataPort 后，真机此时在控制通道发 detect（Frida
        // 时序：screen SETUP → phone detect on control → HU SYN on control）。见 armMib3VirtualLink。
        val info = ScreenStreamInfo(connectionId, dataPort, cipher)
        if (!valid()) return null
        synchronized(connectionLock) {
            if (!owns(owner, scope) || cancelled || disposed) return null
            activeScreen = info
        }
        if (previous == null) armMib3VirtualLink()
        return info
    }

    internal enum class RecordResult { ACCEPTED, REJECTED, UNCONFIRMED }

    /** 超时无法证明车机没有执行 RECORD。只有明确的错误响应才可用于判断是否重试。 */
    internal fun record(stage: String = "initial", timeoutMillis: Int = RTSP_TIMEOUT_MS): RecordResult =
        try {
            val (statusLine, _) =
                request(
                    "RECORD",
                    "/",
                    BinaryPlist.encode(linkedMapOf<String, Any?>()),
                    timeoutMillis = timeoutMillis,
                    contentType = "application/x-apple-binary-plist",
                )
            log("AIRPLAY: RECORD [$stage] $statusLine")
            when (statusLine.split(' ').getOrNull(1)?.toIntOrNull()) {
                200 -> RecordResult.ACCEPTED
                in 400..599 -> RecordResult.REJECTED
                else -> RecordResult.UNCONFIRMED
            }
        } catch (error: IOException) {
            log("AIRPLAY: RECORD [$stage] 失败 - ${error.message}")
            RecordResult.UNCONFIRMED
        }

    /**
     * Q4 后台连接实验暂停请求车机断开蓝牙。激活时不登记 readiness，
     * 因此真实源或 Wi-Fi iAP2 晚到时，反馈循环也不会补发。仅回环测试显式启用旧路径。
     */
    internal fun disableBluetoothAfterActivation(
        setup: SetupInfo,
        recordSucceeded: Boolean,
        source: () -> (() -> Boolean)?,
        workCurrent: () -> Boolean,
        beforeSend: () -> Unit = {},
        enabled: Boolean = false,
        iap2Ready: () -> Boolean = { controlSessionReady },
    ) {
        if (!recordSucceeded || !workCurrent()) return
        if (!enabled) {
            log("BT-DISABLE: paused，未请求车机断开蓝牙")
            return
        }
        val session = synchronized(connectionLock) {
            val current = bluetoothDisableSession ?: return
            if (current.setup !== setup || current.attempted.get()) return
            current.readiness = BluetoothDisableReadiness(source, workCurrent, beforeSend, iap2Ready)
            current
        }
        evaluateBluetoothDisable(session.scope)
    }

    private fun evaluateBluetoothDisable(scope: ConnectionResources) {
        val session = bluetoothDisableSession ?: return
        if (session.scope !== scope || session.attempted.get() || session.queued.get()) return
        val ready = session.readiness ?: return
        fun current() = bluetoothDisableSession === session && session.readiness === ready &&
            resources === scope && controlConnectionAlive && ready.workCurrent() && ready.iap2Ready()
        if (!current()) return
        val sourceLive = ready.source() ?: return
        if (!sourceLive() || !session.queued.compareAndSet(false, true)) return
        val worker = scope.start("airplay-disable-bluetooth") {
            try {
                val body = BinaryPlist.encode(linkedMapOf(
                    "type" to "disableBluetooth",
                    "params" to linkedMapOf("deviceID" to session.deviceId),
                ))
                val (status, _) = request(
                    "POST", "/command", body,
                    contentType = "application/x-apple-binary-plist",
                    expectedScope = scope,
                    traceBody = false,
                    beforeWrite = {
                        // 在 RTSP 写锁内复核原源和工作归属。等待期间换源不消耗本轮唯一机会。
                        if (!current() || !sourceLive()) throw IOException("蓝牙交接条件已变")
                        if (!session.attempted.compareAndSet(false, true)) throw IOException("已尝试蓝牙交接")
                        ready.beforeSend()
                        log("BT-DISABLE: request deviceIDSource=session-SETUP channel=control")
                    },
                )
                val accepted = synchronized(connectionLock) {
                    if (bluetoothDisableSession !== session || resources !== scope || !controlConnectionAlive) return@start
                    session.accepted = status.split(' ').getOrNull(1) == "200"
                    session.accepted
                }
                log("BT-DISABLE: response accepted=$accepted status=[$status]，蓝牙实际断开未确认")
            } catch (error: IOException) {
                if (session.attempted.get()) log("BT-DISABLE: request failed ${error.message}，本轮不重发")
            } finally {
                session.queued.set(false)
            }
        }
        if (worker == null) session.queued.set(false)
    }

    /**
     * 连接事件通道（接收端在 SETUP 应答的 eventPort 上等我们）。
     *
     * [sessionKey] 非 null 时用 Events 密钥加密（注意方向标签与直觉相反：接收端用
     * Events-Read 读我们的数据）；**null = 未配对会话，通道全程明文**（catplay
     * `EventsServer::unencrypted` 同款，pre-HomeKit 老车机只认这种）。
     * 读取线程把明文按 RTSP 报文重组、解析 plist 命令（如 hidSendReport 触摸）并回调 [onCommand]。
     *
     * @return true = 端口已连上且读线程已启动；false = 无 eventPort / 连不上。
     * 连接流程拿它判「半握手」：SETUP 回 200 但这里连不上，说明车机侧 CarPlay
     * 服务只答应了前半段，再往下推不会有画面（见 SessionController 的判定）。
     */
    fun connectEventChannel(
        sessionKey: ByteArray?,
        setup: SetupInfo,
        onCommand: (Map<*, *>) -> Unit = {},
    ): Boolean {
        if (setup.eventPort == 0) {
            log("EVENT: SETUP 未提供 eventPort，跳过")
            return false
        }
        val owner = socket ?: return false
        val scope = scopeFor(owner) ?: return false
        val host = receiverHost() ?: return false
        try {
            val socket = Socket()
            if (!scope.own(socket)) return false
            socket.connect(InetSocketAddress(resolveAddress(host), setup.eventPort), 5_000)
            socket.tcpNoDelay = true
            socket.soTimeout = 0 // 连接资源所有者通过 close 解除阻塞，不再每 30 秒空闲唤醒。
            // 2026-10-27 回退：控制/事件通道**不再**设 keepalive / TCP_USER_TIMEOUT。
            // 用户报「1.0.11 后车机导航播报无声」——音频数据面虽走独立 UDP，但音频 SETUP、
            // SET_PARAMETER(volume)、feedback 心跳全走这条控制通道，先在 socket 级把变量
            // 收回到与 1.0.10 完全一致的行为（视频数据口的 keepalive 保留，与音频无关）。
            log("EVENT: ✓ 已连接事件通道 $host:${setup.eventPort}（${if (sessionKey != null) "加密" else "明文"}）")
            val cipher =
                sessionKey?.let { secret ->
                    val phoneWriteKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Read-Encryption-Key".toByteArray(),
                        )
                    val phoneReadKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Write-Encryption-Key".toByteArray(),
                        )
                    ControlCipher(phoneReadKey, phoneWriteKey)
                }
            if (!registerEventCommandChannel(socket, cipher, scope)) { socket.close(); return false }
            scope.start("event-reader") {
                val accumulator = RtspStreamDecoder()
                val buffer = ByteArray(8192)
                val readCipher = cipher?.newReader()
                fun consumeEvents(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
                    for (message in accumulator.offer(bytes, offset, length)) {
                        if (!owns(owner, scope) || eventCommandSocket !== socket || socket.isClosed) return
                        // 完整会话录制：车机→手机的全部 RTSP（应答 + /command 请求）原文，
                        // 含 status 行与 CSeq——拆链前车机最后说了什么，只能从这条时间线上看。
                        SessionTrace.rtsp(
                            SessionTrace.Dir.RX,
                            "airplay-event",
                            message.head,
                            message.body,
                        )
                        val firstLine = message.firstLine
                        // (a) 状态行（"RTSP/1.0 200 OK" 等）= 车机对**我们命令**的应答：
                        //     静默跳过——不回、不记录（回应答会触发乒乓回声，见 respondEventRequest）
                        if (firstLine.startsWith("RTSP/") || firstLine.startsWith("HTTP/")) continue
                        // (b) 请求判定：方法 token + "/"-开头路径。畸形行（如 "OK 200 OK"：
                        //     第 2 token 是数字）判为非请求 → 静默丢弃，不回不记
                        val tokens = firstLine.split(" ")
                        val isRequest = tokens.size >= 2 && tokens[1].startsWith("/")
                        if (!isRequest) continue
                        // 车机请求：立即回 200（echo 请求 CSeq）；/command 走分发，其余节流留痕
                        val cseq = CSEQ_REGEX.find(message.head)?.groupValues?.get(1)
                        respondEventRequest(cseq)
                        if (!firstLine.contains("/command")) {
                            unknownEventRequests++
                            if (unknownEventRequests <= 10) {
                                log("EVENT: 未知请求 [$firstLine] body=${message.body.size}B")
                            }
                            continue
                        }
                        var commandError: String? = null
                        val parsed =
                            try {
                                val result = BinaryPlist.parseRecovered(message.body)
                                result.note?.let { note ->
                                    log("EVENT: /command 容错解析成功——$note")
                                }
                                result.value
                            } catch (error: Throwable) {
                                // 不能只 catch IllegalArgumentException：越界/长度异常若逃出
                                // 这里会直接打死事件读线程，车机会把整个会话拆掉。
                                commandError = "${error.javaClass.simpleName}: ${error.message}"
                                null
                            }
                        val command = parsed as? Map<*, *>
                        if (command == null) {
                            if (badEventSignatures.size >= 4) continue
                            val signature =
                                message.body.size.toString() + ":" + hexPrefix(message.body, 8)
                            if (badEventSignatures.add(signature)) {
                                log(
                                    "EVENT: 命令无法识别 [$firstLine] body=${message.body.size}B " +
                                        "原因=" + (commandError ?: "解析结果=${parsed?.javaClass?.simpleName}"),
                                )
                                log(
                                    "EVENT: 命令报文头=" +
                                        message.head.replace("\r\n", " | ").take(300),
                                )
                                log("EVENT: 命令报文体（${message.body.size}B）hex=" + hexDump(message.body))
                            }
                            continue
                        }
                        try {
                            onCommand(command)
                        } catch (error: Exception) {
                            log("EVENT: 命令处理异常 - ${error.message}")
                        }
                    }
                }
                val consumePlain: (ByteArray) -> Unit = { consumeEvents(it) }
                try {
                    val input = socket.getInputStream()
                    while (owns(owner, scope) && !socket.isClosed) {
                        val count = input.read(buffer)
                        if (count < 0) {
                            log("EVENT: 通道关闭（EOF）")
                            break
                        }
                        if (readCipher == null) consumeEvents(buffer, 0, count)
                        else {
                            try {
                                readCipher.offer(buffer, 0, count, consumePlain)
                            } catch (error: Exception) {
                                throw IOException("事件通道解密/解码失败", error)
                            }
                        }
                    }
                } catch (error: IOException) {
                    if (!scope.isClosed) log("EVENT: 读取结束 - ${error.message}")
                } finally {
                    runCatching { socket.close() }
                }
            } ?: return false
        } catch (error: IOException) {
            // 返回值给调用方判定「半握手」用：SETUP 回 200 但事件口拒绝连接，
            // 是车机侧 CarPlay 服务没起来的典型形态（2026-11-02 MBUX 两轮实测）。
            log("EVENT: 连接失败 - ${error.message}")
            return false
        }
        return true
    }

    /**
     * `GET /info`（catplay `AirPlayRtspClient::info` 同款）：
     * body 是**空的 bplist 字典**（不是零长度），Content-Type 必须是
     * `application/x-apple-binary-plist`。老固件（210.81 时代）对无 body/错
     * Content-Type 的 /info 会回 400/455，后续 SETUP 直接失败。
     */
    private fun requestInfo(timeoutMillis: Int = 10_000): RtspMessage =
        request(
            "GET",
            "/info",
            BinaryPlist.encode(linkedMapOf<String, Any?>()),
            timeoutMillis,
            contentType = "application/x-apple-binary-plist",
        )

    // ---- RTSP 请求 ----

    private fun ensureConnected(timeoutMillis: Int = 5_000): Boolean = ensureConnected(timeoutMillis) {}

    private fun ensureConnected(timeoutMillis: Int, allRefused: (Iap2SenderSession.CarPlayEndpoint) -> Unit): Boolean {
        val attempt = synchronized(connectionLock) {
            if (cancelled || disposed || closingConnection || Thread.currentThread().isInterrupted) return false
            if (socket?.isConnected == true && socket?.isClosed == false) return true
            if (resources.isClosed) resources = ConnectionResources()
            lifecycleGeneration to resources
        }
        // 快照端点与代数：连接期间主控可能换端点（0x4301 晚到），
        // 若用旧地址建好连接再被请求，会一直连错机器到本轮超时。
        val target = endpoint
        val generation = endpointGeneration
        val candidates = EndpointHosts.candidates(target.ipAddresses)
        if (candidates.isEmpty()) {
            log("AIRPLAY: 0x4301/ mDNS 未提供可用地址，无法连接")
            // 审计：走到了「拿不到 AirPlay 端点」这一步。新代车机（WiFi 凭据走
            // 0x4300→0x4301）唯一的地址来源就是 0x4301 或 mDNS，两者都没有就是硬缺口；
            // 老车机还多一条网关兜底（SPEC §3.4），所以这里只作 WARN 记录、不改变流程。
            ProtocolAudit.record(
                ProtocolAudit.Code.WIFI_NEW_WITHOUT_AP,
                detail = "端点无可用地址（0x4301 与 _airplay._tcp 都没给出）",
                evidence = "ssid=${target.ssid} airPlayPort=${target.airPlayPort}",
            )
            return false
        }
        if (target.airPlayPort <= 0) {
            log("AIRPLAY: 端口未知（${target.airPlayPort}），无法连接")
            return false
        }
        val failures = ArrayList<String>(candidates.size)
        var refusals = 0
        for (host in candidates) {
            if (pairingStopped() || pairingRecovery() == PairingRecovery.ABSENT) return false
            val address =
                try {
                    resolveAddress(host)
                } catch (error: Exception) {
                    failures += "$host（解析失败：${error.message}）"
                    continue
                }
            val newSocket = Socket()
            if (!attempt.second.own(newSocket)) return false
            try {
                newSocket.connect(InetSocketAddress(address, target.airPlayPort), timeoutMillis)
                if (generation != endpointGeneration) {
                    // 连接途中端点已更新：丢弃这条旧连接，下一轮按新地址重连
                    attempt.second.release(newSocket)
                    runCatching { newSocket.close() }
                    return false
                }
                // 读由独立读线程负责（阻塞等数据），请求超时由待响应表的 poll 控制；
                // 这里若留 soTimeout，读线程会周期性收到 SocketTimeoutException 而退出
                newSocket.soTimeout = 0
                // 2026-10-27 回退：控制通道保持「只做 TCP 连接、不加内核级超时」的原状
                // （见事件通道同处注释）。音频 UDP 的 dataPort/controlPort 都是由这条通道
                // 协商出来的，先排除 socket 级改动对音频通路建立的任何影响。
                val previous = synchronized(connectionLock) {
                    if (attempt.first != lifecycleGeneration || resources !== attempt.second || closingConnection ||
                        generation != endpointGeneration || cancelled || disposed ||
                        Thread.currentThread().isInterrupted) null
                    else resources.also {
                        it.release(newSocket)
                        resources = ConnectionResources().also { next -> next.own(newSocket) }
                        activeScreen = null
                        socket = newSocket
                        activeAddress = address
                        activeHost = addressLiteral(address)
                    }
                }
                if (previous == null) {
                    attempt.second.release(newSocket)
                    newSocket.close()
                    return false
                }
                previous.close()
                log("AIRPLAY: TCP 已连通 $activeHost:${target.airPlayPort} portSource=${target.airPlayPortSource}（本机 ${newSocket.localAddress.hostAddress}）")
                return true
            } catch (error: IOException) {
                attempt.second.release(newSocket)
                runCatching { newSocket.close() }
                if (GatewayRetry.isRefusal(error)) refusals++
                log("CONNECT-DIAG: tcp-failed host=$host port=${target.airPlayPort} portSource=${target.airPlayPortSource} type=${error.javaClass.simpleName} error=${error.message}")
                failures += "$host（${error.message}）"
            }
        }
        if (refusals == candidates.size) allRefused(target)
        log(
            "AIRPLAY: 连接失败 - ${failures.joinToString("；")}\n" +
                "  ↳ 若反复失败：确认手机当前连的是接收端热点 \"${target.ssid}\"，" +
                "而不是家里/公司 WiFi（绑定到的网络不对时到达不了车机网段）",
        )
        return false
    }

    /**
     * 解析连接地址。IPv6 link-local 必须带 scope（`%wlan0`）才能被 Java 使用：
     * mDNS 返回的通常是带 scope 的地址，而 0x4301 里的 `fe80::…` 不带——这里补上
     * 当前 WiFi 接口，否则 `connect` 会报 Network is unreachable。
     */
    private fun resolveAddress(host: String): InetAddress {
        val address = InetAddress.getByName(host)
        if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) {
            val zone = host.substringAfter('%', "").takeIf { it.isNotEmpty() }
            val iface = zone?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() } ?: wifiInterface()
            if (iface != null) {
                return Inet6Address.getByAddress(null, address.address, iface)
            }
        }
        return address
    }

    /** 找承载车机热点流量的接口（IPv6 link-local scope 用）。 */
    private fun wifiInterface(): NetworkInterface? {
        val candidates =
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())
        return candidates.firstOrNull { nic ->
            nic.isUp &&
                !nic.isLoopback &&
                (nic.name.startsWith("wlan") || nic.name.startsWith("ap") || nic.name.startsWith("eth"))
        } ?: candidates.firstOrNull { nic -> nic.isUp && !nic.isLoopback }
    }

    /**
     * 地址文本：IPv6 链路本地必须带 scope 才能被后续 `InetAddress.getByName` 使用。
     * 统一输出**数字 scope id**（`fe80::1%3`）——接口名形式在不同 ROM 上的解析支持不一致。
     */
    private fun addressLiteral(address: InetAddress): String {
        val text = address.hostAddress ?: return address.toString()
        if (address is Inet6Address && address.scopeId != 0) {
            return "${text.substringBefore('%')}%${address.scopeId}"
        }
        return text
    }

    private fun post(
        path: String,
        body: ByteArray,
    ): ByteArray {
        val (statusLine, responseBody) = request("POST", path, body)
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    /**
     * 配对请求（pair-setup / pair-verify）：Apple 客户端与 catplay PairingHelperTx 同款头。
     * carplay 真车实测（catplay TX 方向工作于真实车机）：
     *  - Content-Type: application/pairing+tlv8
     *  - X-Apple-HKP: 2（HomeKit 配对 v2，Apple 客户端的标识头）
     *  - X-Apple-PD: 1（Pair-Derive，pair-verify 专用）
     * 2026-10-11：此前发默认 application/octet-stream 且无这两个头，奥迪对
     * pair-setup/pair-verify 全部回 403（HTTP 层拒绝，未进入 TLV 解析）。
     */
    private fun postPairing(
        path: String,
        body: ByteArray,
    ): ByteArray {
        if (pairingStopped()) throw IOException("配对工作已取消或退役")
        val extra =
            buildList {
                add("X-Apple-HKP" to "2")
                if (path.endsWith("pair-verify")) add("X-Apple-PD" to "1")
            }
        val (statusLine, responseBody) =
            request(
                "POST",
                path,
                body,
                contentType = "application/pairing+tlv8",
                extraHeaders = extra,
            )
        // 诊断（真车 403 排查）：请求长度 + 应答状态行/长度/头部字节
        if (pairingStopped()) throw IOException("配对工作已取消或退役")
        val headHex = responseBody.take(16).joinToString(" ") { "%02x".format(it) }
        log(
            "AIRPLAY: $path req=${body.size}B -> [$statusLine] resp=${responseBody.size}B" +
                if (responseBody.isNotEmpty()) " head=[$headHex]" else "",
        )
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray,
        timeoutMillis: Int = RTSP_TIMEOUT_MS,
        contentType: String = "application/octet-stream",
        extraHeaders: List<Pair<String, String>> = emptyList(),
        expectedScope: ConnectionResources? = null,
        progress: RequestProgress? = null,
        traceBody: Boolean = true,
        beforeWrite: (() -> Unit)? = null,
    ): RtspMessage {
        if (cancelled || disposed || closingConnection || Thread.currentThread().isInterrupted) throw IOException("连接已退役")
        val client = socket ?: throw IOException("未连接")
        val scope = scopeFor(client) ?: throw IOException("请求所属连接已退役")
        if (expectedScope != null && expectedScope !== scope) throw IOException("请求所属连接已退役")
        val startedAt = requestClock()
        startReader(client)
        val queue = java.util.concurrent.LinkedBlockingQueue<RtspMessage>(1)
        val cseq: Int
        synchronized(rtspWriteLock) {
            if (!owns(client, scope) || cancelled || disposed || Thread.currentThread().isInterrupted) {
                throw IOException("请求所属连接已退役")
            }
            beforeWrite?.invoke()
            cseq = ++cSeq
            // 先登记再写：响应可能在 write 返回前就到达
            pendingResponses[cseq] = PendingResponse(scope, queue)
            try {
                val head =
                    "$method $path RTSP/1.0\r\n" +
                        "CSeq: $cseq\r\n" +
                        "User-Agent: AirPlay/$SENDER_SOURCE_VERSION\r\n" +
                        "Content-Type: $contentType\r\n" +
                        extraHeaders.joinToString("") { "${it.first}: ${it.second}\r\n" } +
                        "Content-Length: ${body.size}\r\n" +
                        "\r\n"
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                val diagnosticBody = if (traceBody) body else byteArrayOf()
                io.github.shaonialife.carptocar.util.RtspDump.tx("$method $path", head, diagnosticBody)
                val encryption = cipher
                SessionTrace.rtsp(
                    SessionTrace.Dir.TX,
                    "airplay-ctrl",
                    head,
                    diagnosticBody,
                )
                val wire =
                    if (encryption != null) {
                        synchronized(encryption) { encryption.encrypt(plaintext) }
                    } else {
                        plaintext
                    }
                progress?.stage = RequestStage.WRITE
                val output = client.getOutputStream()
                output.write(wire)
                output.flush()
                if (progress != null) progress.sentAt = requestClock()
            } catch (error: Throwable) {
                pendingResponses.remove(cseq)
                throw error
            }
        }
        progress?.stage = RequestStage.WAIT_REPLY
        val response =
            try {
                queue.poll(timeoutMillis.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: run {
                        progress?.stage = RequestStage.WAIT_TIMEOUT
                        throw IOException("RTSP 超时（${timeoutMillis}ms，CSeq=$cseq $method $path）")
                    }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("RTSP 被中断（CSeq=$cseq $method $path）")
            } finally {
                pendingResponses.remove(cseq)
            }
        // 慢应答留痕，用于对照同一连接上的其他请求。
        val elapsed = requestClock() - startedAt
        if (elapsed > 1_500) {
            log("AIRPLAY: 慢应答 ${elapsed}ms（$method $path，CSeq=$cseq）")
        }
        if (response.statusLine == RTSP_CLOSED_MARK) {
            throw IOException("控制通道已关闭（CSeq=$cseq $method $path）")
        }
        return response
    }

    /**
     * 统一收包、解密、按 CSeq 派发响应。等待 SETUP 等应答时可独立发送反馈。
     * 读线程按「加密是否已启用」切分缓冲区：
     * cipher 从 null 变为非 null 的那一刻（pair-verify 完成），此前的明文残渣必须丢弃——
     * 若把明文尾巴拼进密文帧解析，ChaCha 帧边界会错位、后续所有应答都解不出来。
     */
    private fun readLoop(
        client: Socket,
        scope: ConnectionResources,
        generation: Int,
    ) {
        var accumulator = RtspStreamDecoder()
        var readEncryption: ControlCipher? = null
        var readCipher: ControlCipher.Reader? = null
        var termination: String? = null
        val consumePlain: (ByteArray) -> Unit = { plain ->
            for (message in accumulator.offer(plain)) {
                if (readerGeneration != generation || socket !== client) break
                dispatchResponse(client, scope, message.firstLine, message.body, message.head)
            }
        }
        try {
            val input = client.getInputStream()
            val chunk = ByteArray(8192)
            while (socket === client && generation == readerGeneration && !client.isClosed) {
                val count = input.read(chunk)
                if (count < 0 && socket === client && generation == readerGeneration) {
                    termination = "control-reader-eof"
                    log("CONNECT-DIAG: control-reader ended reason=EOF generation=$generation pending=${pendingResponses.size} owner=${System.identityHashCode(client)}")
                }
                if (count < 0 || socket !== client || generation != readerGeneration) break
                val encryption = cipher
                if (encryption !== readEncryption) {
                    // 密钥/明密文边界不得带入旧残片；每个 cipher 的 nonce 与 reader 一同归属本连接。
                    readEncryption = encryption
                    readCipher = encryption?.newReader()
                    accumulator = RtspStreamDecoder()
                }
                val decoder = readCipher
                if (decoder == null) {
                    for (message in accumulator.offer(chunk, 0, count)) {
                        if (readerGeneration != generation || socket !== client) break
                        dispatchResponse(client, scope, message.firstLine, message.body, message.head)
                    }
                } else {
                    try {
                        // 单读消费者；读写 nonce/工作区独立。分发回调不能持有发送侧 cipher 锁。
                        decoder.offer(chunk, 0, count, consumePlain)
                    } catch (error: Exception) {
                        termination = "control-reader-decode"
                        log("CONNECT-DIAG: control-reader ended reason=decode error=${error.javaClass.simpleName} generation=$generation owner=${System.identityHashCode(client)}")
                        break
                    }
                }
            }
        } catch (error: Exception) {
            termination = if (error is IOException) "control-reader-io" else "control-reader-error"
            if (socket === client && readerGeneration == generation) {
                log("CONNECT-DIAG: control-reader ended reason=${error.javaClass.simpleName} generation=$generation pending=${pendingResponses.size} owner=${System.identityHashCode(client)}")
            }
        } finally {
            // 只由「当前」读线程清账：重连会换 socket 与新读线程，旧线程不得误伤新会话
            closeConnection(client, scope, termination, generation)
        }
    }

    /** 状态行、正文和头随同一个 CSeq 交给等待方，诊断不再单独保留历史报文头。 */
    private data class RtspMessage(
        val statusLine: String,
        val body: ByteArray,
        val head: String,
    ) {
        val diagnosticHead: String get() = head.replace("\r\n", " | ")

        val cseq: Int? get() =
            CSEQ_REGEX
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()

        /** 车机主动发来的请求（首行是 `METHOD /path RTSP/1.0`）；应答首行是 `RTSP/1.0 200 OK`。 */
        val isRequest: Boolean
            get() {
                val tokens = statusLine.split(" ")
                return tokens.size >= 2 && tokens[1].startsWith("/")
            }
    }

    private fun dispatchResponse(
        owner: Socket,
        scope: ConnectionResources,
        statusLine: String,
        body: ByteArray,
        head: String,
    ) {
        if (!owns(owner, scope)) return
        io.github.shaonialife.carptocar.util.RtspDump.rx(statusLine, head, body)
        val message = RtspMessage(statusLine, body, head)
        val cseq = message.cseq
        val request = message.isRequest
        val pending = cseq?.let { pendingResponses[it] }
        if (!request && pending != null && pending.scope === scope) {
            pending.queue.offer(message)
            return
        }
        // 无匹配：车机可能在控制通道上发自己的请求（须回 200 否则它会拆通道）。
        // 仅节流留痕，不静默丢弃——此前同步实现会把它错当成前一个请求的应答。
        unmatchedMessages++
        if (unmatchedMessages <= 5) {
            log(
                "AIRPLAY: 控制通道无匹配报文（#$unmatchedMessages）" +
                    "[$statusLine] cseq=$cseq request=$request body=${body.size}B",
            )
        }
        if (request) {
            // 复用请求 CSeq 回空应答（与事件通道同一约定）
            val payload =
                "RTSP/1.0 200 OK\r\nContent-Length: 0\r\n" +
                    (cseq?.let { "CSeq: $it\r\n" } ?: "") + "\r\n"
            synchronized(rtspWriteLock) {
                if (!owns(owner, scope) || cancelled || disposed) return
                val encryption = cipher
                val out = owner.getOutputStream()
                out.write(
                    if (encryption != null) {
                        synchronized(encryption) { encryption.encrypt(payload.toByteArray(Charsets.US_ASCII)) }
                    } else {
                        payload.toByteArray(Charsets.US_ASCII)
                    },
                )
                out.flush()
            }
        }
    }

    /** 无匹配报文计数（节流日志用）。 */
    private var unmatchedMessages = 0

    private fun failAllPending(reason: String) {
        // 响应线程可同时移除最后一项。避免 toList 按 size == 1 直接对已空的迭代器取 next。
        val waiting = ArrayList(pendingResponses.values)
        pendingResponses.clear()
        if (waiting.isEmpty()) return
        log("AIRPLAY: $reason——唤醒 ${waiting.size} 个待响应请求")
        val closed = RtspMessage(RTSP_CLOSED_MARK, ByteArray(0), "")
        waiting.forEach { it.queue.offer(closed) }
    }

    private fun startReader(client: Socket) {
        val scope = scopeFor(client) ?: return
        val previous: Socket?
        synchronized(rtspWriteLock) {
            if (!owns(client, scope) || cancelled || disposed) return
            if (readerSocket === client && readerThread?.isAlive == true) return
            previous = readerSocket
            readerSocket = client
            val generation = ++readerGeneration
            readerThread =
                scope.start("airplay-rtsp-reader") { readLoop(client, scope, generation) }
        }
        // 旧 socket 由本线程持有其输入流：必须关掉（会抛 SocketException 让旧读线程退出），
        // 否则两个读线程可能阻塞在同一连接上抢包——异步派发后这会导致响应错投
        if (previous != null && previous !== client) {
            runCatching { previous.close() }
        }
    }

    /** 待响应的 CSeq → 响应队列（异步派发；feedback 不再被长请求饿死）。 */
    private class PendingResponse(
        val scope: ConnectionResources,
        val queue: java.util.concurrent.LinkedBlockingQueue<RtspMessage>,
    )

    private val pendingResponses = java.util.concurrent.ConcurrentHashMap<Int, PendingResponse>()

    /** 写侧串行：CSeq 分配 + 加密器写计数 + socket 写必须原子（读侧在独立线程）。 */
    private val rtspWriteLock = Any()

    private var readerThread: Thread? = null
    private var readerSocket: Socket? = null

    /** 读线程代次：重连后旧线程不得清理新会话的待响应表。 */
    @Volatile private var readerGeneration = 0

    // ---- 身份持久化 ----

    private fun loadOrCreateIdentity(): ControllerIdentity {
        val preferences = context?.getSharedPreferences("airplay_identity", Context.MODE_PRIVATE)
        val storedId = preferences?.getString("pairingId", null)
        val storedPrivate = preferences?.getString("privateKey", null)
        if (storedId != null && storedPrivate != null) {
            val privateKey = Base64.getDecoder().decode(storedPrivate)
            val publicKey = AirPlayCrypto.ed25519PublicKey(privateKey)
            return ControllerIdentity(storedId, privateKey, publicKey)
        }
        val keyPair = AirPlayCrypto.ed25519Generate()
        val pairingId = UUID.randomUUID().toString()
        preferences
            ?.edit()
            ?.putString("pairingId", pairingId)
            ?.putString("privateKey", Base64.getEncoder().encodeToString(keyPair.privateKey))
            ?.apply()
        return ControllerIdentity(pairingId, keyPair.privateKey, keyPair.publicKey)
    }

    // ---- 工具 ----

    /**
     * 接收端地址（事件通道 / iAP 隧道 / 视频 / 音频共用）。
     *
     * 优先用**配对时真正连通**的那个地址：多地址端点里 IPv4 可能不可达（奥迪热点
     * 常只给链路本地 IPv6），其它通道若各自回头挑 IPv4 就会「控制通道通了、视频通不了」。
     */
    private fun receiverHost(): String? = activeHost ?: EndpointHosts.candidates(endpoint.ipAddresses).firstOrNull()

    /**
     * 会话级 SETUP 自报的 deviceID（接收端用于识别「这是哪台 iPhone」）。
     *
     * 必须是本机真实蓝牙 MAC：WinPlay 2026-10-19 实测按用户选中的 iPhone 蓝牙
     * 地址过滤，占位/假值一律 403；Audi MIB3 与 DiPlay 不校验，所以旧写死值
     * 一直没暴露问题。BT 阶段必然已解析并缓存（0x4300/0x4E0E 也依赖它），
     * 这里优先读缓存避免再起 shell；缓存缺失才走一次阻塞解析。
     */
    private fun setupDeviceId(): String {
        val applicationContext = context ?: return DeviceIdentity.PLACEHOLDER_MAC
        // 缓存命中即返回（BT 阶段已解析）；缺失时才允许一次阻塞查询。
        return DeviceIdentity.cachedBluetoothMac()
            ?: DeviceIdentity.bluetoothMac(applicationContext)
    }

    /**
     * 构造会话级 SETUP 报文体（拆出来是为了单测：deviceID 一旦退回写死假值，
     * WinPlay 这类按设备过滤的接收端会直接 403，且现象是 45 秒后才断开）。
     */
    internal fun buildSessionSetupBody(
        deviceId: String,
        timingPort: Int,
        /** false = 未配对/未加密会话：必须显式带 `et=NONE`（catplay do_initial_setup 同款）。 */
        encrypted: Boolean = true,
    ): ByteArray {
        val fields =
            linkedMapOf<String, Any?>(
                "deviceID" to deviceId,
                // 真机这里也是本机地址；写死假 MAC（原 aa:bb:cc:dd:ee:ff）等于给按设备
                // 过滤的接收端多一个「对不上」的理由，统一成同一个值。
                "macAddress" to deviceId,
                "name" to "iPhone",
                "model" to "iPhone14,2",
                "osName" to "iPhone OS",
                "osBuildVersion" to "19A404",
                "osVersion" to "15.0.2",
                // iPhone 自己的 AirPlay 版本（catplay 实证值）；此前误用车机的 320.17.7
                "sourceVersion" to SENDER_SOURCE_VERSION,
                "timingPort" to timingPort.toLong(),
                "sessionUUID" to
                    java.util.UUID
                        .randomUUID()
                        .toString()
                        .uppercase(),
                "sessionCorrelationUUID" to
                    java.util.UUID
                        .randomUUID()
                        .toString()
                        .uppercase(),
                "statsCollectionEnabled" to false,
                "updateSessionRequest" to false,
                "keepAliveLowPower" to true,
                "features" to CONTROLLER_FEATURES,
            )
        if (!encrypted) {
            // AirPlayEncryptionType::NONE = 1<<0（catplay 未走 /pair-setup 时的降级值）。
            // 缺这个键时严格接收端可能把会话当成「加密但无密钥」而拒绝。
            fields["et"] = 1L
        }
        return BinaryPlist.encode(fields)
    }

    private fun typeName(value: Any?): String =
        when (value) {
            null -> "null"
            is ByteArray -> "data(${value.size}B)"
            is List<*> -> "list(${value.size})"
            is Map<*, *> -> "dict(${value.size})"
            is String -> "str(${value.length})"
            else -> value.javaClass.simpleName
        }

    private fun logInfoSummary(root: Map<*, *>) {
        // 顶层字段全量清单（键: 类型）——车机把能力藏在哪个键下一目了然，避免只认得
        // Apple 官方那几个键（宝马 iD9 的 HID 声明可能就在我们没解析的键上）
        log(
            "AIRPLAY: /info 顶层字段(${root.size})=" +
                root.entries.joinToString(" ") { (key, value) -> "$key:${typeName(value)}" },
        )
        // 任何名字里带 hid 的键都完整打印（设备清单 + 描述符是触摸通路的前提）
        root.entries
            .filter { (key, _) -> key.toString().contains("hid", ignoreCase = true) }
            .forEach { (key, value) -> log("AIRPLAY: /info $key=$value") }
        val features = root["features"] as? Long
        log(
            "AIRPLAY: /info 摘要 name=${root["name"]} model=${root["model"]} " +
                "deviceID=${root["deviceID"]}" +
                if (features != null) " features=0x${features.toString(16)}" else "",
        )
        // ---- 通告一致性（SPEC §3.2 / §8 步 7）----
        // 车机有两套自报口径：mDNS TXT（Bonjour 里）与 /info（RTSP 里）。规范要求严格一致；
        // 不一致是 SETUP 400 的常见根因——接收端会拿 TXT 的内容校验我们 SETUP 里声明的
        // features，两边对不上就拒绝（真实车机不做友好提示，只回 400）。
        val txtFeatures = currentEndpoint.advertisedFeatures
        if (features != null && txtFeatures != null && features != txtFeatures) {
            ProtocolAudit.record(
                ProtocolAudit.Code.FEATURES_TXT_VS_INFO,
                detail = "/info=0x${features.toString(16)} TXT=0x${txtFeatures.toString(16)}",
                evidence = "异或差异=0x${(features xor txtFeatures).toString(16)}",
            )
        }
        // deviceID：TXT 的 `deviceid` 与 /info 的 `deviceID` 应是同一台车机。不一致说明它
        // 自己的通告互相矛盾，后续 SETUP 里我们用哪个都会被另一方校验失败（SPEC §7 SETUP 403）。
        val infoDeviceId = root["deviceID"] as? String
        val txtDeviceId = currentEndpoint.deviceIdentifier
        if (infoDeviceId != null && txtDeviceId != null && !infoDeviceId.equals(txtDeviceId, ignoreCase = true)) {
            ProtocolAudit.record(
                ProtocolAudit.Code.DEVICE_ID_MISMATCH,
                detail = "/info deviceID=$infoDeviceId，TXT deviceid=$txtDeviceId",
            )
        }
        (root["displays"] as? List<*>)?.forEachIndexed { index, display ->
            log("AIRPLAY: /info displays[$index]=$display")
            if (display is Map<*, *>) {
                log(
                    "AIRPLAY: /info displays[$index] 键值=" +
                        display.entries.joinToString(" ") { (key, value) ->
                            "$key=${value.toString().take(80)}"
                        },
                )
            }
        }
        // 音频能力逐条打印（整行 /info 的日志会被截断，audioFormats 恰好落在截断处）：
        // 各车机为 type=100 声明的 audioType 档位与位图差异很大，协商依赖这些明细
        (root["audioFormats"] as? List<*>)?.forEachIndexed { index, entry ->
            val format = entry as? Map<*, *> ?: return@forEachIndexed
            if ((format["audioType"] as? String).equals(AUDIO_TYPE_TELEPHONY, ignoreCase = true)) return@forEachIndexed
            val output = (format["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            val input = (format["audioInputFormats"] as? Number)?.toLong() ?: 0L
            log(
                "AIRPLAY: audioFormat[$index] type=${format["type"]} audioType=${format["audioType"]} " +
                    "output=0x${output.toString(16)} input=0x${input.toString(16)}" +
                    "（PCM44.1k/48k stereo=" +
                    "${if ((output and AUDIO_FORMAT_PCM_44K_STEREO) != 0L) "✓" else "✗"}" +
                    "${if ((output and AUDIO_FORMAT_PCM_48K_STEREO) != 0L) "✓" else "✗"}，" +
                    "AAC-LC 44.1k=${if ((output and AUDIO_FORMAT_AAC_LC_44K_STEREO) != 0L) "✓" else "✗"}）",
            )
        }
        (root["audioLatencies"] as? List<*>)?.forEachIndexed { index, entry ->
            val latency = entry as? Map<*, *> ?: return@forEachIndexed
            if ((latency["audioType"] as? String).equals(AUDIO_TYPE_TELEPHONY, ignoreCase = true)) return@forEachIndexed
            log(
                "AIRPLAY: audioLatency[$index] type=${latency["type"]} audioType=${latency["audioType"]} " +
                    "in=${latency["inputLatencyMicros"]} out=${latency["outputLatencyMicros"]}",
            )
        }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val cleaned = hex.trim()
        if (cleaned.length % 2 != 0) return null
        return try {
            ByteArray(cleaned.length / 2) { index ->
                cleaned.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

/**
 * 配对失败重试退避（纯函数，回放测试钉死）：403 = 真车「信任已建立、车机未就绪」
 * 状态（真机 sysdiagnose：就绪窗约 18~20s，期间高频重试可能一直重置其状态机）；
 * 其余失败（端口未开等）保持快速轮询等邀请。
 */
internal fun pairingRetryBackoffMs(failureMessage: String): Long = if (failureMessage.contains("403")) 5_000L else 500L
