# Q4 P3873 仪表电话页为何没有 CarPlay 通话记录

2026-12-12，复核回退前的 `df2bbe393512`、手机保留的 12 月 10 日车测导出和用户提供的 P3873 固件。调查时应用源码为 `603969943366`。随后在 `9549afa2221f` 恢复了实时通话和蜂窝状态，保留最近通话和收藏的回退。见[新包实现与验证边界](#新包实现与验证边界)。

## 结论

| 用户看到的信息 | 固件实际处理 | 旧版手机端 | 判断 |
| --- | --- | --- | --- |
| 最近通话、星标号码 | iAP2 解析并尝试交给界面，界面的两个列表回调直接返回。仪表列表使用原生电话和地址簿 | 三轮有四次非空列表入队，后续共享链路序号获确认 | 即使列表完整到达，在本版固件里也没有找到通向这两张仪表列表的路径。建议保留 12 月 11 日的列表回退 |
| 完整联系人 | 这里的列表请求只有最近通话和收藏两组。仪表另查焦点电话所关联的地址簿 | 只取通话记录缓存姓名和星标号码 | 这套实现从未上传整本通讯录 |
| 当前通话的号码、姓名、来电与接通状态 | 有独立的手机互联通话界面 | 只发状态，缺少有效通话标识，且枚举错位 | 有明确的手机端问题。修复这一项只影响实时通话 |
| 蜂窝信号 | P3873 将 CarPlay 的 1–5 档换成 20–100，按电话设备向仪表发布 | 早期包固定发 1，12 月 10 日的包只在订阅时取值 | [一格信号的成因与证据边界](#仪表信号为何可能一直只有一格) |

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

## 仪表信号为何可能一直只有一格

**用户观察**　旧版在仪表上一直显示一格。尚未把每次观察对应到具体安装版本。早期版本可以直接从源码解释这个现象，12 月 10 日的包需要另看。

| 手机版本 | 实际发送行为 | 能解释什么 |
| --- | --- | --- |
| 初始版 `622311e` 至 `5b1ee771acd9`，包括 [12 月 9 日早晨的 `bea277d`](vehicle-tests/2026-12-09-q4-background/analysis.md) | 按 TLV 拆解 100 B 的 `COMMUNICATIONS_UPDATE_IDLE`，信号恒为 1，注册状态为 6（仅紧急呼叫），运营商文本为“无SIM卡”。基线 `bcef70f` 的 `VirtualIap2Link.kt` 第 659–662、1072–1077 行可复核 | 如显示的是该 CarPlay 电话，车机收到的始终是第一档。与[11 月 5 日](vehicle-tests/2026-11-05-q4/CarPToCarL-log-20261105-172752.redacted.txt#L363)和[11 月 9 日](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L555)共 12 次 100 B 发送记录相符。字段值来自代码常量 |
| [12 月 10 日 `df2bbe393512`](vehicle-tests/2026-12-10-q4-reconnect/analysis.md#12-月-12-日补查电话消息) | Wi-Fi 每收到一次 `0x4157`，才读一次默认订阅的 `SignalStrength.level`。六次请求的可见字段均含 0、1，六次应答均为 98 B。第 7 轮的两次应答在 16:43:57.989 和 16:43:58.467（原导出第 10239、10302 行），直至 17:19 未见再次发送 | 初值可能停留整轮。导出没有应答正文，无法从长度确定当时发了几格 |
| 12 月 11 日回退至 `603969943366` | 不发 `0x4158` | 此时即使仪表仍显示一格，也不能归因于本应用持续发送 1 |
| 12 月 12 日 `9549afa2221f` | `Q4CellularMonitor` 监听[信号变化](https://developer.android.com/reference/android/telephony/TelephonyCallback.SignalStrengthsListener)，`Q4PhoneSession` 在订阅期间按编码值变化更新 | 已解决只采一次的问题。尚无实车显示结果 |
| 12 月 13 日 `d1767d8acd4a` | 已注册时发送 1–5 档，无服务发 0。监听与发送时机不变 | 本机 1,103 项单测和 Lint 通过。已保留数据覆盖安装，APK 哈希一致，电话状态权限和通知使用权仍有效。尚未验证实车显示 |

**P3873 的换算。** 直接读取目录 11 镜像的两张查表数据，结合指令分支和 Java 枚举得到下表。最后一行是车机向仪表接口提交的数值，不能直接当作仪表画出的格数。

| 环节 | 无服务 | 第 1 档 | 第 2 档 | 第 3 档 | 第 4 档 | 第 5 档 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `0x4158` 参数 0（单字节） | 0 | 1 | 2 | 3 | 4 | 5 |
| 两次转换后的 DSI 值 | 0 | 1 | 2 | 3 | 4 | 5 |
| 统一电话设备和 BAP 信号值 | 0 | 20 | 40 | 60 | 80 | 100 |

1. **解码。** `libesoiap2.so` 的 `0x5af38–0x5af40`、`0x5aff8` 分派给 `0x59690`。`0x59d38–0x59d50` 取参数 0 的第一个字节，另存存在标志。参数 1 在 `0x59d18–0x59d30` 独立解析。
2. **两次转换。** `dio_manager` 的 `0x270e64–0x270e90`、`0x271038` 查 `0x3581e0`，`0x1efd28–0x1efd54` 查 `0x344850`。两表均为 1、2、3、4、5，越界归零。缺参数 0 时跳过该字段写入，保留本次会话已有值。注册状态经 `0x3581f8` 和 `0x344910` 独立映射，1–6 原样保留。`0x1efeb8` 发布电话状态。直接向参数 0 写 20 或 100 都会落到零。
3. **统一电话设备。** `product-all.jar` 的 `TransformDsiCarplayToBl.telephonyState` 字节码 31–37 读取信号，`BlTelephonyState.SignalStrength` 将 0–5 对应到无服务和五档信号。`TransformAsiToUnified` 静态初始化 54–104 依次映射成 0–100，`device` 58–64 写入设备。`UnifiedPhoneDevicesResourceRudiService` 合并活动 CarPlay 设备、电话状态和匹配的连接对象。缺任一项就不创建该设备。`ImmutableUnifiedPhoneDeviceObject.equalTo` 183–193 会比较信号，设备 ID 相同并不阻止更新。
4. **仪表输出。** `native_bl` 的 `0x2e3fda0–0x2e3fdc0` 解析 `signalStrength` 到设备偏移 `+0x194`。`0xc4c350–0xc4c368` 标识 CarPlay 设备，`0xc49164–0xc4919c` 记录其所在电话槽。`0xc41df0` 在 `0xc41e50`、`0xc41ea4`、`0xc41ef8` 逐槽读取，将数值原样写入三个 SignalQuality 状态事件（`0xc7b`、`0xc2b`、`0xc2e`），无设备或字段时为零。三个 BAP 编码器在 `0x1a4cd64`、`0x1a34284` 和 `0x1a44ca0` 取状态对象偏移 +9 的值，按 8 位输出。
5. **显示来源。** 活动电话由另一个事件 `0xbe8` 发布。`0xc418f4–0xc41930` 有 CarPlay 时先选其槽，`0xc41968–0xc4197c` 匹配到原生焦点电话后可以覆盖。槽位按连接 ID 找首个匹配的统一电话记录（`0xc48d1c`、`0xc49b90`）。如果原生和 CarPlay 两条记录共用 ID，排在前面的记录可以决定该槽取值。未证实实车存在这种重叠。
6. **中控图标。** 中控状态栏的 `main-main` 模块 `initPhoneState` 取原生 `/phone` 的通话设备或焦点电话（`main` +2874275）。原生蓝牙免提的 `telephone` 在 `0x165ddc–0x165df4` 对 0–5 乘以 20。`mapFieldStrengthToIcon` 按 20 一档显示，不能据此断言独立仪表的绘制规则。

**12 月 13 日信号映射。** [Android 的 SignalStrength.getLevel()](https://developer.android.com/reference/android/telephony/SignalStrength#getLevel()) 定义 0–4。`9549afa2221f` 原值发送，最高只到仪表接口的 80。自 `d1767d8acd4a` 起，仅在本网或漫游已注册时把 0–4 加一映射到 1–5，最高对应 100。这是本项目针对 P3873 的显示取舍。未注册、搜索中、注册被拒和仅紧急呼叫均发送 0。注册状态未知或已注册但尚无信号读数时省略信号字段。已注册时系统返回的数值 0 会上报为第一档，即使该值代表未知。实车显示待验证。

## 新包实现与验证边界

**实车请求。** 复查[12 月 10 日手机导出](vehicle-tests/2026-12-10-q4-reconnect/analysis.md#12-月-12-日补查电话消息)，三轮共六次 Wi-Fi iAP2 `0x4154`，正文均为 36 B，每次都点名参数 0、1、2、3、4、8、9、10、12。与 `dio_manager` 的 `0x270520–0x27056c` 和 `libesoiap2.so` 的 `0x55f50` 请求构造函数相符。两种启动顺序都能看到订阅。新包只在该隧道按订阅回复，收到 `0x4156` 或 `0x4159` 分别停止对应更新。蓝牙不另发副本。

| 消息 | P3873 依据 | 手机端处理 |
| --- | --- | --- |
| `0x4155` 身份与状态 | 上文的标识检查与状态表。方向见 `dio_manager` 的 `0x2706c0`、`0x17c7a0`，服务类型见 `0x270cf8–0x270d24`、`0x358238` 和 `0x17c7f0` | 空闲不发虚构通话。来电发状态 2、方向 1，蜂窝通话服务类型为 1。首次上报时分配 UUID，后续更新和挂断沿用。挂断只发 UUID 和状态 0。没有会议分组来源，省略 9、10 |
| `0x4155` 计时 | `libesoiap2.so` 的 `0x59358`、`0x59434` 解码参数 12。`dio_manager` 的 `0x270d30`、`0x270d40` 传递时间，`0x1f2658–0x1f2698` 检查状态，`0x252bb4–0x252bbc` 计算时间差 | 仅在进行中通知提供正向计时起点时，写入 8 字节大端 Unix 秒。没有计时器时不拿通知发布时间代替 |
| `0x4158` 通讯状态 | `dio_manager.json` 第 124–146 行和 `libesoiap2.so` 的 `0x59690`。`dio_manager` 的 `0x2706e0`、`0x270710` 转换信号和注册状态，见 Java 层 `BlTelephonyState.RegistrationState` | 注册状态直接来自系统，本网 4、漫游 5。已注册时将 Android 信号 0–4 映射至 1–5，无服务时为 0。按订阅发送运营商、飞行模式及电话能力。省略不能持续确认的静音、通话数和语音信箱计数，不宣告 FaceTime 或车机通话控制能力 |

**手机能提供的证据。** [Android 电话状态回调](https://developer.android.com/reference/android/telephony/TelephonyCallback.CallStateListener)跟随默认蜂窝订阅。[OFFHOOK](https://developer.android.com/reference/android/telephony/TelephonyManager#CALL_STATE_OFFHOOK) 可能是拨号、已接通或保持。自 `9c7cbf6` 起，蜂窝振铃上报 RINGING，OFFHOOK 统一上报 ACTIVE，空闲时报 DISCONNECTED。去电拨号阶段会提前显示通话中。系统拨号器的[标准通话通知](https://developer.android.com/reference/android/app/Notification.CallStyle)仅补充姓名、号码、计时起点及可用动作。其他应用的标准通话通知按通知标识跟踪。进行中是应用声明，无法证明对端已接听，也无法准确区分保持、呼叫等待或多路通话。

姓名只取 [EXTRA_CALL_PERSON](https://developer.android.com/reference/android/app/Notification#EXTRA_CALL_PERSON) 中的显示名，号码只取明确的 `tel:` 地址。Android 14 起用 [EXTRA_CALL_TYPE](https://developer.android.com/reference/android/app/Notification#EXTRA_CALL_TYPE)，Android 12–13 用[模板规定的动作组合](https://developer.android.com/develop/ui/compose/notifications/call-style)区分来电和进行中。方向盘电话键按通话标识匹配操作。未申请通讯录或通话记录权限。未授权电话状态时跳过同步，投屏照常。未改音频路由或 PCM 参数。

**本机验证。** `9549afa2221f` 通过 1,103 项单测，Lint 在现有基线下 0 错误、101 条警告。模拟链路覆盖重复订阅、同一 UUID 的挂断、独立停止订阅和超长帧。原有 `Iap2LinkEngine.sendControl` 对超出协商上限的帧会终止链路，电话消息在超长时只记录长度并跳过该帧。日志不写电话正文。尚未以真实通话验证这部手机的通知内容或仪表显示。

## 复核位置

以下文件已与 P3873 的目录 11 镜像逐字节比对。镜像起点和脚本内偏移用十进制字节，ELF 地址为十六进制虚拟地址。未核对实车实际加载的镜像及运行时编码。

| 镜像 | 文件 | 文件起点 |
| --- | --- | ---: |
| [opt_ivi_C5.img.swup](q4-architecture-transport-review-20261212.md) | `/smartphone_integration/etc/dio_manager.json` | 1150152832 |
| 同上 | `/iap2/lib/libesoiap2.so` | 973660288 |
| 同上 | `/connectivity/bin/telephone` | 1002512512 |
| 同上 | `/smartphone_integration/bin/dio_manager` | 1141272704 |
| 同上 | `/hmi/bl/lib/product-all.jar`，由 `/hmi/bl/bin/product` 引用 | 833278080 |
| 同上 | `/hmi/ui/app/main-main-module-ngfactory.80a67ab7f2d946c05ac7.js`，直接读取镜像 | 584663168 |
| 同上 | `/hmi/ui/app/fpk-fpk-module-ngfactory.d0c9158e69f220ffcaac.js` | 589799552 |
| 同上 | `/hmi/ui/app/main.fc36ab1783e4eb0e86d8.js` | 590151808 |
| 同上 | `/hmi/ui/app/phone-fpk-fpk-phone-module-ngfactory.4430884484d5728755ff.js` | 604987520 |
| `sys_root_C5.img.swup` | `/usr/bin/native_bl` | 127070336 |
