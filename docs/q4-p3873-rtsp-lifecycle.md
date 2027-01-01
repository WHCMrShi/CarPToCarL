# P3873 CarPlay 接收端会话与再激活

固件支持在同一控制连接上先激活会话、再追加媒体流。已激活的会话能在有效 SETUP 后直接启动追加的 PCM 接收线程。RECORD 可以再次进入启动逻辑，仍会经过平台层并创建网络变化监听。现有证据支持保留已实车使用的先视频后音频顺序，优先把各次 RECORD 的触发和结果分开观察。追加音频后车内正常出声是否依赖补 RECORD，仍需要单变量车测。

## 固件状态和应用对应点

下列状态按 `libairplay.so` 的对象和分支归纳。应用对照为 `3d0955c` 的 `SessionController.onCarPlayEndpoint` 和 `AirPlayClient`。表中固件地址均为 ELF VA。车机的实际资源归属、媒体解码和音频输出还需要各自的证据。

| 转换 | P3873 固件判据与动作 | 应用对应点 |
| --- | --- | --- |
| 控制连接 → 会话配置 | `AirPlayReceiverServerControl` `0x4c530` 在 `0x4d1e0` 识别 `SETUP`，同连接的会话指针位于 `+0x10`。`0x4d42c–0x4d45c` 复用已有对象，或由 `0x4df08` 调 `AirPlayReceiverSessionCreate`。`AirPlayReceiverSessionSetup` `0x59a70` 的 `0x59af4–0x59b88` 有一次性配置标志 `+0x45c`，之后继续解析请求。`0x4d498–0x4d4a8` 写 SETUP 状态及 `playing`。DIO `s_sessionCreatedCallback` `0x1e9360` 安装 delegate 并发布创建事件。 | `runInitialSetup`、`AirPlayClient.runSetup`，随后 `connectEventChannel`。会话对象、配置应答和事件通道各有阶段。 |
| 配置 → 屏幕流 110 已配 | `0x59c94` 起读取 `streams` 并按 `type` 分派。110 在 `0x59d8c` 检查屏幕上下文，`0x59dc8` 调 `AirPlayReceiverSessionScreen_Setup`，`0x59e58` 打开数据端口。`0x59ec0–0x59ec4` 在已激活的情况下直接进入启动屏幕接收线程的路径 `0x5ad8c→0x58720`。 | 先 `assertModes` 声明资源，再 `runScreenStream` 和 `VideoSender.openDataPort`。当前的提前连接利用车机监听就绪时机。应用注释记录了未先声明资源时的 400，本次未定位到能把所有 400 归为该原因的固件分支。 |
| 流已配置 → RECORD 激活 | `RECORD` 方法分派 `0x4cf70`，`0x4cf9c–0x4cfa8` 在未见同一连接的 SETUP 状态时返回 455。成功 SETUP 同时设置两个受测字节。`0x4d750` 调 `AirPlayReceiverSessionStart` `0x5c1d0`，从已配置的监听建立事件 HTTP 客户端（`0x5c250–0x5c274`），按需启动媒体接收线程，调用 `startSession` 平台控制（`0x5c3fc`），置会话活动标志 `+0x45e`，走有条件的 delegate 调用。P3873 DIO 注册的控制 delegate 在 `0x1e9330`，可接收 `0x5c838–0x5c858` 分派的 `startSession`。随后 RTSP 层启动网络变化监听并置 `+0xbf`（`0x4d778–0x4d7b8`）。 | `AirPlayClient.record`，随后 `VideoSender.startPassthrough` 和 `CarLifeHijack.attach`。RECORD、控制认证、真实源首帧三个时间点需要分别记录。 |
| 活动会话 → 追加 PCM 100/101 | 100/101 分别选择会话 `+0x498` / `+0xcd0` 的上下文（`0x5a110–0x5a13c`、`0x5a4f8–0x5a510`），打开媒体端口。`0x5a41c–0x5a428` 在 `+0x45e` 已置且缺接收线程时进入线程创建路径，`0x5acb0` 启动线程。SETUP 也经过 `setUpStreams` 平台控制（`0x5a4c0`、`0x5aa40`）。 | `startAudioChannel` 调 `setupQ4MediaAudio`。主路成功且控制会话就绪时才尝试 `setupQ4AlternateAudio`。主路发送器已运行后会补 RECORD，101 本地发送器还要求该 RECORD 成功及当前音频会话凭证有效。 |
| 活动会话 → 补 RECORD | 上述状态测试覆盖 `+0xbd`、`+0xbe`，排除了 `+0xbf`。仍可进入 `AirPlayReceiverSessionStart`。已存在的 100/101 接收线程可分别由 `0x5c504`、`0x5c61c` 跳过创建，屏幕线程也有实例检查（`0x58750`）。`startSession` 平台处理 `0x496f0–0x496fc` 仍置平台启动标志并调用 `0x47fe0` 更新音频，RTSP 成功路径再次经过网络监听建立。 | 首 RECORD 时若 Wi-Fi iAP2 尚未就绪，限时等待就绪后重发 `assertModes`、再 RECORD。追加音频后另有一次补 RECORD。真实源晚到时可能再由独立的屏幕恢复任务补 RECORD。 |
| 部分 TEARDOWN → 会话仍保留 | `TEARDOWN` 分派 `0x4d560` 调 `AirPlayReceiverSessionTearDown` `0x595e0`，先经 `tearDownStreams` 平台控制（`0x59660`），有非空 `streams` 时按 `type` 遍历（`0x59668–0x59774`）。110 停屏幕流，100/101 处理各自音频上下文。`0x5978c–0x5979c` 按列表计数给 RTSP 层返回是否整轮完成。 | 正常代码没有发送 RTSP TEARDOWN 的路径。部分释放是固件具备的转换，应用的本地源停止和视频口恢复没有这层语义。 |
| 全量 TEARDOWN / 关闭 → 释放会话 | 无 `streams` 或列表为空进入 `0x598b8–0x5993c` 的整轮清理，涉及计时器、屏幕、音频和媒体时钟。明确 TEARDOWN 时 `0x4d658–0x4d6b0` 停网络监听、释放连接的会话引用并清状态。连接回收也有无列表 `TearDown` 调用（`0x49cec`）。DIO `onEvent_sessionFinalized` `0x1eaba0` 停终结计时器、取消自身会话引用并通知状态。 | `SessionController.retireSession`、`AirPlayClient.close` 和连接代次护栏。停止后旧会话的异步工作应失效，重连由新控制连接与新 SETUP 推进。 |

