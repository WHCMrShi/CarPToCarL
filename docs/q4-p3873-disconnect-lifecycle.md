# P3873 会话保活、异常断开与恢复

固件证据来自 P3873 提取物 `libairplay.so`、`dio_manager` 及 `dio_manager.json`。下文地址均为 ELF 虚拟地址（VA）。手机实现对照重构分支 `3d0955c`，实车现象沿用[连接实验记录](q4-carplay-interaction-model.md)中的原构建标识。本次为静态核对，未安装、未路测。

## 固件断开和收尾

| 所属路径 | 固件条件与动作 |
| --- | --- |
| 会话活动 | `AirPlayReceiverServerCreateWithConfigFilePath` 的创建分支在 `0x4bfe0–0x4bff0` 写入默认值 10，`AirPlayReceiverSessionCreate` 在 `0x53b18–0x53b44` 将其乘以 1,000,000,000，形成 10 秒阈值。`AirPlayReceiverSessionStart` 在 `0x5c460–0x5c490` 设置 250 ms 周期检查（250,000,000 ns）。回调 `0x50360` 比较两个活动计数，分别有音频接收路径 `0x51d90–0x51d9c` 和 RTSP `/feedback` 路由 `0x4cb4c–0x4cb5c` 更新。任一计数变化即更新最近活动时间。双计数保持且超过阈值时还要经过 `0x50468–0x50490` 的保活 socket／会话状态条件，才以 `sessionDied` 调用 ServerControl（`0x504d8`）。固件日志的 “no audio” 省略了 feedback 计数条件。 |
| 低功耗 UDP beacon | 协商低功耗保活后，SETUP 可打开 UDP 并回填 `keepAlivePort`（`0x5af44–0x5afb0`）。低功耗接收线程监听 beacon 和终止信号，每轮 `select()` 传入 30 秒（`0x4ffa0–0x4ffec`）。超时通过异步回调 `0x50310` 提交 `sessionDied`。线程在何次实车连接、何种活动状态实际启动，仍需运行证据。 |
| 屏幕 TCP | `ScreenRxThread` 在 `0x4fbe4–0x4fbe8` 只调用一次 `SocketAccept(..., 10, ...)`，`SocketAccept` 在 `0xb0784–0xb0798` 调用 `SecondsToUpTicks`。accept 成功即关闭原监听 fd（`0x4fbf4–0x4fc04`）。接收同一连接时，`AirPlayReceiverSessionScreen_ProcessFrames` 将默认阈值换成 10 秒（`0x5de2c–0x5de50`），对比最近成功处理的屏幕包时间（`0x5dff8–0x5e014`、`0x5e454–0x5e458`）。屏幕 opcode 4、5 在 `0x5e390` 的分派表中都进入 `0x5e454`，可独立更新时间。处理返回后停止屏幕会话、更新屏幕状态并退出（`0x4fcb8–0x4fcec`）。该线程路径没有二次 accept。屏幕线程结束是否必然立即撤整轮仍待核对。 |
| 接口变化 | RECORD 启动成功后注册会话使用的网络监听（`0x4d774–0x4d7b0`）。`_requestNetworkChangeListenerHandleEvent`（`0x4e710`）处理指定变化事件，检查控制连接对应接口。接口信息查询失败、缺少运行标记或接口处于非活跃状态，进入 `0x4e7c8–0x4e800`，异步停止连接并发出 `sessionDied`。静态条件无法说明历史掉线时车机实际观察到了哪个事件。 |
| 事件应答与 TCP 保活 | 车机送出带完成回调的事件命令后开启 10 秒应答定时器（`0x4f738–0x4f784`），完成一个请求后若还有待处理项则重设（`0x4f84c–0x4f888`）。超时回调 `0x4f520` 读取对端地址并尝试辅助 TCP 探测，随后关闭探测 socket；该回调没有直接发出 `sessionDied`。控制 HTTP socket 另有 `SocketSetKeepAlive`（`0x4a060–0x4a074`），`0xb04b8–0xb0524` 将启用值 1 用作 TCP 空闲秒数，另设探测间隔 6 秒、次数 5。事件超时、内核探测及 `/feedback` 是独立路径。 |
| 断开与资源释放 | 控制 HTTP close 回调 `0x49c90` 在持有会话时走 `AirPlayReceiverSessionTearDown`（`0x49cec`），显式 TEARDOWN 也调用该入口（`0x4d5b8`），后者按请求可有流级范围。整轮清理分支 `0x598b8–0x59938` 取消定时器，调用各媒体／保活／事件清理并释放计时时钟。HTTP 析构清网络监听（`0x49dd4–0x49de8` → `0x49b40`）。`dio_manager` 另有会话结束回调 `CDIOManager::s_sessionFinalizedCallback`（`0x1e9070`）和 `CSIService::onEventAirPlaySessionFinalized`（`0x20e650`）。 |
| DIO 外围超时 | 配置 `timers` 的创建 15,000 ms、收尾 2,000 ms、HTTP 建链 800 ms 与 DSI 启动 10,000 ms 属于有名称的启动／结束阶段。创建计时可在 `CSIService::startCarPlaySessionStartupTimer`（`0x20df00`）核对，收尾有独立的 `onEventAirPlaySessionNotFinalized`（`0x20ce80`）。音频配置的 `timeout=5000` 为路由确认等待，配套 `reportTimeout=false`。这些配置无法证明稳定推流阶段的音频静默、RTSP 反馈或视频端口恢复门限。 |

