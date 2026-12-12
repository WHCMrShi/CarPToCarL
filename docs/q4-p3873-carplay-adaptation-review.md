# Q4 单车 CarPlay 适配复审 · P3873

2026-12-12，审查 `codex/audi-q4-etron-refactor` 的 `fbbbc68`，应用代码与 `aaa5538` 相同。只做静态分析与既有车测复算。保留 48 kHz PCM、视频直通和数据口局部重连。没有安装新包、改变连接时序或实车试验。

## 建议顺序

| 决策 | 工作 | 可核实的收益或理由 |
|---|---|---|
| 可以直接精简 | 跳过 type 130 和两次 RTSP 音量探测 | 每轮少 3 次同步往返，10 轮中这三次往返每轮共占 15～49 ms，中位 25.5 ms |
| 优先做启动实验 | 车机第一次有效 iAP2 探测到来就回应 | 当前 9 轮都多等了第二次，间隔中位 976 ms。能提前多少亮屏取决于后续协商和 CarLife 源 |
| 优先做音质验证 | 单独核对 101 首段丢包和长间隔后首字 | 历史实验首窗 449 包有 95 包在手机端被丢弃，最先要确认当前包是否仍有同一问题 |
| 再做时延实验 | 分开测试 100 和 101 的 `audioLatencyMs` | 固件实际把该值送进时间预缓冲。250 → 200 ms 是缩短 50 ms 请求时间的试验点 |
| 做画质实验 | 已有较新非关键帧时停发旧 IDR，保留非空 opcode 5 | 可以避免主动把旧画面送回解码器。接收库的屏幕超时由非空保活刷新 |
| 次要清理 | 核对源 SPS，简化重复 HID 命令，纠正音频失败归因 | 分别解决编码声明不匹配、按设备重复发文本状态、误报下次选档。没有证据表明它们是断连主因 |

## 证据范围