### 重复请求与归属

- **SETUP 的复用范围在控制连接内。** 建链对象存在时复用同一 `+0x10` 会话，但请求仍会解析和处理。已建的 110 会在 `0x59d8c→0x5aeec` 返回内部 `-6719`。已建的 PCM 100/101 会在 `0x5a138–0x5a13c→0x5b57c` 进入同类错误。SETUP 失败存在 `0x5ad80` 按请求内容调用 TearDown 的回滚路径。因此响应丢失时自动重发同类型 SETUP 可能影响现有流。保留当前会话返回的端口和流归属，无法确认部分协商结果时应按现有失败路径回收。SETUP 入口还遍历其他连接，跳过自己和未置 `+0xbc` 的连接，符合条件时调用 `HTTPConnectionStop`（`0x4d288–0x4d2c8→0x49b90`）。因此用平行控制连接试探旧会话会干扰对照。
- **补 RECORD 有条件地重复启动。** 首次拒绝或等待失败与首个已成功的 RECORD 需要分开判断。`0x4d754–0x4d770` 分别汇入 453 或 500 等失败路径。已成功后再发，在分派层仍可进入启动流程，部分组件按实例跳过，但平台处理和监听器步骤仍可运行。本二进制不能给出普遍可重试次数、请求返回后的实际路由状态或重试间隔。正常样本中的多次 200 只说明该轮接收端接受了这些请求。
- **主屏归属经另一条路径变化。** DIO 的 `s_sessionModesChangedCallback` `0x1e9140` 及 `onEvent_sessionCurrentModeChanged` `0x1dd0c0` 将变更送到 `CDSICarplayImpl::updateMode`（`0x1dd254→0x2224e0`）。这与 RECORD 返回成功是不同观测点。应用的 `ResourceModes.change`、`requestUi` 和 `prepareScreenRecovery` 分别更新长期占用、临时借用和恢复意图。`assertSourceScreenModes` 在临时借用未释放时让恢复请求继续等待。首帧前 `screen native` 的一次性恢复例外属于应用策略，目前没有固件证据赋予所有同名请求相同含义。

