package io.github.shaonialife.carptocar.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.shaonialife.carptocar.iap2.CarPlayNowPlaying
import io.github.shaonialife.carptocar.iap2.Iap2SenderSession
import io.github.shaonialife.carptocar.transport.Iap2LinkChannel
import io.github.shaonialife.carptocar.transport.StreamDuplexStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * 手机侧（iPhone 角色）**主动连接车机**的无线 iAP2 RFCOMM 客户端 —— 真车阶段新增。
 *
 * 真无线 CarPlay 建链方向（对照 carplay-wifi-extractor client 模式，已在真车验证）：
 * 手机与车机完成系统级蓝牙配对后，由**手机主动连入**车机 SDP 广播的配件端服务
 * （UUID 00000000-deca-fade-deca-deafdecacaff，奥迪 MIB3 SDP 实测存在）；
 * 车机从不主动回连手机（测试台 DiPlay 会回连，那是接收端的测试行为）。
 *
 * 连上后复用与测试台完全相同的发送端 bring-up（[Iap2SenderSession]），
 * 成功时回调 [onEndpoint] 交出热点凭据与 AirPlay 端点。
 */
class Iap2BluetoothClient(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onEndpoint: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
    /** 0x5703 一到即触发（绑 WiFi + 广播 _carplay-ctrl），真车 0x4301 的前置条件。 */
    private val onWifiCredentials: (Iap2SenderSession.WifiConfiguration) -> Unit = {},
    /** Phase 1 之后车机补发 0x4301（CarPlay 窗口晚开）时交给主控热更新端点。 */
    private val onEndpointUpdate: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
    /** 目标车机（动态读取：选择后无需重启链路，下一轮尝试即生效）。 */
    private val targetProvider: () -> TargetDevicePrefs.Target? = { null },
    /** 「正在播放」信息提供者（歌名/歌手/专辑，见 [Iap2SenderSession]）。 */
    private val nowPlayingProvider: (() -> CarPlayNowPlaying?)? = null,
    /** 保活泵退出（BT 链路断开）时回调：主控据此释放「会话处理中」（僵尸轮次堵门修复）。 */
    private val onLinkClosed: (BtLinkOwnership.Token) -> Unit = {},
    private val callbackFactory: (() -> BtSessionCallbacks)? = null,
    private val onRunningChanged: () -> Unit = {},
    private val mayDial: () -> Boolean = { true },
) {
    companion object {
        /**
         * 配件端（车机）无线 iAP2 服务 UUID。
         * 手机端 UUID 是 …cafe（xcertplay IAP2_IPHONE_UUID），配件端是 …caff。
         */
        val ACCESSORY_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")

        private const val SESSION_TIMEOUT_MILLIS = 90_000L

        /** 手机端出站重试间隔。旧版 4580 的 mediaDisconnectTimeout 不能确定 P3873 的拨号时机。 */
        private const val RETRY_DELAY_MILLIS = 16_000L

        /** 连续失败或短会话按 16、20、30 秒退避，入站监听独立运行。 */
        private val RETRY_BACKOFF_MILLIS = longArrayOf(RETRY_DELAY_MILLIS, 20_000L, 30_000L)

        /** 会话存活不足这个时长就当作「无效轮」（车机连上就关），计入退避。 */
        private const val SESSION_USEFUL_MILLIS = 3_000L


        private const val FAILURE_LOG_THROTTLE_MILLIS = 15_000L

        /** 连续两轮 SDP 失败后暂停主动探测，等待车机连入。 */
        private const val PASSIVE_FALLBACK_ROUNDS = 2

        /** 被动等待窗口（对照参考实现的 60s/120s 等待窗，取短的一档）。 */
        private const val PASSIVE_WAIT_MILLIS = 60_000L

        /** 被动窗口内的轮询粒度：也决定 stop()/车机连入的响应延迟。 */
        private const val PASSIVE_POLL_MILLIS = 2_000L
    }

    private var thread: Thread? = null
    private val currentSocket = AtomicReference<BluetoothSocket?>(null)

    /**
     * 客户端线程世代号：start()/stop() 都会递增。卡在阻塞 connect() 里的线程被
     * stop() 解除阻塞后（关闭 connecting socket），会因世代不符直接退出——
     * 防止「stop 后线程残活、用户再次启动时新旧两代并发连车机」
     * （2026-10-11 实测：多个僵尸线程并发 RFCOMM 会让车机频繁拆链）。
     */
    private val generation =
        java.util.concurrent.atomic
            .AtomicLong(0)

    @Volatile
    private var activeChannel: Iap2LinkChannel? = null

    /** 当前保活阶段的发送端会话（bring-up 完成后由 runSenderSession 回填）。 */
    @Volatile
    private var senderSession: Iap2SenderSession? = null

    @Volatile private var availabilityCommand: BtSessionCommand? = null

    private var activeOwner: BtLinkOwnership.Token? = null

    @Volatile
    private var running = false
        set(value) {
            if (field == value) return
            field = value
            onRunningChanged()
        }

    /** 歌名变化时主动补推 0x5001（转发给当前保活会话）。 */
    fun pushNowPlaying() {
        senderSession?.pushNowPlaying()
    }

    /**
     * 车机 AirPlay 端口一直不开时，让 iAP2 会话重发一次 `0x4e0e + 0x4300` 叫醒它。
     *
     * 返回 false = 当前没有可用的发送端会话（链路已断/还没起来），调用方只能退而重公告 ctrl。
     */
    fun nudgeCarPlayAvailability(reason: String): Boolean =
        availabilityCommand?.run(reason) ?: false

    /** 目标设备不在已配对列表的提示节流（避免每 3 秒刷屏）。 */
    private var lastTargetMissingLogAt = 0L

    /**
     * 最近一次 …caff 连接失败的原始原因（IOException 摘要）。
     *
     * 只打「连接失败」时无法区分三种完全不同的情况：
     * `Service discovery failed`（SDP 里就没有该服务 = 车机没开无线 CarPlay 窗口）、
     * `Connection refused`（有服务但被拒）、`read failed / timeout`（车机卡住）。
     * 2026-10-26 雪铁龙日志就卡在这一层——只有「失败」两字，判不出是哪一种。
     */
    @Volatile
    private var lastConnectError: String? = null

    /**
     * 最近一次失败是不是**SDP 层**失败（`createRfcommSocketToServiceRecord` 直接抛，
     * 即车机 SDP 里根本没有 …caff）。
     *
     * 与「连上了但被拒 / 超时」区分开：只有这一类才值得切「被动方向」——
     * 车机既然没广播配件端服务，主动一侧再怎么重试都是空转，而由车机反向连入
     * 本机的 …cafe 监听仍有可能成功（参考实现 CarWith-CarPlay 的
     * `automatic direction fallback to car-initiated transport` 走的就是这一层）。
     */
    @Volatile
    private var lastFailureWasSdpLookup = false

    val isRunning: Boolean get() = running

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        if (!hasPermission()) {
            log("BT-C: 缺少 BLUETOOTH_CONNECT 权限")
            return false
        }
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            }
        if (adapter == null || !adapter.isEnabled) {
            log("BT-C: 蓝牙不可用或未开启")
            return false
        }
        val target = targetProvider() ?: return false
        running = true
        val myGeneration = generation.incrementAndGet()
        log("BT-C: 启动——仅连接目标车机「${target.name}」的无线 iAP2 服务")
        Thread({ connectLoop(myGeneration) }, "iap2-bt-client").apply {
            isDaemon = true
            thread = this
            start()
        }
        return true
    }

    private data class OutboundLink(
        val socket: BluetoothSocket,
        val operation: BtDialOperation,
        val callbacks: BtSessionCallbacks,
        val action: BtActionCoordinator.Lease,
    )

    @SuppressLint("MissingPermission")
    private fun connectLoop(myGeneration: Long) {
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            } ?: return
        var lastFailureLogAt = 0L
        /** 连续「SDP 层失败」的轮数（见 [PASSIVE_FALLBACK_ROUNDS]）。 */
        var passiveFailRounds = 0
        /** 连续「没有有效会话」的轮数，用于 [RETRY_BACKOFF_MILLIS] 退避（连上即断也算）。 */
        var failStreak = 0
        while (running && generation.get() == myGeneration && !Thread.currentThread().isInterrupted) {
            val cooldownLeft = BtSessionGate.REACTIVATE_COOLDOWN_MILLIS - BtSessionGate.sinceManualStop()
            if (cooldownLeft > 0) {
                log("BT-C: 手动停止保护期内，等待 ${cooldownLeft}ms 再检查出站连接条件")
                sleepQuietly(cooldownLeft)
                continue
            }
            // 静默降噪（2026-10-10 用户实测后启用）——会话期间完全静默，不产生任何连接尝试/日志：
            //  - inboundActive：接收端正在连我们（两条 RFCOMM 会互相踩；Audi 实测双会话混乱）
            //  - sessionActive：CarPlay 会话已建立（已拿到端点）——与其它接收端的连接尝试全部暂停
            //    典型场景：连着 Redmi/DiPlay 时不再无脑探测车机 Audi（消除日志噪音与蓝牙churn）；
            //    会话结束（任一端 BT 会话终结 / 手动断开）时自动恢复。
            //
            // **例外（2026-11-04）**：CarPlay 在跑，但跟它同一台车的 iAP2 控制链路中途掉了
            // （`packet N not acknowledged` / 车机停 ACK）。这时必须对它单独重连，否则整场
            // 会话都拿不到车机控制数据。只认那一台的地址，不是放开探测。
            // CarPlay 都结束了就不存在「补连控制链路」这回事——顺手清掉残留登记，
            // 免得下一次连的是另一台车时被旧地址带偏。
            if (!BtSessionGate.sessionActive && BtSessionGate.linkLostAt != 0L) {
                BtSessionGate.clearLinkLost()
            }
            val recovery = BtSessionGate.linkRecoveryDecision()
            val recoveryTarget = recovery.target
            if (BtSessionGate.inboundActive || (BtSessionGate.sessionActive && recoveryTarget == null)) {
                // Clear only the loss observed by this iteration.
                if (BtSessionGate.sessionActive && recovery.owner != null) {
                    BtSessionGate.clearLinkLost(recovery.owner)
                    if (recovery.expired) log(
                        "BT-C: 控制链路 ${BtSessionGate.LINK_RECOVERY_WINDOW_MILLIS / 1000} 秒内没连回来" +
                            "——停止补连（CarPlay 画面/声音不受影响，下次整轮连接再试）",
                    ) else log("BT-C: retired recovery owner=${recovery.owner.id}; newer BT session owns the link")
                }
                failStreak = 0; passiveFailRounds = 0
                sleepQuietly(2_000)
                continue
            }
            if (!mayDial()) {
                // 等待在场证据期间不查询配对设备，也不撤销仍在有效期内的补连。
                failStreak = 0
                passiveFailRounds = 0
                sleepQuietly(PASSIVE_POLL_MILLIS)
                continue
            }
            val device = selectedDevice(adapter)
            if (recoveryTarget != null && !BtDialPolicy.matchesTarget(recoveryTarget, device?.address)) {
                log("BT-C: 补连目标已变更或不再配对，停止本次补连")
                BtSessionGate.clearLinkLost()
                sleepQuietly(2_000)
                continue
            }
            if (device == null) {
                sleepQuietly(RETRY_DELAY_MILLIS)
                continue
            }
            // 仅统计目标车机的 SDP 查询失败，用于切换到等待回连。
            var sdpLookupFailed = false
            val connected = run dial@{
                if (!running || generation.get() != myGeneration) return
                if (!dialAllowed(device)) return@dial null
                val callbacks = callbackFactory?.invoke() ?: BtSessionCallbacks(
                    onEndpoint = { value, _ -> onEndpoint(value) }, onWifi = { value, _ -> onWifiCredentials(value) },
                    onUpdate = { value, _ -> onEndpointUpdate(value) }, onClosed = onLinkClosed,
                )
                // The operation stays valid only while this target and link owner remain current.
                val operation = BtOutbound.captureOperation {
                    generation.get() == myGeneration && callbacks.current() && dialAllowed(device)
                }
                val name =
                    try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    } ?: device.address
                val action = BtOutbound.acquireAction(operation, log) ?: return@dial null
                var linked = false
                try {
                    runCatching { adapter.cancelDiscovery() }
                    // 只拨 iAP2。失败后由外层退避重试，保留现有通话和媒体连接。
                    val socket = tryConnect(device, operation, action)
                    if (!operation.isCurrent()) {
                        socket?.let {
                            currentSocket.compareAndSet(it, null)
                            runCatching { it.close() }
                        }
                        return@dial null
                    }
                    if (socket != null) {
                        log("BT-C: ✓ 已连入 $name 的无线 iAP2 服务（RFCOMM 建立）")
                        // 连上了就说明「掉线恢复」这件事做完了（真掉线会在 runSession 收尾时重新记）
                        BtSessionGate.clearLinkLost()
                        OutboundLink(socket, operation, callbacks, action).also { linked = true }
                    } else {
                        sdpLookupFailed = lastFailureWasSdpLookup
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastFailureLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                            lastFailureLogAt = now
                            val reason = lastConnectError ?: "原因未知"
                            // 「SDP 里查不到 …caff」与「连得上但被拒」是两种完全不同的故障，
                            // 前者意味着车机没开无线 CarPlay（有些车型根本只有有线 CarPlay）。
                            val hint =
                                if (reason.contains("discovery", ignoreCase = true) ||
                                    reason.contains("service", ignoreCase = true)
                                ) {
                                    "——车机 SDP 里没有无线 CarPlay 的 iAP2 服务（未开无线 CarPlay / 该车型仅支持有线）"
                                } else {
                                    "——请检查车机是否处于无线配对窗口"
                                }
                            log("BT-C: 连接 $name 失败（$reason）$hint")
                        }
                        null
                    }
                } finally {
                    // On success keep the reservation until runSession has claimed the RFCOMM owner.
                    if (!linked) action.close()
                }
            }
            if (connected == null) {
                if (generation.get() != myGeneration) return
                // 方向兜底：连续多轮「SDP 里根本没有 …caff」时，主动一侧已无意义
                // （雪铁龙 R4 的 180ms 失败即属此类），切被动等车机连入一段时间。
                // 补连控制链路期间不切：那会把恢复窗口全花在「等车机自己连进来」上，
                // 而这时 CarPlay 早就建好了，车机不会再来一次主动建链。
                if (recoveryTarget == null && sdpLookupFailed) {
                    passiveFailRounds++
                    if (passiveFailRounds >= PASSIVE_FALLBACK_ROUNDS) {
                        passiveFailRounds = 0
                        awaitCarInitiated(myGeneration)
                        continue
                    }
                } else {
                    passiveFailRounds = 0
                }
                failStreak++
                val backoff = backoffMillis(failStreak)
                if (failStreak >= 3) {
                    log(
                        "BT-C: 已连续 $failStreak 轮没建起有效会话——下一轮间隔放长到 ${backoff / 1000}s" +
                            "（这台车机可能只在自己愿意时发起：被动监听一直在，不必密集探测）",
                    )
                }
                sleepQuietly(backoff)
                continue
            }
            if (generation.get() != myGeneration) {
                // stop() 与 connect() 成功竞争：本线程已过期，不建会话
                currentSocket.compareAndSet(connected.socket, null)
                runCatching { connected.socket.close() }
                connected.action.close()
                return
            }
            val sessionStartedAt = android.os.SystemClock.uptimeMillis()
            runSession(connected.socket, myGeneration, connected.operation, connected.callbacks, connected.action)
            if (generation.get() != myGeneration) return
            // 短会话沿用连续失败退避，有效会话结束后恢复基础间隔。
            val aliveMillis = android.os.SystemClock.uptimeMillis() - sessionStartedAt
            failStreak = if (aliveMillis < SESSION_USEFUL_MILLIS) failStreak + 1 else 0
            sleepQuietly(backoffMillis(failStreak))
        }
        log("BT-C: 客户端已停止")
    }

    /**
     * 被动方向兜底窗口：主动连 …caff 连续多轮在 SDP 层失败时，**停掉主动探测**，
     * 给车机一个「反过来连我们」的干净窗口（本机的 …cafe 监听由
     * [Iap2BluetoothServer] 一直开着，这里只负责让出通道并给出可读日志）。
     *
     * 依据（2026-10-26 反编译对照，`docs/cadillac-ct5-carplay-apk-analysis.md` §2.1）：
     * 同侧参考实现 CarWith-CarPlay 在主动建连失败（且非认证类失败）时会打印
     * `automatic direction fallback to car-initiated transport`，注册本机
     * `…cafe` 监听 + 固定通道 29 后**等车机连进来**（等待窗 60s/120s）。
     * 我们的监听一直存在，缺的正是「让出通道 + 明确等待」这一步：
     * 旧实现每 3 秒重新 createRfcomm 一次，既不成功也刷日志，还可能与车机的
     * 反向建连抢同一时刻的空口（未验证，保留为假设）。
     *
     * 窗口内一旦车机连入（`BtSessionGate.inboundActive`）或会话已建立就立刻返回，
     * 由主循环接管；超时则回主动方向再来一轮，并给出「该车型可能仅支持有线」的结论性提示。
     */
    private fun awaitCarInitiated(myGeneration: Long) {
        log(
            "BT-C: 主动连 …caff 连续 $PASSIVE_FALLBACK_ROUNDS 轮在 SDP 层就失败（车机没广播配件端服务）" +
                "——切换为等车机主动连入，最长 ${PASSIVE_WAIT_MILLIS / 1000} 秒（本机 …cafe 监听仍在运行）",
        )
        val deadline = android.os.SystemClock.uptimeMillis() + PASSIVE_WAIT_MILLIS
        while (running && generation.get() == myGeneration && !Thread.currentThread().isInterrupted) {
            if (BtSessionGate.inboundActive || BtSessionGate.sessionActive) {
                log("BT-C: 被动窗口内车机主动连入——不再探测 …caff")
                return
            }
            if (android.os.SystemClock.uptimeMillis() >= deadline) break
            sleepQuietly(PASSIVE_POLL_MILLIS)
        }
        if (!running || generation.get() != myGeneration) return
        log(
            "BT-C: 被动窗口 ${PASSIVE_WAIT_MILLIS / 1000} 秒内车机没有连入——回到主动方向重试；" +
                "若长期如此，请确认车机是否启用无线 CarPlay（仅支持有线的车型不会有任何无线 iAP2 服务）",
        )
    }

    /** 只查询用户选中的地址，不遍历其他已配对设备。 */
    @SuppressLint("MissingPermission")
    private fun selectedDevice(adapter: android.bluetooth.BluetoothAdapter): BluetoothDevice? {
        val target = targetProvider() ?: return null
        val device = try {
            adapter.getRemoteDevice(target.address.uppercase()).takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (device != null) return device
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTargetMissingLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
            lastTargetMissingLogAt = now
            log("BT-C: 无法确认目标车机「${target.name}」已配对，请检查配对状态或重新选择车机")
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun dialAllowed(device: BluetoothDevice): Boolean = running && !Thread.currentThread().isInterrupted && BtDialPolicy.allows(
        targetProvider()?.address, device.address, BtSessionGate.inboundActive,
        BtSessionGate.sessionActive, BtSessionGate.linkRecoveryTarget(),
    )

    @SuppressLint("MissingPermission")
    private fun tryConnect(device: BluetoothDevice, operation: BtDialOperation, action: BtActionCoordinator.Lease): BluetoothSocket? {
        if (!operation.isCurrent()) return null
        action.phase("DIALING")
        val dialStarted = android.os.SystemClock.uptimeMillis()
        val socket =
            try {
                device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID)
            } catch (error: IOException) {
                // 这一步抛异常 = SDP 里连 …caff 记录都没有（车机没开无线 CarPlay 窗口），
                // 与「连上了但被拒」是两回事，必须分别记下来。
                lastConnectError = "建立 socket 失败：${error.message ?: error.javaClass.simpleName}"
                lastFailureWasSdpLookup = true
                return null
            }
        // 连接前就登记：connect() 是阻塞调用（SDP 查询 + 建链最长可达数十秒），
        // stop() 只有能拿到 socket 引用才能 close() 打断它，否则线程会滞留。
        val admitted = synchronized(this) {
            if (!operation.isCurrent()) false else { currentSocket.set(socket); true }
        }
        if (!admitted) { runCatching { socket.close() }; return null }
        val cancellation = action.cancelWith { runCatching { socket.close() }; Unit }
        return try {
            if (!operation.isCurrent() || !mayDial()) {
                currentSocket.compareAndSet(socket, null); runCatching { socket.close() }; return null
            }
            socket.connect()
            if (!operation.isCurrent()) {
                currentSocket.compareAndSet(socket, null); runCatching { socket.close() }; return null
            }
            lastConnectError = null
            lastFailureWasSdpLookup = false
            socket
        } catch (error: IOException) {
            lastConnectError = error.message ?: error.javaClass.simpleName
            lastFailureWasSdpLookup = false
            currentSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            null
        } finally {
            cancellation.close()
            log("BT-ACTION: id=${action.id} dial-end durationMs=${android.os.SystemClock.uptimeMillis() - dialStarted} current=${operation.isCurrent()} connected=${socket.isConnected}")
        }
    }

    private fun runSession(socket: BluetoothSocket, epoch: Long, operation: BtDialOperation, callbacks: BtSessionCallbacks, action: BtActionCoordinator.Lease) {
        val owner = try {
            synchronized(this) {
                if (!running || generation.get() != epoch || !operation.isCurrent()) null
                else BtSessionGate.links.claimObserved("outbound", operation.observation)?.also { activeOwner = it }
            }
        } finally {
            action.close()
        }
        if (owner == null) { currentSocket.compareAndSet(socket, null); runCatching { socket.close() }; return }
        var channel: Iap2LinkChannel? = null
        val peerAddress = runCatching { socket.remoteDevice.address }.getOrNull()
        try {
            synchronized(this) {
                if (!running || generation.get() != epoch || activeOwner !== owner) return
                val stream = StreamDuplexStream(socket.inputStream, socket.outputStream) { runCatching { socket.close() } }
                channel = Iap2LinkChannel(stream, name = "iap2-bt-car") { log(it) }
                activeChannel = channel
                BtSessionGate.notePeerActive(peerAddress)
            }
            channel!!.runSenderSession(
                context,
                SESSION_TIMEOUT_MILLIS,
                log,
                { callbacks.endpoint(it, owner) },
                { callbacks.wifi(it, owner) },
                { callbacks.update(it, owner) },
                nowPlayingProvider,
                diagnosticContext = "connection=${callbacks.diagnosticConnection} btOwner=${owner.id} direction=${owner.direction}",
                onSessionReady = { session ->
                    synchronized(this) { if (activeOwner === owner && owner.isCurrent && callbacks.current()) { senderSession = session
                        owner.markReady()
                        availabilityCommand = BtSessionCommand(owner, callbacks::current, log, session::nudgeCarPlayAvailability) } }
                },

            )
        } catch (error: IOException) {
            log("BT-C: SESSION 失败 - ${error.message}")
        } finally {
            synchronized(this) {
                if (activeOwner === owner) { activeOwner = null; activeChannel = null; senderSession = null; availabilityCommand = null }
            }
            currentSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            channel?.close()
            log("BT-C: 本轮会话结束")
            // stop() 会先退役 owner，只有自然结束的当前链路才登记补连。
            val completed = owner.finish() && owner.isCurrent
            if (completed) {
                log("BT-LIFECYCLE: closed direction=outbound owner=${owner.id} ageMs=${android.os.SystemClock.elapsedRealtime() - owner.startedAt} ready=${owner.ready}")
                callbacks.closed(owner)
            }
            if (completed && running && generation.get() == epoch && BtSessionGate.sessionActive) {
                BtSessionGate.noteLinkLost(peerAddress, owner)
                log(
                    "BT-C: CarPlay 会话仍在，蓝牙 iAP2 已断，已登记恢复窗口 ${BtSessionGate.LINK_RECOVERY_WINDOW_MILLIS / 1000} 秒",
                )
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        activeOwner?.retire()
        activeOwner = null
        senderSession = null; availabilityCommand = null
        // 递增世代：即便有线程卡在 connect()，事后也会因世代不符自杀，不会在下次启动时复活
        generation.incrementAndGet()
        BtSessionGate.clearLinkLost()
        currentSocket.getAndSet(null)?.let { runCatching { it.close() } }
        activeChannel?.let { runCatching { it.close() } }
        activeChannel = null
        thread?.interrupt()
        thread = null
        log("BT-C: 已停止")
    }

    // stop() 直接中断等待，保留中断标记供外层循环退出。
    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 第 [streak] 次连续失败的退避间隔（0 次 = 基础间隔）。 */
    private fun backoffMillis(streak: Int): Long =
        RETRY_BACKOFF_MILLIS[(streak - 1).coerceIn(0, RETRY_BACKOFF_MILLIS.size - 1)]
}

/**
 * 入站会话门闸：车机主动连入的 iAP2 会话活跃期间，出站客户端暂停连接尝试。
 * 目的：车机通常只有单条无线 iAP2 上下文，双向同时建链会让双方互相干扰。
 */
object BtSessionGate {
    /** 入站（车机主动连入）的 iAP2 会话活跃：出站暂停，避免两条 RFCOMM 互相踩。 */
    val inboundActive: Boolean get() = links.inbound()
    internal val links = BtLinkOwnership { android.os.SystemClock.elapsedRealtime() }

    /**
     * 最近一次**真正建链**的对端地址（入站或出站都算，null = 还没连上过）。
     *
     * 用于核对当前会话和已保存的车机热点是否属于同一台车。
     */
    @Volatile
    var activePeerAddress: String? = null

    fun notePeerActive(address: String?) {
        if (address != null) activePeerAddress = address
    }

    /**
     * iAP2 会话已跑通 bring-up（发送端会话就绪）。
     *
     * 与 [sessionActive]（CarPlay 端点拿到、画面能上）不同：这个更早，只表示车机
     * 已经认可这条控制链路。
     */
    val iap2Ready: Boolean get() = links.ready()

    /**
     * CarPlay 会话已建立（任一路径成功拿到端点后置位，由 SessionController 维护）：
     * 暂停一切出站连接尝试（静默降噪）——典型表现为连着 DiPlay 时不再探测 Audi。
     * 会话结束/手动断开时由 SessionController 清除。
     */
    @Volatile
    var sessionActive: Boolean = false
        set(value) {
            field = value
            if (!value) linkRecovery.reset()
        }

    private val linkRecovery = BtLinkRecovery({ android.os.SystemClock.uptimeMillis() }, LINK_RECOVERY_WINDOW_MILLIS)

    internal fun expectBluetoothHandoff(owner: BtLinkOwnership.Token, acceptedAndLive: () -> Boolean) =
        linkRecovery.expectHandoff(owner, acceptedAndLive)

    internal fun linkRecoveryDecision(): BtLinkRecovery.Decision = linkRecovery.decision(sessionActive)

    /**
     * 「CarPlay 在跑、但我们自己的 iAP2 控制链路掉了」——掉线那一台的地址与时刻。
     *
     * 2026-11-04 奥迪 MIB3 实车（`docs/audi-mib3-ea-tunnel-20261104.md`）：BT iAP2 在连上
     * 约 45 秒后判 `packet 115 not acknowledged` 拆链，而此刻 CarPlay 画面/声音都在跑，
     * [sessionActive] 于是把出站连接整体静音 —— **整场会话再没人重连控制链路**。
     * 车机控制面板从头到尾「未连接车机」、歌名/媒体键也全没了，只有手动断开重连才好。
     *
     * 静音闸门的本意是「别去骚扰别的接收端」，不是「自己这条链断了也不管」。所以这里
     * 记下掉线的那台：出站循环在 CarPlay 期间**只对它**重连，连上即清；超过
     * [LINK_RECOVERY_WINDOW_MILLIS] 还没连回来就认输（打一行日志，回到静音）。
     */
    val linkLostPeerAddress: String? get() = linkRecovery.address

    /** 掉线时刻（uptimeMillis，0 = 没有待恢复的链路）。 */
    val linkLostAt: Long get() = linkRecovery.lostAt

    /** 单条控制链路的恢复窗口：超时后不再拨（CarPlay 本身不受影响）。 */
    const val LINK_RECOVERY_WINDOW_MILLIS = 180_000L

    /** 手动停止时刻，计入设备休眠时间。0 表示本进程尚未手动停止。 */
    @Volatile
    var manualStopAt: Long = 0L

    /** 旧车测在手动断开 1.2 秒后重拨拿到凭据却未发现 AirPlay，保留原有出站保护期。 */
    const val REACTIVATE_COOLDOWN_MILLIS = 18_000L

    fun noteManualStop() {
        manualStopAt = android.os.SystemClock.elapsedRealtime()
        linkRecovery.reset()
    }

    fun sinceManualStop(): Long {
        val at = manualStopAt
        if (at == 0L) return Long.MAX_VALUE
        return android.os.SystemClock.elapsedRealtime() - at
    }

    /** 记一次「控制链路掉线」，交给出站循环单独重连。 */
    fun noteLinkLost(address: String?, owner: BtLinkOwnership.Token) = linkRecovery.noteLost(address, owner)

    /** 链路已恢复（或用户已停止）——清掉恢复任务。 */
    fun clearLinkLost(owner: BtLinkOwnership.Token? = null) = linkRecovery.clearLoss(owner)

    /**
     * 当前需要恢复的目标地址。没有掉线、会话结束、原链路已退役或超窗时返回 null。
     *
     * CarPlay 会话结束时 [sessionActive] 会被 SessionController 清掉，这里跟着失效。
     */
    fun linkRecoveryTarget(): String? = linkRecovery.target(sessionActive)
}
