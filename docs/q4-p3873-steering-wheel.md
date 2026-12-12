# Q4 P3873 方向盘按键与 CarPlay 回传

2026-12-13，核对 `MHI3_AS_AUASUV_P3873.3.3873` 目录 11。初次审查的应用为 `4fa7d0a37249`，修复后的应用为 `33650a2af85d`。两次均未新增车测。

## 已接入的按键与验证范围

- P3873 的 `dio_manager` 在 `0x188e40/0x188e70` 查动作表 `0x333ff8–0x334038`。`libesoiap2.so` 在 `0x54f08/0x55648` 编码单字节动作，在 `0x54f8c/0x556cc` 编码带 NUL 的通话标识。Wi-Fi iAP2 按 `0x4155` 上报的 UUID 匹配当前通话。`0x415B` 动作 0、1 对来电执行接听，方向盘路径用 1。`0x415C` 动作 0 在响铃时拒接，其他已跟踪状态下挂断。未实现多路交换或全部挂断。
- [AndroidPhoneSource](../app/src/main/java/io/github/shaonialife/carptocar/iap2/AndroidPhoneSource.kt) 优先使用系统标准通知提供的[接听](https://developer.android.com/reference/android/app/Notification#EXTRA_ANSWER_INTENT)、[拒接](https://developer.android.com/reference/android/app/Notification#EXTRA_DECLINE_INTENT)和[挂断](https://developer.android.com/reference/android/app/Notification#EXTRA_HANG_UP_INTENT)动作。仅在没有对应动作且判断为单路蜂窝电话时使用已授权的 Telecom 接口。多路时 [endCall](https://developer.android.com/reference/android/telecom/TelecomManager#endCall()) 会优先结束前台通话，检测到等待来电或通知冲突时不调用。没有标准通话通知且中途连接时，单凭 [OFFHOOK](https://developer.android.com/reference/android/telephony/TelephonyManager#CALL_STATE_OFFHOOK) 无法确定通话阶段，可能没有可选通话。
- 复用原有电话与通知回调，仅在收到电话键时查找目标。通话状态仍由手机回调更新。未新增定时器、轮询或音视频处理。`B9` 识别为随机播放，不发送停止或暂停，也不模拟随机切换。真正的停止为 `B7`。

本机完整构建通过 1,123 项单测，Lint 0 错误、101 条警告。回环覆盖接听、拒接、挂断、过期标识和停止订阅。另有等待来电、重连冲突、第三方通话和 Q4 描述符下标 7 的回归测试。未进行实车通话、多品牌手机或性能实测。

已覆盖安装至 PGU110，首次安装时间未变。本机与手机 APK 的 SHA-256 均为 `8d55b8839913c63d277fbba84f7370b347b41e8939babf15ba016fff88e9037d`。安装包标记 `33650a2af85d-dirty` 的后缀来自工作区原有两处文档，应用源码与提交一致。电话状态权限和通知使用权保留。系统拒绝 ADB 直接执行 `pm grant`，随后通过 ADB 回读确认，`READ_PHONE_STATE` 和 `ANSWER_PHONE_CALLS` 均为 `granted=true`，后者 AppOps 为 `Default mode: allow`。

## 修复前的审查结论

**值得优先处理的是电话键。** 接听与挂断有专门的 iAP2 控制路径，项目会在解析前丢弃。另有一处确定的媒体映射错误，随机播放被当作停止，尚未证实方向盘能直接触发它。

| 操作 | 这版车机的路径 | 项目响应和判断 |
| --- | --- | --- |
| 上一首、下一首 | 主音源路由到 CarPlay 时发 `hidSendReport`，按下索引 6、5，松开 0 | 映射正确。只见方向盘发 SKIP 按下与松开，未见长按改发 SEEK。保留现状 |
| 语音短按、长按 | 本车短按走原厂语音，长按通过 `requestSiri` 转给手机 | 预热不启动，按下触发小布，松手由小布自行结束。已有用户验证，保留现状 |
| 电话键 | 符合仪表及通话条件时，松手按当前通话发 `0x415B` 或 `0x415C` | 两条均被过滤，当前实现只上报通话状态。无通话时车机可自行显示电话弹窗 |
| 音量滚轮、静音 | 本地调音量或静音。静音还可能借用主音频资源 | 已有借用和归还应答。没有证据要求再注入 Android 音量或播放暂停键 |
| 仪表翻页、方向键、滚轮选择、星号键 | 未在本车实测 HID 设备中找到独立按键通道。可编程键由车机配置决定 | 不假设它们都应传给手机。若配置为切歌，可复用原有切歌路径 |

## 修复前电话键为何无法接听或挂断

[Apple WWDC19](https://developer.apple.com/videos/play/wwdc2019/252/)说明车机可经 iAP2 Call Controls 控制通话。P3873 的两类电话接口需要分开看。

- **电话 HID 未启用。** `dio_manager.json` 的 `hookSwitch`、`flash`、`drop` 全为 false。`dio_manager` 的 `0x1e0b0c–0x1e0b24` 在三项之和为零时跳过创建电话 HID。虽然通用按钮表有 13、14、20，不能据此给本车媒体描述符添加电话键。
- **iAP2 已声明。** 同一配置的 `communications.messagesSentByAccessory` 明列 `0x415B/0x415C`。对照 [11 月 9 日 Wi-Fi 清单](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L498)，11 月 5 日和 9 日合计五次包含二者。现存日志未找到明确的按键业务收包，尚未确认这辆车的运行时编码及触发结果。

固件的实际处理链如下，Java 数字为方法内字节码偏移。

1. `SmartphoneIntegrationApplication` 的 438–566 为电话硬键服务注册两个条件，CarPlay 为活动设备，且 `LvdsInstrumentClusterCondition` 读取的 `kombiDerivate` 为 FPK。`PhoneHardKeyListenerImpl.filterMapPhoneKeyEvents` 的 6–86 只处理松开，PHONE、PHONE_HANG_UP、PHONE_OFF_HOOK 分别进入切换、结束、接听。
2. `PhoneHardKeySelectedCallProviderImpl.order` 优先选择来电振铃，其后为活动、接通中、呼出振铃和保持。`PhoneHardKeyBehavior.transition` 要求有选中的通话和非空 ID。`onToggleAction` 的 53–105 对尚未接听的来电执行接听，对去电振铃或进行中的通话执行结束。无通话时，`fpk-fpk` 脚本偏移 140016、24433 的 `MFW_PHONE_HOOK` 路径在 CarPlay 下请求电话弹窗。
3. `toCallAction` 的 36、40 选择 `END_AND_ACCEPT` 和 `END_OR_DECLINE`，经 `PhoneHardKeyHandlerImpl.doValidRequest`、`DevicePhoneAdapterImpl` 及 `CarplayDsiAbstractionLayerImpl` 携带通话 UUID 交给 DSI。`dio_manager` 的 `0x21eaa8/0x21ed28` 进入接听、结束任务，`0x263c68/0x263d68` 调用消息编码器。`libesoiap2.so` 的 `0x54edc/0x5561c` 写消息号，参数 0 为动作，参数 1 为通话标识。

手机端 [Iap2MessageIds.isIgnoredControlMessage](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Iap2MessageIds.kt) 对 `0x415A–0x4161` 返回 true。[VirtualIap2Link](../app/src/main/java/io/github/shaonialife/carptocar/airplay/VirtualIap2Link.kt) 把该过滤器交给 CSM 解析器，[现有测试](../app/src/test/java/io/github/shaonialife/carptocar/airplay/VirtualIap2LinkTest.kt)还要求接听和挂断静默无响应。`Iap2CapabilityReport` 也会从清单日志里隐藏它们。仅凭新日志缺少消息号无法判断车机没发。

**建议只针对上述两条做后续适配。** 先核对收到的动作和对应 `0x4155` 通话 UUID。现有 [Q4LiveCalls](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Q4LiveCalls.kt) 同时跟踪默认蜂窝订阅和其他应用的来电通知，不能把所有通话都当成同一通蜂窝电话。[Android TelecomManager](https://developer.android.com/reference/android/telecom/TelecomManager#acceptRingingCall()) 的旧接听和[挂断接口](https://developer.android.com/reference/android/telecom/TelecomManager#endCall())从 API 29 起弃用，现有 `READ_PHONE_STATE` 也不授予这些操作。控制、通话音频和麦克风上行需要分别验证。

另需区分通话状态与控制能力。[CommunicationsUpdate](../app/src/main/java/io/github/shaonialife/carptocar/iap2/CommunicationsUpdate.kt) 对请求到的 `0x4158` 字段 12–17 均报 false，涉及发起、结束并接听、保持并接听、交换、合并和保持。没有证据表明单独把这些位改成 true 就能让方向盘接听生效。若做实车核验，最有用的是在 CSM 过滤前记录消息类型、动作及能否匹配当前通话，不记录完整 UUID 或电话号码。

## 切歌、快进与随机播放

[Apple WWDC16](https://developer.apple.com/videos/play/wwdc2016/722/)列举了车机媒体控制。具体到本车，`EntertainmentKeyService.startConsumingHardKeys` 接收 NEXT/PREV。`MultiplexerHardKeyRouter.keyConsumerForSource` 依据 MAIN 的活动来源选择手机互联或普通媒体。待机、受限待机及 `CL_ANN_AMP_TTS_ONLINE` 活动等条件会改变这一路由，不能推广到所有导航播报。

`HardKeyConstants` 的 6、12 只列出 PRESSED 和 RELEASED。`HardkeySkipListenerImpl` 在 77–90 应用过滤，`CarplaySeekSkipHandlerImpl.skipButton` 的 8–30 固定选择 SKIP_FORWARD/BACKWARD。物理长按仍沿用这对按下、松开，手机端不应自设计时器猜测 SEEK。

`dio_manager` 的 `postButtonEvent` 在 `0x219144` 转给 `sendButtonHIDReport`。名称跳表 `0x34d318`、分发跳表 `0x33fc10` 和播放映射表 `0x340558` 可相互核对。播放分支在 `0x1e2424–0x1e243c` 将 DSI 状态 0 转为按下，1 转为松开。`libairplay.so` 的 `HIDRemotePlaybackFillReport`（`0xfd6c0`，跳表 `0x138f28`）按启用项输出单字节下标，松开输出 0。经 `dio_manager` 的 `0x1e258c`、`0x253700`、`0x201b78` 送入 AirPlay 事件通道。

| DSI 按钮 | 实车报告下标 | Consumer Usage | 检查结果 |
| --- | --- | --- | --- |
| 19 / 18 | 1 / 2 | `B0 / B1` | 播放、暂停映射正确。项目还向 CarLife 发媒体控制，未证实重复动作 |
| 11 / 12 | 3 / 4 | `B3 / B4` | 快进、快退方向正确，未传递持续时间和松开语义 |
| 9 / 10 | 5 / 6 | `B5 / B6` | 下一首、上一首映射正确 |
| 21 | 7 | `B9` | 随机播放被错映射成停止。CarLife 活跃时会进入暂停路径 |
| 22 | 8 | `BC` | 正确识别为循环，当前只记录并忽略 |

12 月 11 日两份历史日志按时间和正文去重后，9 组 `/info` 只见 46 B 的 Consumer Array 和 62 B 的触摸描述符，与[早期记录](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L451)的长度一致。三个 `B5 → Android 87` 事件分别在 17:05:38、18:07:10、18:11:28，随后 164、115、117 ms 收到 CarLife 曲目信息，歌名均变化。此间隔从应用事件日志算起，无法区分方向盘和面板，也不能当作按键到出声的延迟。未找到同等的上一首、快进、随机或循环样本。

- **应修正错误映射。** [USB-IF HID Usage Tables 1.5 第 128 页](https://usb.org/sites/default/files/hut1_5.pdf#page=128)明确 `B7` 为停止、`B9` 为随机、`BC` 为循环。[ConsumerKeys](../app/src/main/java/io/github/shaonialife/carptocar/input/ConsumerKeys.kt) 的 `keyCodeFor`、`nameOf` 和 [ConsumerKeysTest.usageMapsToAndroidMediaKeys](../app/src/test/java/io/github/shaonialife/carptocar/input/ConsumerKeysTest.kt) 都把 `B9` 当成停止。应取消这个动作并同步修订测试，保留真实描述符的顺序。本车没有声明 `B7`。未确认方向盘能发随机或循环，不建议据此增加按键模拟。
- **快进存在独立的界面入口。** 固件首页 `MultiMediaDashboardNpsService.handleAsiAction`（脚本起点 589750400，偏移 9411）长按下一首会分别传递 SEEK_FORWARD 的按下、松开。`main.fc36…js` 偏移 3459676 对普通按钮自动补松开，对 SEEK 两项单独保留状态。[SessionController](../app/src/main/java/io/github/shaonialife/carptocar/SessionController.kt) 只在按下时调用 [MediaSessionsState.dispatchTransport](../app/src/main/java/io/github/shaonialife/carptocar/media/MediaListenerService.kt) 的 `fastForward()/rewind()`，系统键回退则立即发送按下和松开。真实松开只处理语音。[Android 接口](https://developer.android.com/reference/android/media/session/MediaController.TransportControls#fastForward())表示开始快进。播放器可能只跳一步，也可能持续快进，未证实本机应用的表现。不要统一在松手时补播放。
- **界面能力与方向盘分开。** `RudiPlayerImpl` 的 104–128 可经 `DevicePlayerAdapter` 把播放器动作送给 DSI。普通媒体页有随机、循环切换，`SpiActivationProxyImpl` 在直接激活 SMARTPHONEINTEGRATION 时跳过附加普通媒体播放器 URI。无线连接不能仅凭 DSI 枚举推断一定显示这些控件。通用的按钮 15（PLAY_PAUSE）在 `0x33fc10` 跳到直接返回，实际分开的 PLAY 和 PAUSE 更有意义。

另外，[Iap2NowPlaying](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Iap2NowPlaying.kt) 的随机和循环模式默认均为 0，目前未从播放器读取实际值。若将来需要完整支持这两个功能，还要同步实际状态。纠正 `B9` 误停不依赖这项扩展。

## 语音、音量和其他按键

- **语音。** `SdsIsCodedPttHandling.handlePttActivation` 的 45、57 将短按优先分给原厂语音，长按优先分给手机互联。`PttCarplaySpeechHandlerImpl` 可单独预热或取消预热。`dio_manager` 的 `0x21ae14` 查表 `0x34d740`，PREWARM、START、STOP 映射为 1、2、3，`0x201f60` 调用 `AirPlayReceiverSessionRequestSiriAction`。项目在 2 经 9340 发 `VR_START`，3 清按键状态。[旧车测及用户反馈](q4-carplay-interaction-model.md#L782)证实松手发 `VR_STOP` 会打断小布，[后续记录](vehicle-tests/2026-11-20-q4-oboe-best/events.redacted.log#L5)和[用户确认](q4-carplay-interaction-model.md#L794)支持现状。
- **音量。** `KeyPanelServiceImpl` 将奥迪右滚轮转为 VOLUME TURNED，经 `KeyPanelAdapter`、`ActiveVolumeControllerImpl` 到 `SoundSouthAdapter.increaseVolume`。按下静音走 `AudioManagementImpl.requestMute`。`CL_FCT_AMP_MUTE_USER` 可进入 `Borrow.from` 的 MUTE，`CarplayAudioRequest` 的 225–251 对 `BorrowId.AUDIO_MUTE`（`audioOff`）借用或归还。[ResourceModes](../app/src/main/java/io/github/shaonialife/carptocar/airplay/ResourceModes.kt) 按资源和借用 ID 更新归属并应答，没有直接暂停播放器。未见本车 `audioOff` 样本，暂不改变播放策略。
- **其他键。** 旋钮设备创建取决于 `dio_manager` 的 `0x1e0c94` 运行时接口位，本车日志没有该设备。星号键可选功能来自车机 `jokerkey1.functionList`，配置为切歌时 `EntertainmentKeyService` 可合成 NEXT/PREV，未核实本车的可选列表。未找到 VIEW、菜单、翻页或导航重播直接向手机发送独立指令的依据。

## 复核位置

本轮将 `opt_ivi_C5.img.swup` 中的 `product-all.jar`、`libesoiap2.so`、`libairplay.so`、`dio_manager`、`dio_manager.json` 与分析副本逐字节比对，一致。起点依次是 833278080、973660288、1134289024、1141272704、1150152832。另直接读取 `fpk-fpk`（589799552）与 `main.fc36…js`（590151808）。镜像和脚本偏移为十进制字节，ELF 为十六进制虚拟地址。历史车测只用于印证实际声明与事件，未提交原始日志、身份信息或完整报文。
