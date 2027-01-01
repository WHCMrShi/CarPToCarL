# P3873 视频解码、停画与恢复

2026-12-15，手机端对照 `fe0ff38`。P3873 可以在收到首个非空屏幕包后、解码前就报告视频活动。解码重试、屏幕线程退出和原生界面接管各有判据。**没有依据把静止时长、四个坏帧、一次写成功或一次 ACTIVE 用作手机主动重启传输的条件。**

## Apple 公开资料与适配边界

[WWDC16 第一部分](https://developer.apple.com/videos/play/wwdc2016/722/)说明手机提供 H.264 画面，车机负责接收、解码和显示，退出投影画面时会话与音频可继续。[第二部分](https://developer.apple.com/videos/play/wwdc2016/723/)给出倒车临时借屏及禁止再次借用的例子。[WWDC23 视频编码](https://developer.apple.com/videos/play/wwdc2023/10150/?time=945)仍建议兼容 H.264。以下分支属于 P3873，公开资料未给出这些错误码、重试次数或画面冻结时限。

## 屏幕流与解码器

地址为 `libairplay.so` 的 ELF VA，另标 DIO 的为 `dio_manager`。

| 观察点 | 触发条件与后果 |
| --- | --- |
| 视频活动 | 屏幕线程启动后请求状态 0（`0x4fc94–0x4fc9c`）。`ProcessFrames` 完整读入非空包体后在 `0x5e254–0x5e288` 增加总包数并设置回调，第一包的间隔门槛为 0。经 `0x5e2d0 → 0x5e51c → 0x5e5f8` 调 `0x5d9f0`，在 `0x5da6c` 请求状态 1，`0x5d830–0x5d85c` 对变化去重。此时尚未到 `0x5e310` 的处理分派，首包即使是 VideoConfig 或带正文的保活也可能使其进入 ACTIVE。 |
| 参数与画面 | VideoConfig 在 `0x5eab4` 调 `ScreenStreamSetAVCC`，`0xf8440、0xf8480` 转换参数，`0xf849c` 清头部已提交标志。下一次 `ScreenStreamProcessData` 先送头部（`0xf8930–0xf8960`），没有头部可返回 -6745。四字节 NAL 长度路径在 `0xf8ab8` 原位转换，再经 `0xf8b9c → 0xf7f10` 交视频实现。参数正常送入与画面实际呈现仍有间隔。 |
| 直接解码 | `dio_manager.json` 的 `screen.esogfx.directDecoding=true` 对应 `0xfbfdc → 0xfc040–0xfc058` 创建直接实现。运行态 1 经 `0xfa3b4` 进入回调，`0xf9d34` 调外部 `gfx::Decoder::feed`。耗时比较 10 ms（`0xf9d68`）影响日志级别。没有由此推导出的冻结判据，也不能把配置中的 cache=30 算成固定积压。 |
| 可重试 | `CDecoderDirect::cbDecoderErrorOccured` 在 `0xfa54c–0xfa594` 对 RETRY(0) 且运行态(1) 调用已安装的回调。DIO 在 `0x1fbf74–0x1fbf84` 注册 `s_videoDecoderErrorCallback`，`0x1e9134` 投递 forceKeyFrame 事件。处理方 `0x1de89c` 先核对会话有效性，再经 `0x1fd390 → 0x201790` 进入接收库 `0x573d0`，`0x5743c` 发命令。配置注释提到 flushOnError，外部解码器具体如何识别坏头、刷新缓冲或触发 RETRY 未核实。 |
| 不可恢复 | FATAL(1) 经 `0xfa600–0xfa61c` 置状态 6。后续 decode 在 `0xfa378 → 0xfa410` 失败，`0xfbe8c → 0xfbf08` 转为 -6776。若传回 `0x5e444`，非零结果经 `0x5e74c → 0x5e330` 计数，释放后走 `0x5e350 → 0x5e14c` 返回。此路径无需累计四次才退出。错误回调发生时若没有下一次送帧，不能推定线程已退出。 |

**停画与超时。** `badFramesThreshold=4` 来自配置。空体在 `0x5dfb4–0x5dfe4` 计数并调 `ScreenStreamReportBadFrames`，该实现 `0xf8c10–0xf8c8c` 只见日志。成功处理视频包在 `0x5e450` 清计数。非空 opcode 5 经分派表 `0x10af18` 到 `0x5e454` 刷新活动时间，不进入解码。无数据时 `select` 返回 0 后才走 `0x5dff8–0x5e014` 的[默认 10 秒活动比较](q4-p3873-disconnect-lifecycle.md)，超时可返回 -6722。接收仍正常时画面不变，或接收线程阻塞在 feed，均不能据此认定触发该超时。

## 从接收线程到界面状态

`0x4fcb8–0x4fcec` 停屏幕会话并区分返回值。0、-6723 对应 STOPPED(2)，其余错误对应 ERROR(3)。DIO 的 `onEvent_screenStateChanged` 经 `0x1dd9c0–0x1dd9d8` 查表 `0x33fd40`，向 `updateScreenStreamingState` 发布 SETUP / ACTIVE / STOPPED / ERROR 对应的 1 / 2 / 0 / 3。主屏资源变更另走 [updateMode](q4-p3873-rtsp-lifecycle.md)。

同版 `product-all.jar` 中，`DSICarplayObservableListenerImpl.updateVideoState` 调 `CarplayVideoState.fromDsiValue`。0、1、2、3 分别为 INACTIVE、SETUP、ACTIVE、ERROR。CarPlay 屏幕行为类 `Active.videoState()` 在 Java 字节码偏移 0–141 结合资源归属输出以下状态。

| 判定 | 输出 |
| --- | --- |
| 当前屏幕归 CarPlay、正在请求 CarPlay、UI 请求待办，任一成立，且借用集合非空 | PAUSED |
| 上述三项任一成立，且无借用 | 设备 INACTIVE 或 SETUP 均输出 SETUP，ACTIVE 输出 ACTIVE，ERROR 输出 ERROR |
| 三项全否 | NATIVE_TEMPORARY 输出 PAUSED，其余 DOWN |

启动阶段 `Starting`、`StartService` 继承的基础输出为 INACTIVE。`CarplayMainScreenManagerImpl` 将行为结果交给 `ScreenResource.updateVideoState`。`VideoState` 静态初始化偏移 68–77 把 ERROR 绑定到外部同名枚举，`RudiScreenImpl.toRudi` 偏移 43–51 将 `Screen.videoState().toRudi()` 写入屏幕对象。由此可见，只有满足归属和借用条件的 ERROR 才在这条路径对外可见。STOPPED 在仍需投影时可以显示为 SETUP。

## 车机界面最终切换

目录 11 的 [HMI 主程序](q4-p3873-instrument-phone.md) `main.fc36ab1783e4eb0e86d8.js` 中，`subscribeToVideoTeardown` 从文件字节偏移 `1596039` 开始。该文件与镜像内位置 `590151808` 的内容校验一致，SHA-256 为 `de97d22ab676eefdeadd817be9254cefd601d947ec8e520dd051992d72b23bae`。核对 `P1io` 上下文常量、`shouldEnterPrevContext` 和 `routeToPrevContextOrConnectedDevices` 后，CarPlay 分支可归纳为下表。Android Auto 有自己的路径。

| 条件 | 界面响应 |
| --- | --- |
| 前态为 Active、Setup、CheckDevice 或 Paused，后态变为 Down、Inactive 或 Error | 触发退出路由判断。当前界面不在手机互联应用内时，不切换用户界面。 |
| 仍在手机互联内，后态不是 Inactive，有可返回的前一应用 | 返回该应用。前一应用本身是手机互联时，进入已连接设备页。前一应用为收音机或媒体时，还要求当前娱乐分组存在且来源不是手机互联。 |
| 其余退出情况 | 根据 Asterix 服务可用性进入手机互联信息页或系统首页。 |
| 进入或恢复为 Active | `checkIfVideoStateActive` 请求视频界面。单纯进入 Paused 不满足上面的退出条件。 |

因此，底层停止、车机宣布播放、屏幕借用和界面退出不能互相替代。要从解码失败推断退回原生，还需看到错误沿屏幕资源状态传到前台，并且前后状态满足上述组合。没有发现这条路由本身按静态画面时长触发。

## 手机发送端与验收

- 基线 `CarLifeHuClient.isKeyFrame` 按首个四字节起始码后的 SPS 或 IDR 分类，`CarLifeHijack` 回放另查 SPS。该组合可能误收纯参数，漏掉 AUD、SEI 或三字节起始码后的 IDR。原缓存来源仅参与后续是否保留编码器的判定。现将参数限定在同一 HU，接屏再核对来源。起点须有可用 SPS、PPS 和实际 IDR，独立参数可供后续同源 IDR 使用。换源清发送端旧配置，再启动新视频读线程。普通 P 帧不分配解析列表。这里只校验 NAL 类别和基本长度，不做完整 H.264 语法或像素验证。
- `SessionController` 已将 forceKeyFrame 交给 `VideoSender.requestKeyFrame`，直通时由当前 CarLife 源异步处理。保留请求合并、首帧观察、非空保活和 P0 的屏幕写失败处理。无主动定时重建。[11 月 9 日](vehicle-tests/2026-11-09-q4-151539/analysis.md)两次源晚到后约 2.2 秒收到 screen native，未见 forceKeyFrame，无法追认是解码器 FATAL 或固定冻结超时。
- 本地测试覆盖混合起始码、独立及重复参数、截断、换源和引用链恢复。停车时分别确认 CarLife 先起时缓存首屏及其连续更新，CarPlay 先起时提示切至真实源，另核对换源、长静止后操作和倒车归还。以车屏画面及触控为准。本轮无实车结果。

复核沿用[接收库和 DIO 的哈希及工具](q4-p3873-rtsp-lifecycle.md)。`llvm-readelf -r` 中 DIO 的 `0x3fdd68 / 0x3fded0 / 0x3fda20` 分别指向 `0x1e90f0 / 0x1712c0 / 0x201790`。用 `javap -c -p` 查看 `de.eso.mw.smartphoneintegration.bl` 下的 `dsi.carplay`、`resource.carplay.screen.model`、`resource.screen.model` 和 `rudi`。JAR 的 SHA-256 为 `fc7a58d6beee3b6e74c3fa3aff0dd07b51991ae9408671421799c2841216b089`。
