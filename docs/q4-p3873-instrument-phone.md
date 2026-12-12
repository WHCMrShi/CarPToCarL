# Q4 P3873 仪表电话页为何没有 CarPlay 通话记录

2026-12-12，复核回退前的 `df2bbe393512`、手机保留的 12 月 10 日车测导出和用户提供的 P3873 固件。调查时应用源码为 `603969943366`。随后在 `9549afa2221f` 恢复了实时通话和蜂窝状态，保留最近通话和收藏的回退。见[新包实现与验证边界](#新包实现与验证边界)。

## 结论

| 用户看到的信息 | 固件实际处理 | 旧版手机端 | 判断 |
| --- | --- | --- | --- |
| 最近通话、星标号码 | iAP2 解析并尝试交给界面，界面的两个列表回调直接返回。仪表列表使用原生电话和地址簿 | 三轮有四次非空列表入队，后续共享链路序号获确认 | 即使列表完整到达，在本版固件里也没有找到通向这两张仪表列表的路径。建议保留 12 月 11 日的列表回退 |
| 完整联系人 | 这里的列表请求只有最近通话和收藏两组。仪表另查焦点电话所关联的地址簿 | 只取通话记录缓存姓名和星标号码 | 这套实现从未上传整本通讯录 |
| 当前通话的号码、姓名、来电与接通状态 | 有独立的手机互联通话界面 | 只发状态，缺少有效通话标识，且枚举错位 | 有明确的手机端问题。修复这一项只影响实时通话 |
| 运营商、注册状态、信号强度 | 有状态转换和统一电话设备对象 | 12 月 10 日有六次状态应答 | 有数据消费依据，未证明仪表在当前配置下显示每个字段 |

[Apple 在 WWDC19 对仪表集成的说明](https://developer.apple.com/videos/play/wwdc2019/252/)提到，原生界面负责呈现 iAP2 元数据，Communications 提供正在进行的通话信息。以下私有字段、枚举和页面选择均以实测与这份固件为依据，不能从公开说明推导出仪表一定显示通话历史。

## 车机确实订阅，列表在界面层停止传递

1. **声明与请求。** `dio_manager.json` 第 103–147 行启用 communications，声明发送 `0x4170`、接收 `0x4171`。注释明确 `RecentsListMax=0` 和 `FavoritesListMax=0` 表示不设条数上限。另有 `0x4154/55` 当前通话与 `0x4157/58` 通讯状态。实车[11 月 9 日记录](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L498)第 498、508、554–563 行可见能力和实际订阅。
2. **解析。** `libesoiap2.so` 在 `0x5af44–0x5af4c` 匹配 `0x4171`，从 `0x5afe0` 进入 `0x5a6d0`。在 `0x5a718`、`0x5aa1c` 分别取重复参数 1、6，条目解析器为 `0x59db0`、`0x5a280`。任一组非空可走到 `0x5ad0c` 的回调，两组都没有条目时跳过。该分支未使用旧版一直写零的顶层 0、2、5、7 决定是否回调。
3. **转交车机服务接口（DSI）。** `dio_manager` 中的 `CIAP2Communications::listUpdate`（`0x271080`）经事件代理发出列表。DSI 对象存在时，`CIAP2StackClient::onEvent_listUpdate` 在 `0x1efaec` 跳至 `CDSICarplayImpl::listUpdate`（`0x222440`），先调用 `fillRecentsList`（`0x221c20`），成功后再调用 `fillFavoritesList`（`0x221450`）。
4. **界面业务层（HMI）。** `product-all.jar` 的 `de.eso.mw.smartphoneintegration.bl.dsi.carplay.DSICarplayAdapterImpl` 构造并在 `start()` 注册 `DSICarplayObservableListenerImpl`。用 `javap -c -p` 核对该实现，`updateRecentsList(RecentEntry[])`、`updateFavoritesList(Favorite[])` 的字节码均只有 `0: return`。对这份 JAR 的 76,248 个 class 检索这两个方法名和 CarPlay 条目类型，仅命中该类及只记方法名的 `DefaultDSICarplayListener`。同一个实际监听器的 `updateCallState` 和 `updateTelephonyState` 则在有效更新时执行转换并向下游发布。

这解释了为什么实车会主动请求，用户仍看不到列表。协议层能处理该消息，业务界面另选了数据源。无法从二进制确认厂商保留这组声明的产品原因。

## 两套仪表逻辑都指向车机原生电话

| 路径 | 通话历史 | 收藏 |
| --- | --- | --- |
| FPK 仪表前端 | `phone-fpk` +106408 的 `callstack` 页面依赖电话连接检查。`fpk-fpk` +21734 读取 `phoneService.groupedRecentCalls$`。`main` +2877574 用 `focusDevice.id` 查询 `phone.groupedrecentcalls` | `phone-fpk` +76807 读取 `adbService.favorites$`。这里的 ADB 是车机地址簿。`main` +788810、+790990 按焦点设备关联的 profile 读取 favorites |
| BAP 电话接口 | `native_bl` 的 `RsiUnifiedPhone_recentcalls` 处理函数在 `0xc4cbb0` 调用 `0xc4a910`。按焦点电话 ID 筛选后，在 `0xc4ae90` 发 `FsgTelephone_CombinedNumbers`（事件 `0xc4c`） | `RsiAddressbook_profiles` 处理函数在 `0xc482cc` 进入 `updateFavorites`（`0xc47690`），核对关联 profile，在 `0xc4780c` 发 `FsgTelephone_Favorites`（`0xc56`） |

- 在 `product-all.jar` 中，`RecentCallsHandler.start()` 的字节码偏移 42、60、78 对应原生未接、已接和已拨号码。`UnifiedPhoneRecentCallsResourceRudiService` 与分组版本的 `start()` 均在偏移 16 查询原生 `phone` 接口。原生映射器 `TransformerPhoneToUnified.device()` 在偏移 21 填 `basePhoneDevice`，`TransformAsiToUnified.device()` 给 CarPlay 设备填连接对象、运营商、注册状态和信号，未填 `basePhoneDevice`。
- `native_bl` 的 `0xc42f8c–0xc42fa8` 跳过缺少原生电话引用的设备，`0xc4308c` 保存匹配的焦点 ID，`0xc4aa18–0xc4aa30` 按它筛选历史。仅有 CarPlay 设备对象不足以成为该列表的焦点。事件名指针表为 `0x3df2160 + 0x20 × 事件号`，表所在段的文件偏移为虚拟地址减 `0x10000`。
- FPK 方向盘电话键另有明确限制。`fpk-fpk` +24416、+73769、+77643 显示，CarPlay 激活且没有互联通话时，弹窗优先显示功能不可用的提示。`main` +3121159 的 `isLvdsKombi()` 和 `fpk-fpk` +139940 限定了这条按键分支。没有读取实车仪表变体，不能把该提示套用到每个入口。

## 回退前到底发送了什么

- [11 月 5 日](vehicle-tests/2026-11-05-q4/CarPToCarL-log-20261105-172752.redacted.txt#L368)和[11 月 9 日](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L561)的两份导出合计 12 次列表回复都是 28 B。当时基线 `bcef70f` 的 `VirtualIap2Link.kt` 第 676–685 行只构造空表。
- `274b327`（11 月 20 日晚）加入非空列表。回退前 `df2bbe393512` 的蓝牙 `Iap2SenderSession.answerSubscription` 对列表回空表。Wi-Fi `VirtualIap2Link.answerPhoneListLocked` 在车机匹配、开关启用且有相应权限时后台读取。`AndroidPhoneLists` 只查询允许展示的来电、去电、未接和星标号码。`PhoneListUpdate.encode` 在一条控制消息的预算内交替装入两类条目。它没有完整实现组合记录、地址簿 ID 和多包同步。
- [12 月 10 日原始导出复算](vehicle-tests/2026-12-10-q4-reconnect/analysis.md#12-月-12-日补查电话消息)推翻了“回退前也只发空表”的解释。两种启动顺序均有 2,010 B 的 `0x4171`。在该版 `Iap2LinkEngine` 中，`sendControl` 接受入队，`drainSendWindow` 取队首并递增发送序号，`sendFileTransfer` 拒绝越过待发控制消息，`handleAcknowledgement` 更新共享确认位置。四次入队之后都观察到后续封面帧的链路确认，有力支持列表也已通过链路层。缺少逐条内容和车机业务层日志，无法证明两类都非空、每条都解码成功。
- 12 月 11 日 `1f38ff1` 删除同步和权限，`e36bc15` 静默跳过消息。`603969943366` 的 `Iap2MessageIds.isIgnoredControlMessage` 与 `Iap2CapabilityReport` 还会隐去这些消息的能力日志。缺少这些日志不能证明车机停止订阅。

## 实时通话和蜂窝状态另有路径

**当前通话。** `libesoiap2.so` 在 `0x5afc8` 调用 `0x58cf0` 处理 `0x4155`。参数 0、2、4 对应远端标识、状态、通话 UUID。经 `dio_manager` 的 `0x270b24–0x270c44` 转换后，`0x1f47fc–0x1f4820` 先取 UUID，空时尝试远端标识。两者都空会提前返回，对应 `0x1f4fd0` 引用的 `Invalid uuid!`。只有取到标识才会执行 `0x1f48ac` 和 `0x1f48b4` 的状态更新和发送。

旧版 `VirtualIap2Link.sendCallStateLocked` 仅发送参数 2，没有提供上述任一标识、方向或姓名。基线 `bcef70f` 第 1033–1046 行的枚举一直沿用至回退前。旧版用 1 表示来电、3 表示已接通，固件 `0x3581c0` 映射表和 `0x17c700` 的状态名称表将 1、3 解释为 SENDING、CONNECTING，RINGING 和 ACTIVE 分别是 2 和 4。`140888b` 后，Wi-Fi 路径只在订阅时回答，未随真实通话变化持续推送。12 月 10 日的 11 B 回包与这种单字段结构一致，没有证据表明当时正在通话。

`TransformDsiCarplayToBl.callState` 读取状态、方向、姓名、远端标识和 UUID。`main` +3049100 的 `PhoneAsiService` 订阅 `smartphoneintegration.callState`，排除已断开的通话。`phone-fpk` +91736、+90814、+95900 的独立通话页优先显示姓名，其次号码。若要恢复此功能，先验证能否从手机取得可靠的通话标识、方向和状态变化。只改枚举或恢复旧列表代码均不足以解决。

**蜂窝状态。** `0x4158` 经 `dio_manager` 的 `0x1efeb8` 调用 `updateTelephonyState`。Java 层 `TransformDsiCarplayToBl.telephonyState`、`RudiTelephonyStateImpl` 和 `TransformAsiToUnified.device` 均有实际处理。未发现仪表列表受 `InitiateCallAvailable` 控制的依据。不建议为显示历史而虚报拨号能力。

## 新包实现与验证边界

**实车请求。** 复查[12 月 10 日手机导出](vehicle-tests/2026-12-10-q4-reconnect/analysis.md#12-月-12-日补查电话消息)，三轮共六次 Wi-Fi iAP2 `0x4154`，正文均为 36 B，每次都点名参数 0、1、2、3、4、8、9、10、12。与 `dio_manager` 的 `0x270520–0x27056c` 和 `libesoiap2.so` 的 `0x55f50` 请求构造函数相符。两种启动顺序都能看到订阅。新包只在该隧道按订阅回复，收到 `0x4156` 或 `0x4159` 分别停止对应更新。蓝牙不另发副本。

| 消息 | P3873 依据 | 手机端处理 |
| --- | --- | --- |
| `0x4155` 身份与状态 | 上文的标识检查与状态表。方向见 `dio_manager` 的 `0x2706c0`、`0x17c7a0`，服务类型见 `0x270cf8–0x270d24`、`0x358238` 和 `0x17c7f0` | 空闲不发虚构通话。来电发状态 2、方向 1，蜂窝通话服务类型为 1。首次上报时分配 UUID，后续更新和挂断沿用。挂断只发 UUID 和状态 0。没有会议分组来源，省略 9、10 |
| `0x4155` 计时 | `libesoiap2.so` 的 `0x59358`、`0x59434` 解码参数 12。`dio_manager` 的 `0x270d30`、`0x270d40` 传递时间，`0x1f2658–0x1f2698` 检查状态，`0x252bb4–0x252bbc` 计算时间差 | 仅在进行中通知提供正向计时起点时，写入 8 字节大端 Unix 秒。没有计时器时不拿通知发布时间代替 |
| `0x4158` 通讯状态 | `dio_manager.json` 第 124–146 行和 `libesoiap2.so` 的 `0x59690`。`dio_manager` 的 `0x2706e0`、`0x270710` 转换信号和注册状态，见 Java 层 `BlTelephonyState.RegistrationState` | 注册状态直接来自系统，本网 4、漫游 5。[Android 信号等级](https://developer.android.com/reference/android/telephony/CellSignalStrength#getLevel())保留 0–4。按订阅发送运营商、飞行模式及电话能力。省略不能持续确认的静音、通话数和语音信箱计数，不宣告 FaceTime 或车机通话控制能力 |

**手机能提供的证据。** [Android 电话状态回调](https://developer.android.com/reference/android/telephony/TelephonyCallback.CallStateListener)跟随默认蜂窝订阅。[OFFHOOK](https://developer.android.com/reference/android/telephony/TelephonyManager#CALL_STATE_OFFHOOK) 可能是拨号、已接通或保持。来电振铃转为 OFFHOOK 时，先报连接中 3。系统或默认拨号器的[标准通话通知](https://developer.android.com/reference/android/app/Notification.CallStyle)同时标为进行中，才报状态 4。若拨号器不发该通知，来电可能停留在连接中，单独的 OFFHOOK 无法识别去电。其他应用的标准通话通知按通知标识跟踪。进行中是应用声明，无法证明对端已接听，也无法准确区分保持、呼叫等待或多路通话。

姓名只取 [EXTRA_CALL_PERSON](https://developer.android.com/reference/android/app/Notification#EXTRA_CALL_PERSON) 中的显示名，号码只取明确的 `tel:` 地址。Android 14 起用 [EXTRA_CALL_TYPE](https://developer.android.com/reference/android/app/Notification#EXTRA_CALL_TYPE)，Android 12–13 用[模板规定的动作组合](https://developer.android.com/develop/ui/compose/notifications/call-style)区分来电和进行中，不执行通知动作。未申请通讯录或通话记录权限。未授权电话状态时跳过同步，投屏照常。未改音频路由或 PCM 参数。

**本机验证。** `9549afa2221f` 通过 1,103 项单测，Lint 在现有基线下 0 错误、101 条警告。模拟链路覆盖重复订阅、同一 UUID 的挂断、独立停止订阅和超长帧。原有 `Iap2LinkEngine.sendControl` 对超出协商上限的帧会终止链路，电话消息在超长时只记录长度并跳过该帧。日志不写电话正文。尚未以真实通话验证这部手机的通知内容或仪表显示。

## 复核位置

以下文件已与 P3873 的目录 11 镜像逐字节比对。镜像起点和脚本内偏移用十进制字节，ELF 地址为十六进制虚拟地址。未核对实车实际加载的镜像及运行时编码。

| 镜像 | 文件 | 文件起点 |
| --- | --- | ---: |
| [opt_ivi_C5.img.swup](q4-architecture-transport-review-20261212.md) | `/smartphone_integration/etc/dio_manager.json` | 1150152832 |
| 同上 | `/iap2/lib/libesoiap2.so` | 973660288 |
| 同上 | `/smartphone_integration/bin/dio_manager` | 1141272704 |
| 同上 | `/hmi/bl/lib/product-all.jar`，由 `/hmi/bl/bin/product` 引用 | 833278080 |
| 同上 | `/hmi/ui/app/fpk-fpk-module-ngfactory.d0c9158e69f220ffcaac.js` | 589799552 |
| 同上 | `/hmi/ui/app/main.fc36ab1783e4eb0e86d8.js` | 590151808 |
| 同上 | `/hmi/ui/app/phone-fpk-fpk-phone-module-ngfactory.4430884484d5728755ff.js` | 604987520 |
| `sys_root_C5.img.swup` | `/usr/bin/native_bl` | 127070336 |