## 手机实现与实车证据

- `AirPlayClient.startFeedbackLoop` 独立串行发送反馈，每次请求返回后再睡 1 秒，所以实际发送间隔还含应答等待。单轮 I/O 异常后结束本代反馈线程；控制读线程的 EOF／异常由 `closeIfCurrent` 释放本代控制与事件 IO、保活资源及等待中的请求。`connectEventChannel` 和 `respondEventRequest` 独立消费和应答车机事件，宜与反馈和控制侧故障分别对时。代码注释里的“约 3 秒”源于 2026-10-17 手机侧时序推断，“6.5 秒”来自早期拆链观察，均未在 P3873 对应到单独反馈计时器。
- `AirPlayClient.startKeepAlive` 只在返回有效 `keepAlivePort` 时开工，实际间隔 5 秒；注释中的 10 秒超时对应早期奥迪 3315 日志推断。此处应与 P3873 的低功耗 30 秒接收等待和组合活动 10 秒阈值分别核对。`VideoSender.maybeSendKeepAlive` 在独立视频连接上约每秒发送带统计的 opcode 5，补图由直通循环管理。播出音频可补会话活动，无法替屏幕连接续期；屏幕保活的本机写入也无法证明车机解码。
- `VideoSender.reconnectDataPort` 在直通写入或保活失败后重拨原端口，最多 3 次，每次连接超时 2 秒，失败后等 500 ms。所谓“8 秒恢复窗口”来自该函数注释引述的 WinPlay 1.2.4 日志，P3873 的屏幕线程在首次 accept 后已经关闭监听，未找到同一轮自动复开原端口的路径。若原端口偶然接通，也需确认它属于新接收实例并重新商定流状态；单凭 TCP 成功就以旧 SETUP 的密钥把计数归零，存在计数器复用及车机无法继续解码风险。
- `WifiCarPlayConnector` 的网络丢失回调交由 `SessionController.onCarWifiLost`，按当前工作与已知凭据执行有界重绑。重绑为新 socket 恢复网络条件。单纯由 `WifiLinkWatchdog` 观察到的接口变化提供诊断。`recoverAfterFreeze` 用控制连接仍在且视频发送器运行判断是否停止恢复，并可沿用已开始的新 SETUP。该判据说明手机已恢复工作，车机画面仍需查验。视频端口重试耗尽后的 `onStreamEnded` 会回收音频并恢复蓝牙探测；应用被系统长时间停顿或 Wi-Fi 接口失效时，旧端口重试可能延后可用的新会话。
- 12 月 9 日两种启动顺序都出现多线程活动停顿，恢复时控制连接已断、视频原端口拒连。12 月 11 日留存样本未见原端口重拨成功。12 月 14 日另见约 14 秒停顿后 EOF，部分历史样本有手机 wlan0 地址消失或音频报网络不可达。它们与固件活动超时、屏幕接收超时或接口失效都相容。手机本机心跳迟到不能单独证明 Android 冻结，EOF 也不能区分固件走了哪条分支。明确停车离车的样本按正常收尾。

## 可验证的恢复改进

1. 先补同一会话代际的观测。分别记录控制 EOF、事件关闭、feedback 发／回间隔、UDP 与屏幕保活发送间隔、接口状态、播放器是否持续更新、视频重拨结果和新 SETUP 起点。车机若可取诊断，对时核对 `sessionDied`、组合活动超时、屏幕接收超时及接口失效日志。先用本地回环单独复现反馈读超时、控制 EOF 和屏幕失败，确认每代清理与调度各执行一次。
2. 在固定的 P3873 目标上做单变量对照，验证控制 EOF 或确认网络失效后直接退役旧代、等待有效网络和车机邀请，再建整轮是否更快。屏幕单通道失败且控制健康时，首选记录当前配置的原端口重拨结果并独立验证车机是否生成新流。若只能通过新 SETUP 恢复，则用新流状态重发配置并从关键帧恢复，同时验证主辅音频、触控和 UI。持续解码可用新一轮车机反馈中的持续统计及可见画面共同确认。
3. 两种启动顺序分别验收。CarLife 先启动时，检查源控制连接、有效缓存与实时帧能否被新一轮继续使用，车机持续更新画面且不需要重启 CarLife。CarPlay 先连接时，先确认等待源阶段的提示图、控制及媒体保活，再核对源迟到后的同会话接管；另在源已工作时断开，检查重建后是否从新关键帧恢复。分别记录是否需手动点车机、音视频连续性和从异常到可操作的时间。
