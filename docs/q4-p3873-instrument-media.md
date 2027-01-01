# Q4 P3873 如何把 CarPlay 媒体信息送到仪表

2026-12-13，审查 `fc719908a588`，当时应用代码为 `d1767d8acd4a`。下文的发现和时延统计来自修复前的源码、P3873 固件和旧车测。后续[实现及安装结果](#修复与验证)单独记录。

**车机确实消费这些字段。** 曲名、歌手、专辑、播放进度、时长及封面都有通往仪表的实现。项目发送的主要字段编号、分组和毫秒单位正确。最值得修的是封面回执处理顺序和纯音乐模式退场。进度可以单独发送，保留每秒更新。

| 建议 | 发现 | 证据边界 |
| --- | --- | --- |
| 优先修复 | 应用在处理已到达的封面回执之前切换了传输 ID，丢掉旧回执并发送取消 | 12 月 11 日有一例，下一次 SETUP 经历背压，最终成功。无法把全部耗时归因于取消 |
| 修复纯音乐退场 | 最后一个媒体源消失时可能不发消息，明确停止也会被映射成暂停 | 代码与固件可闭合解释旧曲残留。12 月 11 日样本是导航混合显示，未复现纯音乐退场 |
| 优先评估显示时延 | 导航转向变化没有在合并结束时主动通知发送端 | 61 个可配对样本从手机收到转向到发出媒体标题，中位 583 ms，有 5 个达到 1 秒 |
| 小范围优化 | 只变进度时，手机仍发整首信息，重新登记已完成的封面 ID | 4,034 / 6,137 条只有进度变化。可省约 387 KiB 消息数据，无法据此承诺音视频提速 |
| 暂不优先 | 单次连接分配完 127 个新图 ID 后，新内容改发空文件 | 代码上限确定。本批记录单段最多见到 9 个文件 ID，没有耗尽 |

## 修复与验证

应用提交 `f277000534dd` 实施前四项。Wi-Fi 先消费本轮已到达的文件回执，再处理周期和异步刷新。纯音乐模式保留明确的停止状态，只有确认无曲目时才清除旧信息。系统会话暂不可读时保留原系统曲目，已经退出的导航或 CarLife 内容会撤下。导航模式下停止音乐仍保留转向。新转向在原 250 ms 合并窗口到期时唤醒发送，同向距离更新沿用原节拍。Wi-Fi 和蓝牙都在仅位置变化时发 18 字节消息，重订阅和其他变化仍发全量。

本机 `build-local.ps1 -Offline -NoDaemon` 通过 1,111 项单测、Lint（0 错误，101 条警告）和 Debug APK 构建。模拟链路覆盖旧回执与换图同轮到达、空文件清图、进度增量和重订阅。提交后重新打包，同日覆盖安装至 PGU110。版本仍为 `1.2.31-q4-debug`，手机与本地 APK 的 SHA-256 均为 `684f910b84f26f8bad4aadd418843177d2b939132d74ba3bcd1aca26eae38d5d`。首次安装时间不变，电话状态权限保留。构建标记 `f277000534dd-dirty` 来自原工作区两处未提交文档，应用源码与提交一致。

尚未进行新车测。实车重点核对两种启动顺序下的进度连续性、切歌与退出时的封面、音乐停止时导航是否保留，以及新转向输入到发包的时间。250 ms 是合并窗口，并非仪表时延实测值。

## 从订阅到仪表

[Apple WWDC19 对仪表集成的说明](https://developer.apple.com/videos/play/wwdc2019/252/)明确列出 iAP2 Now Playing，车机可以自行绘制曲目或播客信息。下述字段、选源、文件处理和页面条件来自这版 Audi 固件。Apple 的公开演讲没有给出这些私有字段定义。

### 1. 订阅与字段

`dio_manager.json` 的 `nowPlaying` 启用车机发 `0x5000` 订阅、`0x5002` 退订，手机发 `0x5001` 更新。`dio_manager` 的 `CIAP2NowPlaying::getStartNowPlayingUpdatesParameter` 在 `0x275e30` 置位，经 `0x266a54` 调到 `libesoiap2.so` 的 `0x67d90` 编码。两组共 60 字节，与[实车订阅和文件会话](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L564)一致。12 月 11 日应用日志仅打印了请求前 53 字节，末尾字段取自固件编码器。

| 组 | 车机请求的十进制字段 | [当前编码器](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Iap2NowPlaying.kt)及仪表消费 |
| --- | --- | --- |
| 0，曲目 | 1 标题、4 时长、6 专辑、12 歌手、16 流派、18 作曲者、26 封面传输 ID | 主要四项及 26 均对。未传流派和作曲者，原生音频接口在歌手为空时可以用作曲者。没有证据表明缺两项会阻止显示 |
| 1，播放 | 0 状态、1 位置、5 随机、6 循环、7 应用名、16 应用标识 | 位置和时长均为毫秒。状态 0 停止、1 播放、2 暂停对应正确。随机和循环通常填 0，未传应用标识。仪表来源行读取设备名称，改应用名不能替换这一行 |

这台车机请求 26，解析器在 `0x69c00` 读取一个字节，20 跳过。[发送端](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Iap2ArtworkSender.kt)保留的 20 兼容分支对 P3873 没有作用。目前命中 26，无需为它单独重构。未见仪表要求手机另发持久曲目 ID。

### 2. 更新、选源和显示

1. `libesoiap2.so` 在 `0x6ad88` 匹配 `0x5001`。解析器 `0x6a8a0` 分别检查曲目和播放组。省略曲目组时，`0x6aa7c → 0x6aae0 → 0x6ac18 → 0x6a240` 仍解析播放组。`dio_manager` 的 `CIAP2NowPlaying::nowPlayingUpdate` 在 `0x276440` 分组分发，`0x2768fc–0x27690c` 可独立发送位置。`0x1f19b0 → 0x1f0fd0` 按各字段的存在标志更新已有曲目信息。省略字段会保留原值，清空要显式给值。
2. `product-all.jar` 中 `TransformDsiCarplayToBl.trackData` 取歌手、专辑、标题、时长等，时长和 `TransformDsiToBl.playPosition` 均除以 1,000 变成整秒。`DevicePlayerAdapterImpl.createTrack` 合并曲目、位置、封面 URL 三个独立更新。播放状态另行发布。两次更新之间，仪表可以同时持有新文字和旧封面。
3. 无线 CarPlay 请求娱乐音源时，`CarplayMainAudioManagerImpl` 经 `EntertainmentManager` 激活 MAIN 的 `SMARTPHONEINTEGRATION`。仪表 `fpk-fpk` 的 `getAppContextForAudioContext` 按 MAIN 当前组选择页面。自动激活时优先看 ASI 页。手动选源、普通媒体代理下也有 Media 页。仅从手机连接日志无法断定每一刻仪表在哪一页。

| 路径 | 怎样显示 | 影响 |
| --- | --- | --- |
| ASI 手机互联 | `main.fc36…` 的 `currentTrackInfo$` 取 `trackData` 首项，`asi-fpk` 约 +24090～26524 绑定标题、歌手、专辑、封面 URL、位置和时长 | 页面独立读曲目，单发停止不会清除这些值。进度控件按收到的位置绘制，未见自行计时 |
| Media 普通播放器 | `SpiActivationProxyImpl` 可为 CarPlay 媒体源填入播放器 URI。`TransformCarplayToMedia.applyTrack` 复制文本、时间和封面，`applyPlayback` 另转状态 | `media-fpk` 约 +82947 区分停止页和曲目页，暂停仍可保留曲目。两个页面在 `.fpk-stage-small` 下都隐藏封面 |
| 车载音频接口 BAP | `native_bl` 按 MAIN 活动音源和有效播放器引用分流。原生 SPI 经 `TrackDataWatcher` 缓存首项，激活时重放。普通播放器经 `0xcb87c0` 检查状态和详情 | 两路均可输出 `CurrentStationInfo2` 三栏文字及 `PlayPosition` 的位置、时长。两个消息独立，换封面或改进度不要求换曲目 ID |

BAP 直连 SPI 的文字与时间入口在 `0xb6cbb0`、`0xb6e950`，普通播放器在 `0xb6bd40`、`0xb6ea68`。时间范围 0～65,534 秒，缺失或越界写 `0xffff`。文本各有 72 字节预算，含长度前缀。正文超过 71 字节时车机按 UTF-8 边界截短并加省略号（`0x970fb4`、`0x1cbddb0`）。这个限制属于 BAP，手机统一预截会损失另一条显示路径的文字。

项目默认启用[仪表导航与音乐混合显示](q4-navigation-music-mix.md)。[NavigationDisplay.nowPlaying](../app/src/main/java/io/github/shaonialife/carptocar/media/NavigationDisplay.kt) 有意将距离和转向放在标题，路名放在歌手，歌名放在专辑，图片取导航，进度和状态取音乐。此时仪表不显示原歌手、专辑和唱片封面符合当前设计。关闭该开关才是纯音乐模式。

## 值得改的地方

### 先处理已经到达的封面回执

[VirtualIap2Link.onCarBytes](../app/src/main/java/io/github/shaonialife/carptocar/airplay/VirtualIap2Link.kt) 先把字节交给引擎。`drainLocked` 先执行 `flushNowPlayingLocked`，随后才轮询引擎事件。`Iap2ArtworkSender.decorate` 换图时会替换当前 ID，`response` 随后按新 ID 过滤，导致本轮已入队的旧回执也可能被忽略。

12 月 11 日 `main_debug.log` 第 8175～8206 行及同期 RTSP 发包可相互核对。以下时间均为手机本地时间。

| 时间 | 应用和链路实际发生的事 |
| --- | --- |
| 19:23:49.095～.192 | 空文件 128 的尾片已入队，序号 247 获链路 ACK。此时仍待文件层回执 |
| .194～.198 | 先选 104 字节导航占位图 129，再忽略 128 的两字节回执，随后排入 CANCEL 128。日志没有打印被忽略的状态值 |
| .202～.665 | 129 首次准备 SETUP 后遇到背压，.665 才提交成功。RTSP 实际发出 CANCEL 和新 SETUP 分别在 .223 和 .669，序号 249、250 |
| .852 | 129 收到文件层成功回执。此例不能证明实际画面丢图 |

[Iap2LinkEngine.sendFileTransfer](../app/src/main/java/io/github/shaonialife/carptocar/iap2/Iap2LinkEngine.kt) 同时只允许一个文件包在途，取消也占这个位置。取消入队至新 SETUP 入队相隔 467 ms。**建议把周期或异步触发的媒体刷新移到本轮入站事件处理之后**，保留订阅即时响应、退订、死亡事件和发送前处理 START/PAUSE 的语义。这个改动只消除本地顺序问题，不加等待、重试或新定时器。无法保证每次都能省下 467 ms。

### 区分暂停、停止和媒体消失

- [MediaListenerService.refresh](../app/src/main/java/io/github/shaonialife/carptocar/media/MediaListenerService.kt) 优先选播放中的会话，否则取首个有元数据的会话。只保留 `playing` 布尔值。[NowPlayingMetadata](../app/src/main/java/io/github/shaonialife/carptocar/media/NowPlayingMetadata.kt) 把所有非播放值都发成 2。即使 Android 明确给出 [STATE_STOPPED](https://developer.android.com/reference/android/media/session/PlaybackState#STATE_STOPPED)，仍会变成暂停。`CarplayPlaybackStatus` 明确区分 0 和 2，普通媒体页有可见差异。
- [SessionController.buildNowPlaying](../app/src/main/java/io/github/shaonialife/carptocar/SessionController.kt) 在系统曲目和 CarLife 备用快照都不存在时，取决于本进程是否选过导航。从启动就只用音乐会返回 `null`，选过导航再切回音乐会返回“暂无音乐”。[NowPlayingUpdates.push](../app/src/main/java/io/github/shaonialife/carptocar/iap2/NowPlayingUpdates.kt) 直接跳过 `null`，也保留上次内容。Wi-Fi 空态常量仅在收到订阅且当时无媒体时发送，期间不会再次补发。
- 固件 `TrackData.anyPresent` 只看五项文本。`DevicePlayerAdapterImpl.createNonEmptyTrack` 在无文本、位置不大于零、封面 URL 为空时返回空曲目。`RudiTrackDataImpl` 仍发布一条无原曲字段的对象，能替换 `TrackDataWatcher` 的旧缓存。完全不发送则没有替换事件。

**建议只改纯音乐模式。** 有当前曲目时保留明确的停止和暂停区别。上一首已发、确认两个来源均无曲目时，发一次停止、空曲目字段、零时长和零位置，并通过现有文件通路清掉旧封面。可以去掉对“本进程是否选过导航”的依赖。暂停、图片加载中、暂时读不到会话或 CarLife 音频门关闭均不能单独证明曲目消失。导航模式要保留转向和占位图。

### 混合模式的转向文字会等下一次刷新

[NavigationNowPlaying.receive](../app/src/main/java/io/github/shaonialife/carptocar/media/NavigationNowPlaying.kt) 只写入状态。[NavigationState](../app/src/main/java/io/github/shaonialife/carptocar/media/NavigationDisplay.kt) 从本批第一条事件起合并 250 ms，在后续输入或读取时才尝试应用。没有安排合并到期时发布。没有其他媒体事件时，刷新依赖导航的 1 秒定时任务和 Wi-Fi 的 1 秒轮询，后者还随链路事件或约 200 ms 的节拍执行。这些触发可以重叠，等待时间不应简单相加。

复算 12 月 11 日同期导出和主日志，按时间、动作、转向和距离去重。RTSP 覆盖期内有 68 条 `action=1/2` 转向记录。以现有距离格式和转向文案生成预期标题，要求前一条标题不同，在同一链路段、下一条有记录的转向事件之前首次命中。61 条可配对，从手机记录输入到 RTSP 发出对应 `0x5001` 的中位数 583 ms，范围 48～1,058 ms，其中 5 条至少 1 秒。[输入日志](../app/src/main/java/io/github/shaonialife/carptocar/carlife/CarLifeHudObserver.kt)只在动作或转向改变时记录，因此会漏掉同向距离更新，输入也可能落在已开始的合并窗口中。未匹配的 7 条不能算丢包。此处不含车机处理、取图及仪表绘制时间。

若要压低默认模式下的可见时延，优先让**新转向**在现有合并窗口到期时通知刷新，同一批只发最新内容。保留原来的音乐进度频率，避免每个距离变化都唤醒发送。实际收益要用相同口径再测。

### 仅位置变化时只发位置

现有去重比较完整快照。每次位置变化都会调用 `Iap2NowPlaying.encode`，把名称、时长、状态、封面 ID 等全部重发。`dio_manager` 的 `0x276700–0x27672c` 见到字段 26 就登记待收文件，`0x1bcf24` 只对正在等待的 ID 去重，`0x1bda18–0x1bda44` 在成功后移除。手机又报相同 ID 却没有新文件，车机会重新登记。未见这会造成每秒重传图片、队列无限增长或投屏卡顿。

12 月 11 日 17:14:22～19:59:09，复算本机两份原始 RTSP 记录。解开 6,482 个发出的 `iAPSendMessage` 请求，按链路长度逐帧拆分，核对头、载荷校验及控制消息长度。以同步包划段，跨段不比较。记录来自 `1ac6bb1b249f-dirty`，不能精确还原当时未提交内容。当前源码仍有同样的全量编码和回执顺序。

| 统计项 | 结果 |
| --- | ---: |
| 完整 `0x5001` | 6,137 条，97～143 字节，共 718,063 字节 |
| 在请求第一个链路包中的 `0x5001` | 6,108 条，与[先前复审](q4-p3873-carplay-adaptation-review.md)一致。另 29 条跟在其他包后面 |
| 与同段上一条相比仅播放组字段 1 改变 | 4,034 条，65.73%，每条都带字段 26 |
| 上述消息改为 6 字节消息头、4 字节播放组头、8 字节位置参数 | 468,558 → 72,612 字节，减少 395,946 字节，占全部 `0x5001` 字节的 55.14% |

样本中的应用名全部为“导航”。数字是按相邻消息计算的理论值，仅计控制消息，不含 RTSP、链路头或文件，未扣除需要保留的订阅全量响应。**保留约 1 Hz 刷新、初订阅和重订阅全量快照，只有位置单独变化时改为 18 字节更新。** 仍以发送成功的完整逻辑快照做比较。不要简单在文件成功后把缓存里的 ID 改成空，否则可能额外触发一轮发送。这个优化不减少请求次数，绝对带宽收益小，主要价值是省去曲目处理和重复登记。

## 封面语义与低优先级边界

- **清空靠空文件。** 128 是手机约定的 ID。仅发 26=128 不会主动清图。协议库 `0x6f890`、`0x6ff28`、`0x6f9bc` 可接收零长度 SETUP 后的两字节单片，经 `iap2connectionmanager` 的 `0x8d6ec`、`0x8efc8` 转交，`dio_manager` 的 `0x1f4210–0x1f4230` 发布空 URI。普通无图分支已有此流程，[实车也有空文件成功回执](vehicle-tests/2026-11-08-q4-141059/CarPToCarL-log-20261108-141059.redacted-excerpt.txt#L129)。订阅空态常量只写 128，没有启动文件，不能单靠重发此常量清掉旧图。
- **导航占位图与无图要分开。** `dio_manager` 按像素预算处理后适配 500×500 目标框，轮流写 5 个 JPEG 文件，质量参数 80（`0x1f4288–0x1f44f4`、`0x257780`、`0x257918`）。传入的 PNG 透明通道不会保留到这个 JPEG 文件。仪表实际背景颜色不能从格式推定。[用户已确认透明图与三个空格在旧版 Q4 上可用](vehicle-tests/2026-11-09-night-handover/handover.md#L116)，保留这一选择。无需按车机目标框直接放大手机端 256 像素封面。
- **真实封面时延值得单独看。** [11 月 9 日四次传输](vehicle-tests/2026-11-09-q4-003324/events.sanitized.log#L734)中，19,834 字节图片从选取到文件成功为 3.151 秒，27,874 字节三次为 5.154、4.908、4.714 秒。实车协商 2,048 字节，扣除链路和文件头，每片最多 2,036 字节，分别要 10 和 14 片。发送端逐片等 ACK 是可见的串行开销。12 月 11 日的 63 次文件传输都是单片，不能外推到大图。没有足够证据直接放宽窗口或牺牲图片质量。
- **ID 上限及中断。** 129～255 共 127 次新分配，成功的相同内容能复用。用完后未命中缓存的新图会变成空文件，直到新链路。固件在成功后移除待收项，若以后需要轮转，优先只回收确认完成的 ID。协议库在 `0x6fef0–0x6ff48` 没有看到 CANCEL 清接收缓冲的分支，同 ID 再 SETUP 有复用旧对象并追加的路径（`0x70bac`、`0x6f818`、`0x6fbac`）。因此不要直接取模复用中途取消的多片 ID。现有样本未证实拼图或耗尽。
- **异常元数据。** [Android 允许负时长表示未知](https://developer.android.com/reference/android/media/MediaMetadata#METADATA_KEY_DURATION)。纯音乐映射只限制上界，`-1` 会被写成无符号 `0xffffffff`，导航和 CarLife 映射已经归零。另一个边界是极长的标签，若完整消息超过本次协商允许的 2,038 字节，`Iap2LinkEngine.sendControl` 会终止该 iAP2 链路。本批样本没有触发，未发现与断连的关联。没有依据增加通用截断、重试或断连恢复逻辑。

## 核验范围

[旧车测用户反馈](vehicle-tests/2026-11-08-q4-191143/analysis.md#L5)确认过歌曲封面，[随后确认播放进度修复](vehicle-tests/2026-11-08-q4-200557-201013/repair-notes.md#L16)。[12 月 10 日两种启动顺序](vehicle-tests/2026-12-10-q4-reconnect/analysis.md#L20)都见到 Wi-Fi 封面链路 ACK，CarPlay 先连的两轮没有成功的 CarLife 握手。链路 ACK、文件成功、界面显示是三个不同的验证点。后续两种启动顺序均应看纯音乐暂停、明确停止、退出最后一个播放器、切换至无封面歌曲，另看导航混合模式下切歌和重新订阅能否保留转向图及进度。

固件为 `MHI3_AS_AUASUV_P3873.3.3873` 目录 11。ELF 地址是各文件虚拟地址。镜像定位沿用[电话页审查的文件表](q4-p3873-instrument-phone.md)，另有 `opt_ivi_C5.img.swup` 内 `/iap2/bin/iap2connectionmanager` 起点 974246016、`/hmi/ui/app/asi-fpk-…e2c2dda607d818580db5.js` 起点 603320448、`media-fpk-…6dafa4c86aa506027a1b.js` 起点 605212800。`native_bl` 位于 `sys_root_C5.img.swup`。原始车测日志、身份、曲目内容和协议负载均未入库。
