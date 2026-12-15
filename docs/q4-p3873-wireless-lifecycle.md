# Q4 P3873 无线 CarPlay 建连与蓝牙交接

核对本机 P3873 提取的 `smartphone_integrator`、`bluetooth`、`dio_manager`、`libairplay.so` 及配置，应用对照 `3d0955c`。下文地址是对应 ELF 的虚拟地址，可用 NDK 的 `llvm-objdump -dC --start-address=… --stop-address=…` 复核。历史样本的 APK、启动顺序及现象见[交互模型](q4-carplay-interaction-model.md)。本轮仅做静态复核与历史记录对照，未构建、安装或上车复测。

## 车机建连与目标选择

| 固件路径 | 已确认的条件 | 与当前应用的关系 |
| --- | --- | --- |
| `bluetooth`，`CBluetoothSmartphoneManager::shouldReconnectIap` `0x14e570` | 依次查询设备是否支持服务位 `0x40000000`、AllowedServices 是否放行该位、该服务繁忙 RFCOMM 端口数是否小于等于 5。`shouldConnectIap` `0x14e5f0` 和电话回连器 `shouldReconnectIap` `0x177150` 复用此判断。 | 泛化的 socket/SDP 失败无法指出车机命中的条件。手机 HFP/A2DP 在线也无法代替对车机服务状态的观测。 |
| `bluetooth`，`CBluetoothSmartphoneIntegration::shouldReconnectWirelessCarplay` `0x1ea530` | 统计已连接且电话服务在线的设备，叠加电话桥的一项布尔状态，合计小于等于 1 才返回真。电话桥虚调用的具体语义尚未确认。 | 电话资源会参与车机一侧的回连判定。车机何时调用此条件以及一次失败是否由它造成，仍需运行时证据。 |
| `bluetooth`，`CBluetoothPersistencyConcrete` `0x13b830`／`0x13b840`／`0x13b850`；`CBluetoothDeviceManager::placePriorizedDeviceReconnectCorrectly` `0x128e70` | 前者存取上次 CarPlay 设备及上次 CarPlay 激活标记。后者有独立的优先目标，查找可信设备并检查其服务和电话连接状态后确定放置。无线 smartphone mode 更新也会查询可信条目并可设置无线能力、调整排序（`0x1ed3dc` 至 `0x1ed434`）。 | 车机记忆和手机当前用户选择可能分叉。手机 `Iap2BluetoothClient.selectedDevice` 仅拨用户选择且已配对的设备，`Iap2BluetoothServer.acceptLoop` 拒绝其他地址，规则合理。多手机下的精确车机排序及 HMI 选择覆盖关系尚未确认。 |
| `dio_manager`，`CDIOManager::onEvent_startAirPlay` `0x1e44f0`、`trySetupService` `0x1eb410`、`airplaySessionStarted(CFLDictionary*)` `0x1eb210` | AirPlay 启动、服务 SETUP 和 iAP2 切换各有处理。无线会话中，USB iAP2 迁移分支先断开旧 iAP2，普通分支直接进入 `iap2ConnectWiFi` `0x1e3ed0`。量产 `dio_manager.json` 的注释将 `0x4E0D`、`0x4E0E` 和 Wi-Fi 信息交换列为需无线 CarPlay 编码才注册的项目。 | 凭据、端点/邀请、TCP、RECORD、Wi-Fi iAP2 就绪是独立进展。12 月 14 日回连出现过 TCP 先于邀请及邀请先于 TCP，两轮蓝牙唤醒已获链路 ACK。ACK 只能说明链路接收，无法确认哪个唤醒动作触发 AirPlay。 |

应用的自动连接也有独立入口。前台 `MainActivity.maybeAutoConnect` 消费一次启动意图，`CarApproachReceiver` 用选中目标的 ACL 事件触发接近策略，`SessionController` 另有失败或断链恢复。车机继续回连与手机是否响应是两侧决定。建议记录起因（用户启动、接近触发、既有工作恢复、车机先入站）、目标是否一致、当时的工作代次及最终 owner，便于把抢占和真实连接失败分开。

