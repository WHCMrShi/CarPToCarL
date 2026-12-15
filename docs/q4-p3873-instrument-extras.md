# Q4 P3873 仪表的手机电量、通知、语音和连接提示

2026-12-15，静态核对 `MHI3_AS_AUASUV_P3873.3.3873` 目录 11 和重构分支 `6e21be0`。延续[仪表联动范围](q4-p3873-instrument-scope.md)，这次沿每个候选入口检查谁提供值、谁决定显示，以及仪表页面是否读取它。本文的仪表脚本指 FPK 数字仪表界面，ASI 指车机的手机互联功能。没有新实车结果。

**无线 CarPlay 目前没有可直接新增的这几类仪表内容。** 最接近的是手机低电量提醒，但它依赖原生蓝牙电话数据。仪表能显示活动设备的名字，以及特定操作触发的固定提示。保留现有[电话和信号](q4-p3873-instrument-phone.md)、[播放信息](q4-p3873-instrument-media.md)和导航联动。无需为这些候选项增加手机监听、权限、定时器或发送流量。

## Apple 公开资料能确认什么

- [WWDC19《Advances in CarPlay Systems》](https://developer.apple.com/videos/play/wwdc2019/252/)的第二屏部分区分了车机选择内容的仪表视频流，以及由车机原生界面绘制的 Route Guidance、Now Playing 和 Communications 元数据。主屏画面里的状态图标不能证明车机另有对应仪表入口。P3873 的单屏声明见[原生转向与第二块屏幕](q4-p3873-instrument-scope.md#原生转向与第二块屏幕)。
- [WWDC16《Developing CarPlay Systems, Part 2》](https://developer.apple.com/videos/play/wwdc2016/723/)用 Speech 协调车机语音和手机语音的归属。语音交互还涉及麦克风、屏幕和音频资源。公开说明没有把 Speech 定义成供手机发送仪表图标或文字的接口。
- [Apple 的 CarPlay 通知类别](https://developer.apple.com/documentation/usernotifications/unnotificationcategoryoptions/allowincarplay)要求应用获得 CarPlay 批准，并为相应通知类别启用显示。[ANCS](https://developer.apple.com/library/archive/documentation/CoreBluetooth/Reference/AppleNotificationCenterServiceSpecification/Introduction/Introduction.html)则由 iOS 通过低功耗蓝牙向配件提供通知。两者都不能证明本车无线 CarPlay 的 iAP2 通道支持任意消息上仪表。

以下消息号、字段映射和显示条件来自 P3873 及本项目已有记录，未以完整 MFi 规范核验。ELF 用虚拟地址，Java 用方法内字节码偏移，脚本按未格式化文件从零计字符偏移。

## 手机电量从哪里来

1. **无线会话没有订阅。** [11 月 9 日无线隧道记录](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L2070)第 2070、2079 行的车机收发清单均无 `0xAE00–0xAE03`。`dio_manager.json` 标明电源消息限有线。`dio_manager` 的 `CIAP2PowerWired` 在 `0x26a0cc` 进入 `startPowerUpdates`，但收到 `PowerUpdate` 的 `0x277420–0x27744c` 只检查日志级别并返回或打印，未转交电量。不能从有线订阅推出仪表显示。
2. **车机另有电量数据。** `product-all.jar` 的 `MobileEquipmentHandler.batteryChargeLevel` 订阅原生电话 `updateBatteryChargeLevel`。`ConnectivityDeviceProviderService.toBluetoothConnectivityDevice` 在 33–61 检查有无 `PhoneDevice`，存在才取它的电量，经 `BatteryChargeLevelConversion` 把六档映成 0、10、30、50、70、90。纯手机互联的 `toSmartphoneConnectivityDevice` 在 0–32 仅构造 ID、名称和 ASI 引用。蓝牙设备可以与 ASI 设备合并，所以同名设备出现低电量提醒仍需区分来源。
3. **已找到车机通知消费者。** `main.fc36…js` 的 `ConnectivityService` 在约 414761 检查 `chargeLevel` 有值且小于 20。约 417586–418667，开启手机提醒才按设备去重请求 `PHONE_BATTERY_WARNING_`，电量恢复、设备离线或关闭提醒后移除。约 1888387 的 `requestNotification` 还检查用户设置和状态栏状态。此处可确认车机通知请求，不能保证弹窗出现。在已核查的 `asi-fpk`、`phone-fpk`、`fpk-fpk` 中未找到对该通知或 `chargeLevel` 的绑定。

## 短信、未接和语音信箱

| 候选 | 跟到的消费者和限制 |
| --- | --- |
| iAP2 设备通知 | `dio_manager.json` 的 `deviceNotifications` 列出 `0x4E09–0x4E0E`。对应 `CIAP2Notifications` 回调是设备信息、语言、时间、设备标识、无线 CarPlay 和传输标识，入口依次为 `0x275600`、`0x2757a0`、`0x274fb0`、`0x275940`、`0x2751c0`、`0x275ae0`。这组接口里没有应用通知正文。 |
| 原生短信 | `BluetoothSettingsResourceRudiService` 读取车机蓝牙 MAP 短信开关。`MessagesResourceRudiService` 的消息列表来自账户和原生消息服务。`native_bl` 的电话 BAP `SMSState` 在 `0x9a4ddc` 检查功能号 `0x37`，在 `0x9a4e30–0x9a4e98` 检查缓存并按需发送。状态打印函数 `0x1a533c0` 对应 SIM 就绪、存储状态和新短信数，计数取自对象偏移 `+0x0c`。此状态没有正文，未找到从 CarPlay 给它填值的桥接。 |
| 未接电话 | `TransformerPhoneToUnified.device` 在 101–112 转交原生电话未接列表。对照 `TransformAsiToUnified.device` 在 34–37 明确写入空列表。另行发送通话历史也会遇到[列表监听器直接返回](q4-p3873-instrument-phone.md#车机确实订阅列表在界面层停止传递)。 |
| 语音信箱 | `StartCommunicationsUpdates` 配置启用 `NewVoicemailCount`。但 `TransformDsiCarplayToBl.telephonyState` 在 0–43 仅保留飞行模式、运营商、注册状态和信号，`BlTelephonyState` 也只定义这四项。未发现语音信箱数进入统一电话页。[CommunicationsUpdate](../app/src/main/java/io/github/shaonialife/carptocar/iap2/CommunicationsUpdate.kt) 继续省略无法确认的计数。 |

## 语音归属、唤屏与仪表状态

**手机互联语音的实际判据。** `CarplayDeviceSpeechUpdater.updateSpeechResourceWhenSpeechRecognitionAudioIsActive` 从主音频管理器取 `AudioBehavior.active()`，比较 `CarplayAudioProfile.SPEECH`，再调用 `SpeechResource.updateDeviceSpeechActive`。停止时清除。沿这条路径，主音频实际使用的类别很重要。没有证据支持仅改一条 `modesChanged` 就能显示“正在听”。

**状态如何到界面。** `RudiApplicationStatesImpl.createBuilder` 在 24–27 设置 `speechMode=NONE`，`observeSpeechAppState` 的回调只更新 `owner`。`main.fc36…js` 约 3050257 以 Speech 的归属是 Device 判断 `asiSpeechDialogActive$`，约 2139563 将它用于判定显示按键是否禁用。另一条 `CarplaySiriDisplayActivatorImpl` 在语音激活且显示关闭时调用 `updateDisplayState(true)`。`DisplayStateFacadeImpl` 查询的是 `Display1`，写 `SWITCHINGON`。两处均未给仪表写语音提示。

**仪表接收的是另一组状态。** `native_bl` 虽包含 `externalSDSactiveDF41` 枚举名，但 `SDS_State::onEventRsiSpeech_dialogs` 在 `0xb7bdc4–0xb7bef0` 按车机对话对象选择 7、6、4 或 3，经 `0xb7bdfc` 发布内部事件 `0xb4d`。没有找到 ASI 的识别和播报状态对应到该仪表分支的证据。保留[车机语音归属响应](q4-p3873-audio-arbitration.md)和[方向盘语音操作](q4-p3873-steering-wheel.md)。不能用按键按住时长推算小布是否仍在识别，也不为试图显示图标切换主音频类别。

## 仪表可以显示哪些原生提示

- **电话键弹窗。** `main.fc36…js` 约 4062891 以活动设备技术为 CarPlay 判定激活。`fpk-fpk…js` 约 24467 的电话键处理在 CarPlay 活跃且没有 ASI 通话时尝试弹出电话页。约 27181 还会拦截已经位于电话页、有来电或焦点通话、弹窗已打开的情形。约 73589 优先选择 CarPlay 状态，约 77112 绑定 `FpkCarPlayActive`，提示该功能不可用。`phone-fpk…js` 约 26570、31333 在未连接页另有 `CarPlayActiveHint`。都是车机本地化文案。
- **设备名和未连接。** `asi-fpk…js` 约 25832–26524 在播放页把 `currentActiveDevice$.name` 绑定到标题，曲目另读 `currentTrackInfo$`。`TransformBlToRudi.device` 在 8–11 复制设备名。约 28270 的 `SpiNoMedium` 是固定未连接提示。未确认车机在已配对时选用哪一路名称。不用改名或伪造曲目、通话来承载电量和通知。

## 实车待确认

停车时分别按 CarLife 先启动、CarPlay 先连接两种顺序观察。区分中控状态栏、仪表电话页和仪表媒体页。若遇手机自然低电量，记录当时是否另有原生蓝牙电话连接、手机提醒是否启用，以及提示出现在哪块屏幕。无通话时可对比仪表在电话页内外按电话键的结果。分别启动原生语音与手机助手，比较按键松开后、助手实际结束后的唤屏和仪表状态。无需采集通知正文或增加常驻日志。上述结果仍待实车确认。
