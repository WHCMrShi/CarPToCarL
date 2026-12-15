# Q4 P3873 触控能力与输入延迟

**这台车在 CarPlay 中给手机一个绝对坐标触点。** 单指点按、长按、连续滑动、先后两次点按所需的按下、移动和释放可以经此路径表达。长按、双击、惯性和缩放效果由手机端应用识别。正常报告中没有第二个触点、手指编号、压力、手势类型或采集时间戳。无法据此重建捏合、双指平移或旋转，也无法给出面板扫描频率。结论限于该固件的 CarPlay 输出，原生 MMI 界面及屏幕硬件可能有不同能力。

## Apple 公开资料的适用范围

- [WWDC16 / 722，Developing CarPlay Systems, Part 1](https://developer.apple.com/videos/play/wwdc2016/722/) 介绍当时的单点交互。车机在 CarPlay 界面显示时将触点坐标交给手机，手机驱动 UI。跟手滚动要求高保真触屏，演讲给出的触控延迟要求为小于 140 ms。该值是当年的系统体验要求，不能直接用作手机写入超时、按压失效时间或报告间隔。
- [WWDC19 / 252，Advances in CarPlay Systems](https://developer.apple.com/videos/play/wwdc2019/252/) 区分车机声明的显示尺寸、可绘制视图和可交互安全区，手机在安全区内排布控件。可变视频编码分辨率本身不足以推导触点缩放。
- [WWDC25 / 216，Multitouch callbacks](https://developer.apple.com/videos/play/wwdc2025/216/?time=855) 与 [CarPlay Developer Guide，Touch gestures](https://developer.apple.com/download/files/CarPlay-Developer-Guide.pdf#page=51) 说明从 iOS 26 起，支持 CarPlay 多点输入的车辆可给导航应用提供相应地图手势。该支持有车辆能力前提，不能推定 P3873 会发送双指，也不能将 2016 年的单指描述推广到所有新车。

## P3873 的实际路径

以下地址为 ELF VA，DIO 指 `dio_manager`，AirPlay 指 `libairplay.so`。重点核对谁产生报告、谁填字段、谁接收。仅凭函数名称或通用库导出符号容易高估能力。

| 步骤 | 静态依据与限制 |
| --- | --- |
| 槽位上限 | 正式 `dio_manager.json` 的 `screen.hid.fingers=1`，配置注释指向发给手机的最大触点数。DIO `0x20954c–0x209568` 将整数键 `0xa4` 交给 `CMultiTouch` 构造函数，`0x1e0c04–0x1e0c1c` 把同一键交给描述符生成器。键名由配置语义、两处用途和车测描述符长度交叉推定。另有 `test.hmi.enable=false`，其中的测试分辨率和 HID 接口值不作为实车依据。 |
| 设备和坐标域 | DIO `getHIDDevices` 在 `0x1e0bdc–0x1e0c54` 取对象 `+0x448/+0x44c`，创建触屏描述符，保存动态设备号于 `+0xf9`，设备名 `eso_touchScreen` 在 `0x3426d8`。同一对字段经 `getDisplays` 的 `0x1e1310、0x1e13dc–0x1e13e8`，传到 `0x1df9cc–0x1df9d0、0x1dfa6c–0x1dfa8c` 写入 `widthPixels/heightPixels`。 |
| 描述符 | AirPlay `HIDMultiTouchScreenCreateDescriptor` 在 `0xfc608–0xfc620` 算出 `7 + 55 × 触点数` 字节。常量 `0x138f68` 起的头部和 `0xfc678–0xfc7d8` 循环构造 Digitizers Touch Screen、Finger、Touch 状态 1 位、填充 7 位、绝对 X/Y 各 16 位。1 指对应 62 字节。这里的 Finger 是 usage `0x22`，接触状态是 `0x33`。按 [USB-IF HID Usage Tables 1.5 第 16 章](https://usb.org/sites/default/files/hut1_5.pdf#page=170)，Contact Identifier 和 Tip Switch 另有编号 `0x51` 和 `0x42`。 |
| 输入过滤 | DIO `0x153474–0x153498` 将 `TouchEventFilter` 安装到 `CInputManagerClient`。`0x153700–0x153750` 在 X/Y 均与上次保留坐标相同且类型为 3（MOVE）时返回过滤标志。`updateTouchEvents` 在 `0x209720–0x20973c、0x20977c–0x209788` 判断，整批均过滤时跳过提交。同坐标 UP 仍可通过。此处未见基于时间的节流。 |
| 手指状态 | DIO 两张跳表 `0x3485e0/0x3485e8` 对应名称和动作，基址分别为 `0x209704/0x2098b8`，按有符号字节偏移乘 4。DOWN、ENTER 分配槽，MOVE 按内部 ID 更新为状态 1，UP、LEAVE 及 INVALID 走状态 2 更新。`0x249f30–0x249f88` 在已满时拒绝新增槽，`0x249fc0–0x24a020` 按 ID 查找。`0x2097b0–0x2097c0` 汇集非零状态、提交事件，再清理状态 2 的槽。内部 ID 到此有用。 |
| 实际发送 | DIO `onJob_sendMultiTouchEvent` 在 `0x1ddb88–0x1ddbf4` 对负数取零，分别超过 `+0x440/+0x444` 时跳过。这里的边界字段与描述符字段不同，不能假定恒等。`0x1ddbf8–0x1ddc10` 只把状态是否为 1 和 X/Y 传给 **HIDSingleTouchScreenFillReport**。AirPlay `0xfc584–0xfc5ac` 固定分配 5 字节并写入状态、X 小端、Y 小端。会话有效时 DIO `0x1ddc28–0x1ddc3c` 使用上述设备号，最终经 `0x201b78` 到 AirPlay `0x57f60`。通用库另有 `0xfe2a0` 多点填充函数，DIO 这条路径没有调用它。 |
| 其他入口 | `CDSICarplayImpl::postMultiTouchEvent` 的普通分支和打印详情后的分支（`0x21e3ac、0x21e6e8`）汇入 `0x21e3b0–0x21e3c4`，调用 `asyncException`，`0x34e3e0` 标明不支持。AirPlay `0x56d08–0x56d9c` 转交的 `hidSetInputMode` 在 DIO `0x1ddde4–0x1dde24` 读取 `hidInputMode` 并更新文本输入状态。没有看到切换触点数、报告频率或按设备开启触摸的动作。保持现有分阶段声明。 |

## 已有车测的时间间隔

[11 月 9 日归档说明](vehicle-tests/2026-11-09-q4-003324/analysis.md) 对应源码 `562b24f2db53`。该轮 CarLife 先起，00:25:17 已有码流，00:25:50 CarPlay 报 1412×654 和 62 字节触屏描述符，00:25:58 手机识别为单指绝对坐标。[脱敏时间线](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L1247-L1272) 的 00:26:57.555 至 .834 包含 21 条触摸日志（按下、19 次移动、抬起）。20 个相邻时间差共 279 ms，中位数 13 ms，范围 1 至 36 ms。这段可见报告的平均到达速率约为 72 次/秒，含突发到达。手势结束另记 283 ms，两处计时点不同。后续日志省略部分移动，不能按整轮打印条数估算采样率。

该样本只能描述旧版手机记录到的节奏。坐标去重、线程调度、传输和日志均可能改变相邻时间差。`screen.maxFPS=60` 是显示参数，`screen.latency=70` 和 `screen.cache=30` 也未见接到上述输入过滤逻辑。五字节报告没有扫描时间。手机队列等待或本地 9340 写完也不含车机采集、CarLife 处理、下一帧编码和车屏显示，无法证明满足 Apple 历史触控延迟要求。

## 手机端决策与验证

应用对照 `6e21be0`。`SessionController` 通过 `HidReportProfiles` 缓存描述符判定，`TouchReports.visit` 将 5 字节按槽 0 交给 `TouchRouter`，优先走 `CarLifeHijack.handleTouch`。车测与 [TouchReportsTest](../app/src/test/java/io/github/shaonialife/carptocar/input/TouchReportsTest.kt) 的描述符样例支持 `Q4HeadUnit.canvas` 1412×654，保持原坐标，越界夹至最后一个像素。按压状态连续为真表示移动，释放后再按才开始新手势。静止期间车机可能不报 MOVE，不能因沉默而补 UP。

- **原解析边界。** 上述版本按原始字节计数 Finger，且已知单指格式时 `canParse` 接受短包、`visit` 可截取长包前五字节。非触摸描述符返回空格式时还有按长度识别的机会。属于代码可推导的风险，暂无 Q4 误触证据。
- **本轮改动。** 按 HID 短项判断 Touch Screen、Finger 和 16 位绝对 X/Y，兼容 X/Y 分别声明或共用 Input。设备配置按连接缓存。单指仅接收 5 字节，双槽沿用长度至少 12 字节、只读前两槽的行为。已声明的其他设备不按长度猜触点。缺失或零长度描述符沿用长度判据和单字节媒体键直读。命中触控时直接向既有回调投递一次，不再为日志构建触点列表或抽样打印坐标。测试用例覆盖两份样例描述符、非触摸设备、错长、同坐标抬起和媒体按键释放。本轮未改变输入模式、触点比例或无线握手。
- **兼容按键。** 缺描述符时，原始单字节语音按下与零值释放按事件连接和设备号配对，其他设备和多字节未知报告不能结束该按压。移除进程共享的上次按键记录。此项源于本地代码审查，未改变 Q4 的 `requestSiri` 处理。
- **低延迟。** 优先保证按下与抬起有序，积压时检查末次移动与抬起坐标。无需增加轮询、插值、固定频率节流、模拟第二指或重连。静态证据不支持通过输入模式改变这些能力。
- **停车验证。** CarLife 先启动时，在缓存交接和连续画面上分别检查首触。CarPlay 先连接时，检查提示画面转真实源、源重开后首笔手势与借屏归还。两种顺序都测四角、同点长按后释放、长按再拖、快速连续点按、反向滑动与双指接触后单指恢复。用同一台高帧率相机同拍手指及画面，按首次接触至首个可见响应计算时长，报告帧率、样本数及分布。单列实际画面效果、手机收报和本地写入结果。本次未新增实车验证。

复核使用[会话分析所列的 ELF 哈希和工具](q4-p3873-rtsp-lifecycle.md#复核方法)，正式 `dio_manager.json` SHA-256 为 `b9b0088170b347252dc44a75ae22a2cf1b5d6d63bbb0fc94c3387e3d50c2c9cf`。只复算已有脱敏日志，未将其用作逐字节报文。