## 双向拨号、释放与计时

- 应用 `Iap2BluetoothClient.connectLoop` 先在保留 Android HFP/A2DP 的情况下拨号，失败后持同一份 `BtProfileOperation` 和 `BtActionCoordinator` 租约做配置级释放并重拨。入站可在 `Iap2BluetoothServer.acceptLoop` 先取得 `BtLinkOwnership`，再取消过期出站动作。当前代次复核能挡住旧任务继续提交结果，已经送给 Android 的异步释放仍可能晚到。保留这两路和先直连策略。旧 Q4 有出站失败后入站先成功，也有 E8 入站协商超时后需要出站的反例。
- P3873 `smartphone_integrator.json` 同时设置 `settings.mediaDisconnectTimeout=15000`、`deviceRemovalDelay=1250`、`retryDelay=5000`。二进制含 `mediaDisconnectTimeout`（`0x2c6dd8`）及 `CDeviceDetection` / `CMediaAppWrapper` 的 `keepIAP2Session` 日志字符串。现有静态取证未把该配置值连到所有 RFCOMM 重拨，旧 4580 的快速重连样本本身也拿到了热点凭据。P3873 的 `dio_manager.json` 另含 `carplaySessionCreationTimeoutMs=15000`、`carplayHTTPConnectionTimeoutMs=800`、`bonjour.httpRetries=2`，描述的是 AirPlay 会话建立和 HTTP 尝试。
- 当前应用 18 秒是在手动停止后抑制出站重拨，16／20／30 秒是在出站多轮未建起有效会话时退避，既有 CarPlay 内同目标蓝牙补连窗口为 180 秒。接近策略还有手动停止后的 10 分钟自动触发抑制。历史 11 月 11 日一轮在出站首档 16 秒的预计到期前，由入站完成 iAP2 SYN、凭据和配对。建议将源码和日志中对 15 秒等待的解释标为兼容策略，再测量手动停止和自然掉线的不同窗口。缩短出站预算前需拿到同目标、同启动顺序下的重复对照，含入站失败后出站成功的场景。
- 当前策略在首次 socket 失败后可能释放配置，即使后续无法确认失败原因。优先量化“首次失败 → 配置释放请求 → Android 报告状态 → 入站取权／第二次拨号”的时间，记录错误分类及未取权原因。若重复样本显示入站经常紧跟首次失败，再单独试验短暂让出出站通道，保留连接失败的出站兜底。

## `disableBluetooth` 的接收及执行