### 两秒期限、iAP2 与音频的证据边界

- **两秒期限。** `SessionController.onCarPlayEndpoint` 注释沿用 10 月 17 日奥迪约 2 秒拆链的历史经验，音频 SETUP 当时约 2.05–2.16 秒。[上游流程对照](upstream-reference/2026-11-10-main-8c6007a/stream-order-audio-first-20261109.md)记录了取舍。P3873 复核看见屏幕线程在 `0x4fbe4–0x4fbe8` 传 10 给 `SocketAccept`，首 RECORD 的事件连接接受路径 `0x5c248–0x5c250` 也传 10，`SocketAccept` `0xb0730` 通过 `0xb0790` 的 `SecondsToUpTicks` 确认单位。两者分别约束线程在相应位置等 TCP 接入的时长。`dio_manager.json` 的 `carplaySessionCreationTimeoutMs=15000` 和 `carplaySessionFinalizationTimeoutMs=2000` 属于 DIO 会话建立和终结参数。这些路径均未证实屏幕 SETUP 成功到 RECORD 或首个媒体包之间还有固定两秒期限。固件其他层条件仍未查明，现有经验足以支持保留先视频激活的顺序。
- **Wi-Fi iAP2 后补 RECORD。** 底层 RECORD 入口未见 Wi-Fi iAP2 READY 谓词。DIO 的 `airplaySessionStarted(CFLDictionary*)` `0x1eb210` 更新连接状态并有路径投递 `CIAP2ServiceJobProxy::airplaySessionStarted`，`iap2ConnectWiFi` 的 `0x1e40c4–0x1e40cc` 也依次提交连接与会话已启动事件。控制认证可以晚于媒体会话启动。应用在认证晚到后重新声明主屏、补 RECORD 并分阶段声明 HID 文本输入模式。该做法是历史时序兼容策略，暂未证明车机需要其中第二次 RECORD 来提交已送达的资源声明。11 月 16 日源先起样本同时出现初次激活、控制就绪补激活和音频追加补激活，并且持续投屏约 42 分钟。三次均保留的观察无法区分各次作用。[车测时间线](vehicle-tests/2026-11-16-q4-morning-connection/analysis.md)
- **追加 PCM 后补 RECORD。** 固件会在已活动的会话里直接启动新 PCM 接收线程。再次启动还会执行平台音频更新，是否对 100 的媒体输出、101 的独立导航输出、压低及恢复音乐必要，仍未知。应用当前把 101 本地发送门槛绑在 RECORD 返回值上。仅略过请求会顺带绕掉现有发送门槛，无法解释听不到导航的结果。若以后做候选对照，应在同一 SETUP 结果、相同 101 本地启动和相同资源归属下比较，先观察正常版。

## 两种启动顺序的验证

先保持现有请求顺序，只读归纳已有日志。未来增加观测时，给每次 RECORD 记录同一会话代次、触发原因（初次、iAP2 就绪、音频追加、真实源交接）、当时已配置的流类型、资源版本、接收端状态和耗时。保留首个结果，避免就绪后的结果覆盖它。`SessionController` 现有 `activationRecorded` 会被 iAP2 就绪后的请求结果覆写，同时 `SessionTrace.markLinked` 在这段流程后继续推进。观察结果需要区分 RTSP 已接受、视频已本机写入、车机实际在显示。对于同时待处理的两类补激活，可先统计它们是否在同一会话内相邻、期间是否出现资源转换。只有确认因果后才考虑合并，无需增加重试。

