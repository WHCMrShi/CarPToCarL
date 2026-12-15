# P3873 主音频归属、语音和静音

2026-12-15，应用对照基线 `fe0ff38`。连接时车机若已在播报或识别语音，手机应在首份 `modesChanged` 里保留该状态。是否让出主音频，仍看车机对主音频的明确请求。此次只补齐启动语音状态，保留无线 PCM、正常连接和倒车借屏。

## 各类声音怎样共存

[Apple WWDC16 第 723 场](https://developer.apple.com/videos/play/wwdc2016/723/)分别介绍了资源管理和应用状态。手机是控制器，车机以 `changeModes` 提出请求，控制器用 `modesChanged` 发布归属。受管资源有主屏、主音频两项。一次借用的期限、下一次允许谁来借，以及当前电话或语音活动，分别影响处理结果。公开示例和本批二进制都不足以给出所有声音之间的固定排序。

| 场景 | Apple 公开示例与 P3873 适配边界 |
| --- | --- |
| 音乐与原车音源 | 选择收音机可永久取得主音频。临时借用结束回到届时的永久持有者。应用按资源分别保存永久持有者与借用 ID，屏幕归还不改变音源。暂停音乐时 CarLife 混合输出仍可能含提示音，沿用[已确认的混合 PCM 策略](q4-carplay-interaction-model.md)，不清队列或代替用户跨音源抢占。 |
| 电话 | 通话使用主音频时中断媒体。Apple 的另一部蓝牙电话已在通话的例子中，后到来电不能打断它。本应用优先报告车机明确声明的原生电话，释放后恢复仍活动的手机电话状态。仅有电话状态或仪表消息不能确定实际通话路由。 |
| 语音 | 原生语音可临时借用主屏与主音频，Apple 示例允许用户主动发起的交互打断语音。语音结束和资源归还是不同事件。即使永久持有者本来就是车机，也可能有临时借用。 |
| 导航 | 辅路可与主路混合，无需再借主音频。Apple 在通话中的例子用短提示代替完整语句。应用未据此截断已混合的数据，也不据此新增原生导航接管或假设车机会自动把语句变成短音。独立 101 的压低和恢复见[导航混音](q4-p3873-navigation-mixer.md)。 |
| 静音 | P3873 的用户静音可借用主音频。它与通信模块的通话静音命令、通话活动期间的车内音频连接、导航期间压低音量及发送静音样本分别处理。具体哪个实体按键会触发哪条路径仍需实车验证。 |

## 车机界面如何选择请求

按同版 `product-all.jar`（SHA-256 `fc7a58d6beee3b6e74c3fa3aff0dd07b51991ae9408671421799c2841216b089`）用 JDK 17 `javap -c -p` 复核。以下类位于 `de.eso.mw.smartphoneintegration.bl` 下的 `resource.carplay` 和 `dsi.carplay`。数字偏移是方法内字节码位置。

| 条件 | 车机请求及优先关系 |
| --- | --- |
| 启动，尚无临时借用 | `audio.model.StartService.newStartService` 的 0–191 按首次体验、匹配的在途通话、上次 CarPlay 音源、同设备蓝牙媒体衔接判断是否请求 CarPlay，否则选择原生。两者均构造取得请求，CarPlay 的传输优先级为可选，原生为用户主动。 |
| 启动，有多个借用 | 同方法 194–291 取排序后的第一项，保留 `CARPLAY_REQUESTED` 或 `NATIVE_PENDING`。`model.Borrow.createComparator` 使用整数升序，`CarplayParamsResourceRequest.priority` 的 51–117 按归还约束给借用排序。`CarplayAudioRequest` 静态初始化 60–306 给所有这些借用设置用户主动优先级。电话 `phoneCall` 和待机 `standby` 约束为禁止，排序值 1。语音 `nativeVR`、用户静音 `audioOff`、交通播报 `trafficAnnouncement` 为仅用户主动，排序值 2。同组未见进一步按业务排序。倒车 `backupCamera` 在 `Borrow` 中只映射屏幕。 |
| 运行期间发生冲突 | `audio.model.Active.transition` 的 52–180 依次检查设备音频归属、音频类型、原生持有者、借用集合是否变化。常规借用变化按集合差异处理，`Borrow.mergeBorrowAndUnBorrows` 将新增借用排在归还前。`CarplayResourceManagerImpl.buildFirstRequest` 取屏幕和音频各自的头项，连同应用状态发出，其余请求可另发。这里的顺序只解释车机发出哪些请求，不能据此让手机删除仍有效的低优先级借用。 |
| 借用期间选原生音源 | `Active.onNativeOwnerChange` 的 31–54 可把永久接管延后。`onBorrowChange` 的 61–102 若处于 `NATIVE_PENDING` 且新集合为空，直接请求 `NATIVE`，此分支未逐项发归还。手机如果只看见取得请求，原借用记录可能留到后续切源。尚无对应的连续车测证据，不能根据任意一次取得请求清除全部借用。 |
| 主音频与提示、静音 | `Active.isMediaRequired` 在车内音源为 CarPlay 且归属当前是 CarPlay 或车机临时借用时保留媒体需求。`mediaRequirement` 仅对活动媒体请求淡入，其他需保留的情形请求保持启动。`CarplayAudioConnectionsRequirementsTrackerImpl.combineState` 另合并默认、压低和通话激活对应的 `MUTE_CALL` 连接。`resource.audio.service.UserMuteServiceImpl` 跟踪 `CL_FCT_AMP_MUTE_USER`，经 `CarplayNativeResourceStateTracker` 和 `Borrow.from` 进入用户静音借用。`CarplayMainAudioManagerImpl.abortBorrowsIfSuspended` 在 `unpauseAction` 时可释放用户静音或终止交通播报，未在此处终止电话或语音。 |

**语音与电话共存。** `NativePhone.from` 取 `activeButNotECall`。`PhoneAppState.forStartService` 独立声明电话。`SpeechAppState.forStartService` 和活动态共用 `required`，先检查原生电话，再检查原生语音。电话活动时请求 `NOT_NATIVE_SPEAKING`，其布尔值为假，语音模式仍为 `SPEAKING`。仅有原生语音时为 `NATIVE_RECOGNIZING`，两者皆无时为 `NOT_NATIVE`。`CarplayApplicationRequest.toDsi` 分别写应用编号、布尔状态和模式。DSI 语音应用编号是 3，三种情形的模式值依次为 2、3、1。经下述转换后，手机依次收到 `speechMode=1、2、-1`。

因此，仅凭 `speechMode=1` 无法证明本地语音助手正在工作。HMI 的 `SpeechState.of` 可表达无持有者播报或车机播报等组合。Apple 公开资料未给出该车机特殊组合的逐字段回传规则。应用保留已有动态策略，播报和识别均报告车机，未据电话状态改写语音归属，也不据此发起音频借用。

## DIO 与接收库分支

以下均为 P3873 各 ELF 的虚拟地址。用[会话复核方法](q4-p3873-rtsp-lifecycle.md)检查相邻基本块与只读表。`libesoiap2.so` 与 `iap.bin` 的 SHA-256 均为 `e0e5696a789b9d3ef0c0ea0dfa496a7a9e9025fc86bfdca3046bdb0ce6c41f8c`。Android Auto 功能开关与设备能力不提供这条 CarPlay 路径的焦点规则。

1. **启动与动态请求。** `dio_manager` 中 `CDSICarplayImpl::startService` 在 `0x21d960–0x21d96c` 调 `fillMode` 写入管理器 `+0x4e0`，`sessionCopyProperty` 在 `0x1e16b4–0x1e16e0` 匹配 `modes` 并用这块数据调用 `AirPlayCreateModesDictionary`。动态 `requestModeChange` 在 `0x21f904–0x21f90c` 同样填表，位置是 `+0x470`。`hmiRequestOrReleaseResources` 检查会话有效后在 `0x1e7b54–0x1e7b58` 投递该请求。`libairplay.so` 的 `AirPlayReceiverSessionChangeModes` 在 `0x564b8` 使用同一字典生成器，`0x564e8` 发送命令。启动信息与后续变更有相同字段，但启动快照不构成一系列待重放的借用事件。
2. **语音字段。** DIO `fillApplicationRequest` 在 `0x219bf8` 识别 DSI 应用 3，`0x219c90–0x219ca0` 只读请求 `+8` 的语音值，未传递 `+4` 的布尔状态，范围外写零。有效输入 1、2、3 在 `0x219d00–0x219d08` 读取表 `0x34d468`，写入 `+0x60` 的值依次为 `-1/1/2`，对应无语音、播报、识别。`libairplay.so` 在 `0x60024–0x60028` 只为非零值进入语音分支，`0x6027c–0x60290` 写整数 `appStateID=1` 和 `speechMode`。电话与导航在 `+0x64/+0x68`，使用单独的布尔状态。
3. **优先级和约束。** DIO `convertResourceRequest` 用 `0x34d5d0` 表映射 1–4 为取得、放弃、借用、归还。取得和借用的优先级转换在 `0x21c3e8–0x21c40c`、`0x21c548–0x21c56c`。结合 `CAirPlayTypeInfo::toString`（`0x234ca0`），100 表示可选，500 表示用户主动发起。约束表 `0x34d5e0` 中的 100、500、1000 分别表示随时、仅用户主动、禁止。`libairplay.so` 主音频分支 `0x60128–0x6018c` 写资源 2，取得时可写 `borrowConstraint`，借用时可写 `unborrowConstraint`，借用和归还在 `0x60518–0x60548` 可写非空 `borrowID`。这些数值编码请求条件，未给出按业务类型裁决的完整规则。应用只跟踪已支持的取还和借用关系，未实现完整 iOS 约束引擎。
4. **归属与实际路由。** `libairplay.so` 解析返回状态时，`0x56938–0x5696c` 取语音的 `entity` 和 `speechMode`，`0x56ac8–0x56b00` 单独取主音频的 `entity` 和可选 `permanentEntity`。DIO `0x1e9140` 回调投递当前模式，`0x1dd200–0x1dd254` 写入 `+0x550` 并交给 `updateMode`。另一条 `onEvent_updateMainAudioType` 路径在 `0x1dcc04–0x1dcd84` 将媒体、提醒、电话、语音分别映射到 DSI 类型 2、1、3、4，类型名见 `0x224f10`。DSI 状态为 3 时在 `0x21a574–0x21a594` 发出更新，其他状态可直接应答。`responseUpdateMainAudioType` 在 `0x2194c0` 进入 `setAudioAvailableAckEvent`，仅正值触发本地事件（`0x1e1a00–0x1e1a38`）。该事件不能凭手机收到 RTSP 200 判定，也不等同于扬声器出声。
5. **通话静音。** DIO `requestMuteStatusUpdate(bool)` 在 `0x21944c` 交给 iAP2 服务，`0x25bafc` 转入通信模块，`0x263f0c` 调消息生成器。`libesoiap2.so` 的 `muteStatusUpdate` 在 `0x548f8` 使用 `0x4160`。应用 `Iap2MessageIds.isIgnoredControlMessage` 已覆盖该编号，维持链路确认与应用层忽略，不增加系统静音、麦克风控制或 PCM 门控。

## 应用修正与验证

[ResourceModes](../app/src/main/java/io/github/shaonialife/carptocar/airplay/ResourceModes.kt) 原先只从启动信息读取电话和导航。本次让初始化和后续请求共用语音解析。新会话缺省无语音，有效播报或识别归车机，明确的 `-1` 释放。无效或重复值不增加状态版本。沿用首份声明和后续请求的应答路径，无新增请求、定时器或音频采样。[单测](../app/src/test/java/io/github/shaonialife/carptocar/airplay/ResourceModesTest.kt)覆盖首份快照、无效值、重复借还、嵌套借用、屏音同名借用，以及借用期间永久持有者发生变化。

[11 月 27 日 CarLife 先启动样本](vehicle-tests/2026-11-27-q4-113722/audio.md)中，车机永久取得音频后，手机仍发送非零 PCM，用户反馈无声。该样本没有证明语音状态导致无声。尚缺两种顺序下启动时语音已活跃的车测。停车对照时分别让 CarLife 源先起和 CarPlay 先连接，核对首份语音、电话状态及实际主音频归属，再观察语音结束、电话借还、音乐与导航实听、倒车借屏是否相互独立。记录静音操作作用于通话还是媒体，勿仅据日志推断音量。