1. **固件接收。** `libairplay.so` `0x4da60` 起处理 `/command`，解 binary plist 后按字符串 `type`（`0x4dac8`）及字典 `params`（`0x4dae8`）取值，在 `0x4db0c` 调用 `AirPlayReceiverSessionControl`。`dio_manager` 的 `s_handleSessionControl` `0x1e9330` 转入异步事件。注册表 `0x1e6550` 中，`startSession` 与 `disableBluetooth` 分别绑定 `airplaySessionStarted` `0x1eb210`、`airplaySessionDisableBT` `0x1e84e0`。后者检查参数字典和当前对象，在 `0x1e8568` 取字符串 `deviceID`（常量对象 `0x340970`），随后按传输类型和该地址请求 `updateSmartphoneMode(true, …)`（`0x1e85c0`）。
2. **固件落地。** `CDIOManager::updateSmartphoneMode` `0x1e72d0` 经蓝牙控制器作业提交。`CBluetoothController::onJob_enableSmartphoneMode` `0x207d80` 在代理可用时直接调用其更新接口，否则将命令去重入队。无线传输选模式值 4。蓝牙服务 `CBluetoothSmartphoneIntegration::updateSmartphoneMode` `0x1ed290` 先解析地址，模式 4 跳表项（`0x34c4cc` 的第 4 字节）转到 `0x1ed518`。重定位 `0x3f3560` 指向 `ActiveNonDeviceSmartphoneMode` 虚表 `0x3e97c0`。报告对象释放后进入 `disconnectFinished` `0x1ec0c0`。若活跃模式对象仍在，调用其虚表槽（指针项 `0x3e97f8`），随后提交 `allowSAP(false, false)` 和 `allowA2DP(false)`。该槽的 `doActivate` `0x1f0b50` 先调用 `switchAllowHFP(false)`，再调用 `applySettingAccessibleMode(3, false)`。
3. **断开范围与归还。** `switchAllowHFP` `0x10cf60` 在有效状态变化且内部标志（对象偏移 +0x1e21，含义待核）非零时进入 `performAllowHFP`。关闭分支 `0x105a28` 调用 `enableBtDSIServices(6, false)`，遍历可信设备，给每个 `isServiceConnected(2)` 的条目按该条目自身地址构造服务断开动作（`0x105b70`，服务列表含 PIM 服务及服务 2）。DIO 停止路径中，`CSIService::enableBTStack` `0x2120f0` 提交 `updateSmartphoneMode(false, 空字符串, 0)`。蓝牙模式释放旧对象后，其析构 `0x1f0e10` 请求 `switchAllowHFP(true)` 和 `applyUserSettingAccessibleMode(true)`。指定手机发起的命令因此可改变车机整体服务策略。静态路径确认策略切换和提交动作，底层控制器的执行顺序、其他手机及每个 profile 的现场结果仍待观察。
4. **应用和实车。** `AirPlayClient.disableBluetoothAfterActivation`／`evaluateBluetoothDisable` 用本轮 SETUP 声明的手机身份填入 `params.deviceID`，等待 RECORD、接收端 `bluetoothIDs`、Wi-Fi iAP2、当前工作和 CarLife 真实源。取得 RTSP 写锁后复查源凭据和代次，每个有效 SETUP 最多尝试一次。相同 BT owner、200 已接受且 Wi-Fi 控制存活时，`BtLinkRecovery.decision` 暂停该次补连。12 月 14–15 日四次样本横跨两种启动顺序，在 200 后 188–291 毫秒观察到目标车机 ACL 断开广播。用户同时报告 CarLife 断开也会重置停车记录，停车助手的实际触发条件未确认。[历史报文封装复核](vehicle-tests/2026-11-13-q4-network-comparison/disableBluetooth-envelope-review.md) · [两种顺序与停车反馈](q4-carplay-interaction-model.md#2026-12-15-恢复投屏后的蓝牙断开请求)

## 两条启动顺序的复测口径

| 顺序 | 同轮记录 | 判断边界 |
| --- | --- | --- |
| CarLife 先启动 | CarLife 控制握手及缓存/真实首帧、BT 双向争用、凭据和端点、Wi-Fi iAP2、RECORD、命令与 ACL、车上画音连续性、停车助手是否写入。 | 已有提早接源后继续运行的正向样本。补测冷车、用户手动停止后回连、多手机同时在场时各自的 HFP/ACL 状态，以及断开 CarLife 是否单独触发停车记录。 |
| CarPlay 先连接 | 同样记录 BT/Wi-Fi 各阶段。先确认提示画面和命令延后，再记录 CarLife 晚到的新源、命令实际写入、ACL 与画音变化。 | 旧版曾在源未就绪时提前交接，晚启动 CarLife 随后连不上蓝牙。当前在源抵达后才可提交，仍需验证车机自主断蓝牙和 CarLife 暂停/重建两种情况。 |

优先记录同一代次上的首次用户可见画面、声音、停车记录和真实离车事件。若后续获准做对照，分别单独改变断蓝牙请求开关或重拨间隔，用会话结果和用户观察确认收益。RTSP 响应、链路 ACK 或本地写出只用于定位阶段。