| 启动顺序 | 先收集的停车对照 | 已知反例或限制 |
| --- | --- | --- |
| CarLife 源已起，随后连接 CarPlay | 分别标记 CarLife 控制接入、带配置 GOP 已可用、初次 RECORD、缓存回放、当前源连续更新和车内屏幕。观察 iAP2 就绪或追加音频补 RECORD 是否改变画面和触控。用音乐连续播放加一次独立导航验证 100/101 实际输出。 | 11 月 16 日有三次 RECORD 均保留且持续投屏的样本。它给出了正常对照，无法证明任一补发是必要条件。[脱敏车测](vehicle-tests/2026-11-16-q4-morning-connection/analysis.md) |
| CarPlay 先完成会话，CarLife 源晚到 | 先保持当前提示、空闲送图及真实源门禁，分别标记本机控制接入、真实配置和 IDR 写入、有效资源请求、`Q4ScreenHandover.recover` 结果和实际显示。车机原生 UI 借屏时观察恢复是否等其释放，普通后续 IDR 不应另起激活。 | 12 月 10 日两轮 RECORD 成功而 CarLife 保留段无成功握手、写入零帧，补激活无法产生源。11 月 9 日 E5 两次完成真实 IDR 写入且恢复任务返回 `ACTIVATED`，约 2.2 秒后仍收到 `screen native`，最终视频恢复耗尽。这表明一次资源声明与 RECORD 无法保证显示持续，也无法仅据约 2.2 秒做超时归因。[12 月 10 日记录](vehicle-tests/2026-12-10-q4-reconnect/analysis.md) · [11 月 9 日记录](vehicle-tests/2026-11-09-q4-151539/analysis.md) |

有停车基线后，才分别对照 iAP2 就绪补发和追加音频补发，一轮只改变一个阶段。检查首屏及画面持续更新、触控与方向盘按键、媒体和导航实听、原生界面切入退出。通过正常断开操作观察旧会话退役，并在下一次正常启动确认新 SETUP 和媒体恢复。无需构造重复 SETUP、部分 TEARDOWN 或刻意延后首次 RECORD 来验证正常连接。若画面、音频或重连退化，恢复基线并记录首个发生差异的阶段。

## 复核方法

- `.tmp/fw-root/libairplay.so` 与 `.tmp/fw-session/airplay.bin` 的 SHA-256 均为 `10b9eb6dd9defb3f6e8e4cd9a615a05c154617d21446cf64500322b9cb77c629`。`dio_manager` 与 `.tmp/fw-session/dio.bin` 均为 `933f7b3d6d5ff9db11bd833386777cd5d66c496ba9ed7314b18094181bbe82f4`。
- 用 `.tools/android-sdk/ndk/27.0.12077973/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-objdump.exe -d --start-address=<VA> --stop-address=<VA>` 直接复核相邻基本块，用 `llvm-readelf.exe -Ws` 核实符号。`.tmp/fw-session/airplay.txt`、`dio.txt` 可定位交叉调用。部分未导出的函数在反汇编显示为其他符号加偏移，上文以入口 VA 和动作辨识。方法名 `RECORD`、`SETUP`、`TEARDOWN` 分别在 `0x105ff0`、`0x106028`、`0x1060c0`，`streams` 常量对象在 `0x1072f8`，平台命令 `setUpStreams`、`startSession`、`tearDownStreams` 的常量对象分别在 `0x109088`、`0x1091b8`、`0x108c08`。此 ELF 的只读 LOAD 段 VA 等于文件偏移。
- 本轮为静态复核和已有脱敏记录对照。未改应用行为、未构建、未安装或连接实车。
