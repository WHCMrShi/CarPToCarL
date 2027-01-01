# P3873 导航混音、首字与尾音

2026-12-16 更新。下文 200 ms 是原实验值。[当前 80 ms 适配](q4-carplay-interaction-model.md#2026-12-16-主音频和导航-pcm-预缓冲降至-80-ms)见 `d43d04d`。代入下文的积压裁剪公式，门槛为 9,600 个样本（200 ms），与起播预缓冲是两个量。降低请求值不会把裁剪门槛降至 80 ms。

2026-12-15，对照应用 `fe0ff38`。P3873 给 101 PCM 分配独立的导航输出。手机发出的压低与恢复命令另走一条事件路径。车机上层用这两个事件开关一项音频连接需求，所查分支没有按手机传入的分贝和时长生成音量曲线。**保留无线 PCM 和车内混音，修正手机端什么时候请求压低和恢复，以及自然结束时丢失的最后一小段 PCM。**

## 协议角色与 Q4 证据

[Apple WWDC16 音量和资源管理](https://developer.apple.com/videos/play/wwdc2016/723/?time=354)说明导航提示走独立的 Alternate Audio，可与主音频并存，无需为播报借用主音频。播报期间调导航音量，背景音乐压低，结束后恢复媒体音量控制。[交接记录](q4-carplay-interaction-model.md)引用 Apple Accessory Interface Specification §23.2.8.2.9 和 §23.3.7.1/.2，命令方向为手机到车机。本次只复核公开资料，未取得现行完整 MFi 规范。352 样本、200 ms 预缓冲请求、500 ms 渐变请求及 −20 dB 是本项目的选择。

旧版未发压低命令时，用户也听到音乐变小，音量类别仍为 Entertainment。加入命令后用户观察到 Navigation。[11 月 19 日 CarPlay 先连的 PCM 版](vehicle-tests/2026-11-19-q4-152525/events.redacted.log)有 11 对成功应答，用户反馈首尾及时、音乐正常压低，仍有爆音。[11 月 20 日 CarLife 先起的另一版](vehicle-tests/2026-11-20-q4-oboe-best/events.redacted.log)首段 449 包中本机队满丢 25、过龄丢 70。版本不同，不能归因于启动顺序或车机混音。此前实听也不能证明当前版本已消除爆音。

## 压低和恢复如何传到车机上层

1. **命令解析。** `libairplay.so` 的 `AirPlayReceiverSessionPlatformControl` 在 `0x49120–0x49248` 分派 `duckAudio` / `unduckAudio`。有效非负 `durationMs` 除以 1000，读取失败或负数时用 0.5 秒（`0x49250`、`0x493a0`）。`volume` 缺省为线性值 0.2。对有效值，≤ −144 dB 取 0，≥ 0 dB 取 1，其间计算 `10^(dB/20)`（`0x49270–0x49294`、`0x49518–0x49538`）。本应用的 −20 dB 对应约 0.1。回调槽 `+0x70` 或 `+0x78` 为空也能返回 0。
2. **异步转交。** `dio_manager` 的 `s_duckAudioCallback` / `s_unduckAudioCallback` 在 `0x1e8f50` / `0x1e8fe0`，经 `0x170ec4` / `0x170f10` 排队。事件处理 `0x1dcdd0` / `0x1dcf00` 在 DSI 实例可用时把秒换回整数毫秒，交给 `CDSICarplayImpl` 的 `0x21a0f0` / `0x21a220`。两处调用分别带时长和线性音量、仅带时长。RTSP 成功不代表这些后续动作已完成。
3. **上层只看事件类型。** `product-all.jar` 的 `DSICarplayObservableListenerImpl.duckAudio(int,double)` 保留两参数，`unduckAudio(int)` 保留时长。但 `CarplayAudioDuckingTrackerImpl.track` 中 `lambda$track$360` / `361` 直接返回 true / false，两路合并、初始 false。这里没有取数值、等待音频包或按 500 ms 自动恢复的步骤。
4. **并行申请。** `CarplayAudioConnectionsRequirementsTrackerImpl.combineState` 字节码偏移 6–43 对 DEFAULT 始终请求 `REQUIRED_FADEDIN`，LOWERING 随上述布尔值在该状态与 `NOT_REQUIRED` 间切换，MUTE_CALL 另随通话状态，再合并主路需求。`AudioConnectionManagerImpl.audioManagementAction` 把对应连接交给音频管理。

下表由 `CarplayAudioProfile`、`CarplayAudioConnection` 和 `de.eso.mw.audio.api.AudioConnection` 静态初始化串联得到。`dsiValue` 表示连接编号，不能按数字大小排列优先级。下游的实际衰减量、渐变、电话期间的可听优先级和功放输出仍未确认。

| 需求 | 音频连接 | dsiValue |
| --- | --- | --- |
| DEFAULT | `CL_ANN_AMP_DIO_ANNOUNCEMENT` | 154 |
| LOWERING | `CL_ANN_AMP_DIO_LOWERING` | 155 |
| MEDIA | `CL_ENT_AMP_DIO_MEDIA` | 162 |
| MUTE_CALL | `CL_FCT_AMP_MUTE_CARPLAYCALL_ACTIVE` | 207 |

## 101 数据和首字

- **独立输出。** `libairplay.so` 在 `0x484b4–0x484f0` 安装输出及预缓冲回调。`AudioStreamPrepare` 的 `0xf0678–0xf0690` 对 101 创建 `ANN_DIO_NAV`（字符串 `0x135038`），100 / 102 经 `0xf0908` 查主路。下行线程在 `0xf24a0` 调输出回调，`0x47e34` 进入 `AirPlayReceiverSessionReadAudio`，`0x54558–0x545ec` 选择 101 的 `+0xd08` 抖动缓冲，100 在 `0x54650` 取 `+0x4d0`。随后 `0xf24f8` 调驱动接口。读取数据与扬声器出声仍隔着驱动、路由和硬件。
- **启动静音。** 下行线程进入读取循环前，`0xf22e0–0xf230c` 可调用 `RTPJitterBufferStartPrebuffering`（重定位 `0x15ea48`），再调用 `sendMutePackets` 写本地静音。传入的 500 ms 供循环判断，`0xefa50–0xefab0` 允许根据驱动等待时间提前退出。这是线程启动路径，不能给每句播报追加 500 ms 等待或手机静音包。
- **预缓冲和裁剪。** [SETUP 及欠载分支](q4-p3873-carplay-adaptation-review.md)表明当前配置采用时间预缓冲，读不满且无后续节点时可重新等待。`0x60f20–0x60fb0` 可抬高缓冲时长，只有两个标志都置位才重新记时。预缓冲放行时 `0x61660`、入队时节点数接近上限 `0x610fc` 都会调用 `0x5f7e0`。它按两个列表的时间戳跨度及帧长估算积压（`0x5f750`），超过 `max(200, 缓冲毫秒数 + 20) × 采样率 / 1000` 时尝试移除队首节点（`0x5f820–0x5f908`）。按 200 ms、48 kHz 计算为 10,560 样本，相当于连续 30 包的时长。此值不等于队列容量，不能据此认定实车已裁掉首字。保持手机原节拍，避免成批抢发。

## 手机修正与验证边界

基线 [NavigationAudioSender](../app/src/main/java/io/github/shaonialife/carptocar/audio/NavigationAudioSender.kt) 在写首包前请求压低，零写也会触发。前句已安排延后恢复时，若后一个空段调用 `end(null)`，会取消原定时并立即安排恢复。现以首个正数写入触发异步压低，零写继续消耗序号、时间槽和 nonce，保留首个有效 RTP 标记。空段不触碰前句的恢复。末包按本地写完时间加一帧和原请求缓冲估算恢复，既有 60 ms 空闲判定不重复累加。相邻有效句沿用取消待恢复的逻辑，关闭仍按原策略恢复。这个估算没有声学反馈。

自然空闲时，若同一来源、代次和格式已有完整包入队，才把尚存的 1–351 个输出样本保留，末包未用位置清零。沿用原始样本年龄、队列和过龄检查。纯残片、换源、过龄和关停不补发旧尾音。保留固定 352 样本，无额外常驻任务。仅涉及已产出的 PCM，未改变重采样器的内部滤波历史。

[JVM 用例](../app/src/test/java/io/github/shaonialife/carptocar/audio/NavigationAudioSenderTest.kt)覆盖本机 UDP 解密逐样本、末包清零及时间戳、零写标记、换代、空段、连续句和自然恢复。构建结果随本轮统一验收记录。尚未实车复测。停车时分别按 CarLife 先起与 CarPlay 先连，核对长静默后首字、短句、紧邻两句、末音、音乐恢复和音量键类别，同时确认正常借屏期间音频持续。

复核沿用[本地 ELF 方法及散列](q4-p3873-rtsp-lifecycle.md)。Java 用 JDK 17 `javap -c -p` 核对 `de.eso.mw.smartphoneintegration.bl` 下的 `dsi.carplay`、`resource.carplay.audio` 及 `resource.audio` 包。`product-all.jar` SHA-256 为 `fc7a58d6beee3b6e74c3fa3aff0dd07b51991ae9408671421799c2841216b089`。