- 镜像为 `MHI3_AS_AUASUV_P3873.3.3873/Data/MMX3.fs_opt_ivi_CL37_MIB3MH_AU_AS_G4x_2302700PROD/11/opt_ivi_C5.img.swup`。[上次记录](q4-architecture-transport-review-20261212.md)有 SHA-256，目录 12 同哈希，只算一份。按镜像文件系统目录和簇链重新定位文件。以下镜像偏移为十进制字节，指令地址为各自 ELF 内十六进制虚拟地址。
- `smartphone_integrator.json`（1150107776）中 `children.carplay` 启动 `/opt/smartphone_integration/bin/dio_manager`（1141272704），配置目录指向该组件的 `etc`。两处相似内容分别来自 `dio_manager.json`（1150152832）和 `dio_manager.json.test`（1150218368）。剔除注释后的值相同。只以常规文件为配置依据。
- `libairplay.so`（1134289024）在 `0x104470`、`0x10cc90` 可见 `320.17.7`，和实车 AirTunes 版本吻合。另核对 `/iap2/lib/libesoiap2.so`（973660288）。`DELPHI AUDI 3162` 是应用拼接的厂商和型号，不能唯一识别固件。版本串、端口行为及能力吻合，仍未核验车辆实际装载的二进制或运行时覆盖。3874、4580 和其他车型只作历史背景。
- [12 月 11 日车测](vehicle-tests/2026-12-11-q4-transport/analysis.md)为 `1ac6bb1b249f-dirty`。两份轮转 RTSP 日志按同连接、同 CSeq 和应答方向匹配，解析完整的 SETUP 与命令正文。应用日志按时间和正文去重。两者覆盖时段不同，样本有重叠，不能相加。当晚尚未启用当前默认 101。日志只支持所记方向和时间点，不能据本机写出或 RTSP 200 认定车内可见、可听。
- Apple 公开的 [CarPlay 系统开发第一部分](https://developer.apple.com/videos/play/wwdc2016/722/) 和[第二部分](https://developer.apple.com/videos/play/wwdc2016/723/)说明 H.264 视频、主音频及高优先级提示音通道的用途。下面的私有字段、数值、握手及屏幕超时结论限于这份固件和本车证据。

## 一、每轮都没有得到有效结果的请求

| 调用位置 | P3873 实现 | 12 月 11 日 RTSP |
|---|---|---|
| [SessionController.onCarPlayEndpoint](../app/src/main/java/io/github/shaonialife/carptocar/SessionController.kt) 在屏幕 SETUP 后、打开视频数据口前调用 `runIapTunnel` | `libairplay.so` 的 `AirPlayReceiverSessionSetup` 在 `0x59d58–0x59d80` 和跳表 `0x106cd0` 分派 100/101、102、110。130 进入 `0x5ae20–0x5ae5c` 的不支持分支，继续下一流 | 10/10 回 200 和 42 B 空字典，无数据口。6～21 ms，中位 9 ms |
| [AirPlayClient.runAudioStream](../app/src/main/java/io/github/shaonialife/carptocar/airplay/AirPlayClient.kt) 拿到主路端口后，同步执行 `probeAndFixVolume` | 方法分派 `0x4cbfc–0x4d8b8` 没有 GET_PARAMETER 或 SET_PARAMETER，未匹配方法进入 `0x4cd38` 的 501 路径 | 两种各 10/10 回 501。同轮两个往返合计 9～31 ms，中位 17 ms |

三个往返逐轮相加再取中位。可省的等待分布在连接视频数据口前和音频启动前，不能全部算进首屏。保留事件通道入站、控制通道 `iAPSendMessage` 出站、主屏资源声明和 `duckAudio/unduckAudio`。本车不依赖 type 130 才能触控。跳过请求会改变与握手消息的相对时序。两种启动顺序都要验证拖动、媒体键、主路出声与导航压低恢复。

## 二、启动时等待第二个探测标记

[VirtualIap2Link.onCarBytes](../app/src/main/java/io/github/shaonialife/carptocar/airplay/VirtualIap2Link.kt) 在 `armMib3` 主动探测后，按 `EVENT_LINK_MARKER_THRESHOLD=2` 忽略第一个事件通道探测标记，第二个才经控制通道发探测和本地会话表。注释假定 MIB3 不会继续重发，本车 9/9 轮都走了第二次。第二个标记至本机投递 SYN|ACK 的中位间隔只有 109 ms。

| 12 月 11 日应用记录 | 第一次标记 | 第二次标记 | 间隔 |
|---|---|---|---:|
| CarLife 先接入 | 17:25:06.611 | 17:25:07.443 | 832 ms |
| CarLife 先接入 | 17:32:04.301 | 17:32:05.236 | 935 ms |
| CarPlay 先连接 | 17:36:03.686 | 17:36:04.684 | 998 ms |
| CarPlay 先连接 | 19:23:40.045 | 19:23:40.961 | 916 ms |
| 全部 9 轮 | | | 832～1,029 ms，中位 976 ms |

`libesoiap2.so` 的握手构造处 `0x3a180–0x3a200` 传定时参数 1000 并绑定回调。初发 `0x3a4d0` 与待握手状态下的回调 `0x3a5b0 → 0x3a540` 均调用 `0x3a310` 发送同一个六字节标记。接收端 `0x3a750` 核对六字节前缀，`0x3a964–0x3a9b4` 匹配就更改状态、通知监听方，未见必须累计两次的判断。这是库内握手机制，具体无线会话的运行分支仍需实测。

**只改首轮触发条件做对照。** 现有手机日志按长度和前两字节识别标记，无法据此复原全部六字节。实验限于已经发起探测、仍在等首次同步且收到完整匹配标记的当前会话。沿用原控制通道及会话表，不提前到屏幕 SETUP 之前，不重启已经同步的链路，不增加重试。比较首个标记至控制就绪、视频数据口至首段连续实时画面、实际亮屏和首声。记录协商重启、黑屏或按键失效。17:36 首次 RECORD 至 CarLife 控制口接入约 40.8 秒，改这处等待不能解决源未启动。

## 三、PCM 路径先查首段质量，再调预缓冲

**保留现有格式。** `libairplay.so` 的 `AirPlayAudioFormatToASBD` 在 `0x5f9f0–0x5fdf8` 对应 48 kHz、16 位 PCM，主路 `100/media 0x8000` 双声道，辅路 `101/default 0x4000` 单声道。接收路径 `0x559b8–0x559e0` 对应当前 16 位字节交换。常规 SETUP 回填类型、连接 ID 和数据口（`0x5a3ac–0x5a3e8`）。10 次主路均未给 controlPort，独立导航的历史记录也如此。现有缺端口就跳过同步包的逻辑合适。不要从 ALSA 周期倒推 RTP 包长。

**先确认 101 的首段。** [11 月 20 日实验](vehicle-tests/2026-11-20-q4-oboe-best/events.redacted.log)在 CarLife 先启动时，第一段空闲汇总为 449 包，写出 354、队满丢 25、过龄丢 70、UDP 零写 0。合计丢 21.16%，随后增量仅 32/47,267，约 0.068%。95 包折合约 697 ms 样本，无法还原连续缺音时长。末次累计过龄数恰好也为 95，两个统计口径不要混用。11 月 19 日相反顺序的实现版本不同，不能据此归因于启动顺序。

- [NavigationAudioSender.sendSpeech](../app/src/main/java/io/github/shaonialife/carptocar/audio/NavigationAudioSender.kt) 对超龄包在 UDP 写入前就丢弃，当前首包日志在零写时也可能输出。按每段首个正数写入、入口拒绝、组包队满和过龄分别核对。先复测默认 101，再根据实测决定是否处理源突发或发送调度。降低车机缓冲救不回这些样本。
- 101 未激活时 `routeQ4NavigationAudio` 会消费独立播报并记一次丢弃。若上游确实在送独立语音，应直接显示 101 未启用的具体原因，保持主路继续播放。不要自动把两路 PCM 串接到一个时间轴。

**车机实际使用了哪个延迟。** 两路实车各 9 次声明 `outputLatencyMicros=80000`。当前 `latencyFor` 将两路请求都抬至至少 250 ms，12 月 11 日 10 次主路 SETUP 和 11 月 20 日 101 实验均请求 250 ms。

1. `dio_manager.json` 中 `audio.prebuffering.time.force=false`、`mainAltWiFi=80`、`data.enable=false`。100/101 共用 `0x5a110`，先查 force，关闭时走 `0x5aac0–0x5aaec` 读 `audioLatencyMs`。有效正数直接采用，否则读传输配置。经 `0x5a32c–0x5a35c` 取至少 32 ms 传入 `RTPJitterBufferInit`。32 是下限，80 是此配置的无线回退值，均不能当作实测最佳值。
2. `RTPJitterBufferRead` 在 `0x614d8 → 0x61618–0x6164c` 比较经过时间，未到期可填静音。可读节点耗尽且本次读不满时，`0x61580 → 0x61608–0x61610` 会重置预缓冲标志。之后入队经 `0x61098 → 0x60f20` 可重新等待。尚有未来时间戳节点时也能只补空档。手机端的 60 ms 空闲分段不足以判定车机一定重新等待。
3. 先不播导航，只把主路请求从 250 改到 200 ms。另一次把主路恢复到基准值，只改 101。保持 352 样本、队列、发包节奏、本地 250 ms 过龄线不动。[NavigationPromptDucking.end](../app/src/main/java/io/github/shaonialife/carptocar/audio/NavigationPromptDucking.kt) 也使用 101 请求值，先固定恢复时点以隔离变量，再测联动。复测冷启、暂停恢复、连续音乐、短间隔和长静默后首字、尾音与音乐恢复。以车内实听或同步录音录像为准。出现欠载、爆音、漏字、音画同步恶化或没有可测收益就维持原值。

## 四、屏幕保活与源编码

[VideoSender](../app/src/main/java/io/github/shaonialife/carptocar/video/VideoSender.kt) 直通时每秒发屏幕保活，空闲约一秒又重发最近的 IDR。该 IDR 之后可能已有更新画面。12 月 11 日 9 次均声明带统计体，309 条抽样保活均为 opcode 5、157 B。17:25:08.746 写出关键帧，随后两帧未标关键帧，08.785 报回放 42/42。09.800 写出非空保活，09.958 又发旧 IDR，10.361 下一帧是新关键帧。没有证据表明车屏已经回跳或花屏。

- **测试不再回灌旧画面。** 接收库 `AirPlayReceiverSessionScreen_ProcessFrames` 在 `0x5e390` 查表 `0x10af18`。非空 opcode 5 到 `0x5e454–0x5e464` 更新活动时间并释放数据，不走解码。超时比较 `0x5dff8–0x5e00c` 读同一时间。空体在 `0x5dfb4` 走其他分支，不能替换成空包。只对本轮已写出真实源 IDR 和后续非关键帧、且带正文保活正常的情况试停旧图。保留首次提示画面、恢复所需的有效关键帧、屏幕保活、UDP 保活与 RTSP 反馈。验证静止 30、60、120 秒后的续帧、画面内容、拖动及连接存活，排除上层另有停画超时。
- **真实源 SPS 与尺寸不匹配。** 15 条 SPS 均解析为 1412×654。9 条 CarLife 路径含回放，Baseline Level 3.0，另 6 条提示图为 4.0。每帧至少 89×41 = 3,649 宏块。[Android 平台 AVC 等级表](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/media/java/android/media/MediaCodecInfo.java#L2960-L2967)中 3.0 与 3.1 分别上限 1,620 和 3,600。若真达 60 fps，218,940 宏块/秒也超过 3.2 的 216,000。应用直通从 SPS 复制等级，改本机编码器的 `avcLevelFor` 对此无效。能控制源编码器时按实际码流校正，无法控制时仅诊断。没有本车因此拒绝解码的证据，不改写 SPS、缩画布或加转码。
- **不动屏幕延迟和封装。** 屏幕 SETUP `latencyMs=25`，`0x5dca4–0x5dcd8` 在缺失或零时才读配置 70。当前 VideoConfig `0x04` 未置尊重时间戳位，`0x5e70c` 和 `0x5e3a8 → 0x5e948` 对应本地时钟。配置关闭 esogfx 时间戳并开启直接解码，`0xfbfdc–0xfc058` 区分直接和缓存实现。没有固定多等 25 或 70 ms、积压 30 帧的依据。当前四字节 NAL 长度还可走 `0xf8964 → 0xf8ab8` 原位转换。

## 五、清理误导性判断，不扩展回退逻辑

- **HID。** 10 轮 RTSP 共 40 次 `hidSetInputMode`，全部 mode 0。每个阶段对两个 UUID 分别发。接收库 `0x56d08–0x56d9c` 转给 `dio_manager` 的 `0x1ddda0–0x1dde24`，该回调只读取模式并更新文本输入状态，未见按 UUID 启用触摸。先纠正注释，有条件再试每阶段发一次，核验文本输入、触摸和媒体键。异步请求不能按四次往返计算首屏收益。
- **音频档位。** `attributeAudioTeardown` 在排除疑似冻结和无真实输入后，仍会由不足 20 秒的拆链推断档位不兼容，提示下次换档或只传画面。默认 `AudioProfileMemory.order` 又将已声明的原生主路 PCM 放回第一位，`startAudioChannel` 也会清除全部拒绝的旧状态。本车应直接记录实际失败阶段，取消仅凭时长给 PCM 判不兼容和错误提示。保留手动选择与明确的 SETUP 失败信息。
- **保留 RECORD 时序。** 10 轮有 36 次 RECORD，分别涉及初次激活、控制晚到、源接管和追加音频。库在 `0x5c410` 置已启动标志，后加 100/101 在 `0x5a41c–0x5a428 → 0x5ab74–0x5acb0` 可启动接收线程。补发 RECORD 还经过平台启动路径，应用也以它成功为启动 101 的条件。暂不删除或推迟主路。固件的建会、HTTP 和进程看门狗属于不同阶段，不用它们改手机端的激活等待、反馈或重连周期。

另核对了每秒一次的媒体更新。`dio_manager.json` 启用 Now Playing 订阅。在 RTSP 记录里按链路帧长度和消息长度都完整、首条为 `0x5001` 筛出 6,108 条，去掉外层链路序号和校验后只有一对相邻消息完全相同。没有证据支持为了省带宽直接停掉进度更新。

所有实验均应分别覆盖 CarLife 先启动和 CarPlay 先连接，固定手机、音源与版本，每轮只改变一个因素。单车分支可以在会话建立时集中决定这几处行为，继续读取本次声明的能力与返回端口，无需另建车型数据库。
