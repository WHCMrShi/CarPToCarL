# Q4 P3873 的 CarPlay 仪表联动范围

2026-12-13，核对 `MHI3_AS_AUASUV_P3873.3.3873` 目录 11、应用 `f277000534dd` 和已有车测。固件文件位置见[电话页调查](q4-p3873-instrument-phone.md)及[媒体页调查](q4-p3873-instrument-media.md)。地址为各 ELF 的虚拟地址。未改应用，未做新的实车实验。

**能传到仪表、供本项目填入实际内容的通路，仍只确认了电话及蜂窝状态、正在播放两类。另有导航归属联动。** 它能影响仪表导航状态和原车引导，未找到从这里输入路名、距离、转向图或地图的入口。音量类别和设备连接提示由车机自身生成。

## 导航归属确实能到仪表

[Apple WWDC16 第二部分](https://developer.apple.com/videos/play/wwdc2016/723/)将 TurnByTurn、PhoneCall、Speech 定义为手机与车机之间的应用归属状态。手机取得 TurnByTurn 后，原车应停止自己的引导。P3873 对应实现如下。

1. `libairplay.so` 的 `AirPlayReceiverSessionMakeModeStateFromDictionary` 在 `0x568f0` 取 `appStateID`，跳表 `0x106cc0` 将 3 指向 `0x56978`，读 `entity` 并写入偏移 `0x1c`。`dio_manager` 的 `0x1e91d4`、`0x1dd1c4`、`0x1dd244` 转交此值，日志模板 `0x341c30` 将其标为 `turns`。线上 0、1、2 分别对应无归属、手机、车机。到 `0x21ca94–0x21cac4` 已转换为内部 DSI 的应用 2 和另一套归属编号。
2. `product-all.jar` 的 `CarplayModeUpdate.setAppState` 读导航归属。`CarplayNaviManagerImpl.updateNaviResource` 把 `modeIsCarplay()` 作为布尔值送给 `NaviResource.updateDeviceGuidanceActive`。经 `GuidanceFocusBridgeImpl`、`GuidanceFocusFacadeImpl` 更新手机互联的导航焦点。`GuidanceFocusHandler.shouldStopGuidance` 要求其他来源取得焦点且原生引导正在运行，成立时调用 `requestStopGuidance()`。
3. `RudiApplicationStatesImpl.observeNavAppState` 发布仲裁后的导航归属。`native_bl` 在 `0xc12e50` 处理手机互联应用状态中的导航项。手机持有时，`0xc25618–0xc2562c` 写入导航 `InfoStates` 值 6。发送还要满足 BAP 功能 `0x26` 已启用、在线及变化条件（`0x98f36c`）。`ActiveRgType`（`0x27`）也会重算，受车身编码和当前状态影响。**无法从状态码 6 推断本车必定显示哪段文字或图标。**

[当前 ResourceModes](../app/src/main/java/io/github/shaonialife/carptocar/airplay/ResourceModes.kt) 初始化导航为 0，处理车机请求时可设为 2 或 0。CarLife 引导没有主动将它设为 1。12 月 11 日两份本机原始 RTSP 记录中，40 条完整发出的 `modesChanged` 的导航归属都是 0。为了获得仪表箭头而将其改为 1，可能打断原车路线，缺少显示收益依据。

## 原生转向与第二块屏幕

[Apple WWDC19](https://developer.apple.com/videos/play/wwdc2019/252/)分别说明了 iAP2 Route Guidance 元数据和独立仪表视频流。P3873 的核查结果如下。

| 候选 | 本车证据 |
| --- | --- |
| 结构化路线 | `dio_manager.json`、`CIAP2Modules`（`0x26a760–0x26a810`）及 `iap2connectionmanager` 注册函数均未见 Route Guidance 模块。连接管理器 `0xc99c6` 的 `routeGuidance=%i` 属于通用能力打印模板。原生仪表 `NavBapService.start` 从 `DSINavBap` 订阅转向、车道、路名和距离，未发现从 CarPlay 写入这些值的桥接 |
| 实车声明 | [11 月 9 日原始清单的脱敏记录](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L496)含定位请求和状态，未含 `0x52xx`。第 512 行的“声明导航引导”来自旧日志把 `0xFFF0–0xFFFF` 归入导航，`b3a11a6` 已移除该归类。12 月 11 日导出与主日志按时间和正文去重后，9 组 Wi-Fi 清单均无 `0x52xx`，未声明导航显示组件，未见收到 `0x5200` |
| 独立仪表画面 | `dio_manager` 的 `getDisplays` 在 `0x1e13e8` 调用 `createDisplaysDictionary`，`0x1dfae8` 仅追加一个显示对象。12 月 11 日有 9 条去重后的屏幕记录，均为 `displays[0]`，1412×654。中控 ASI 将外部手机画面放在 `Layer_Media_Base`，仪表导航页的地图图层由原生导航管理 |

项目当前用[媒体栏合成导航与音乐](q4-navigation-music-mix.md)，这条路径不需要取得原车导航焦点。

## 其他状态和提示

- **语音与音量。** Siri 有方向盘请求、语音资源和中控唤醒路径。仪表语音状态在 `native_bl` 的 `0xb7bdc4` 读取车机对话服务，未证实由 CarPlay 直接触发。音量接口 `0xb86f9c`、`0xb87058` 读取当前声音类别，包含导航和电话。[旧实车反馈](q4-carplay-interaction-model.md#L762)确认过调节导航音量，不能据此推断能发送提示正文。
- **连接提示。** `asi-fpk` 提供正在播放和未连接提示，电话页也会按 CarPlay 激活状态选择提示。页面模板本身不能证明特定提示在本车会出现。
- **电量、短信与通知。** `dio_manager.json` 将电源模块限定为有线连接，`CIAP2Power::powerUpdate`（`0x277420`）仅记录日志。设备通知和车机原生短信状态中均未找到本车无线 CarPlay 传入手机电量、短信正文或任意通知到仪表的实现。
