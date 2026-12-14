package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.Q4HeadUnit
import io.github.shaonialife.carptocar.bt.TargetDevicePrefs

/**
 * CarLife 车机端（HU）协议常量与小工具。
 *
 * 协议细节来自 2026-10-23 实机验证（见 docs/carlife-hijack-findings.md）：
 * 手机端（MD）监听 7 个 TCP 端口，车机端主动连接；控制通道 8 字节头，
 * 其余通道 12 字节头；protobuf 手写编码，不引入 protobuf 运行时。
 */
internal object CarLifeProtocol {

    // ---- 端口 ----
    const val PORT_CMD = 7240
    const val PORT_VIDEO = 8240
    const val PORT_MEDIA = 9240
    const val PORT_TTS = 9241
    const val PORT_VR = 9242
    const val PORT_TOUCH = 9340
    const val PORT_DATA = 9440

    // ---- 消息 ID ----
    const val HU_PROTOCOL_VERSION = 98305
    const val MD_VERSION_MATCH = 65538
    const val MD_CONNECT_EXCEPTION = 0x10037
    const val HU_STATISTICS = 98343
    const val MD_INFO = 65540
    const val HU_INFO = 98307
    const val HU_AUTHEN_ACK = 98380
    const val HU_VIDEO_ENC_INIT = 98311
    const val VIDEO_ENC_START = 98313

    /**
     * 帧率变更请求 / 确认（`VIDEO_ENCODER_FRAME_RATE_CHANGE`）。
     *
     * 命令号来自手机包 `com.baidu.carlife.core.CommonParams` 的常量表：
     *  - MSG_CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE      = 98316
     *  - MSG_CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE = 65549
     *  - MSG_CMD_VIDEO_ENCODER_PAUSE = 98314 / RESET = 98315 / START = 98313
     *
     * 载荷是 `CarlifeVideoFrameRateProto.CarlifeVideoFrameRate`（field1 = frameRate）。
     * 98311 里自带的 fps 字段引擎**只回显不生效**，真正的帧率通道是这条。
     */
    const val HU_VIDEO_FRAME_RATE = 98316
    const val MD_VIDEO_FRAME_RATE_DONE = 65549

    /** 视频编码器暂停 / 复位（保留常量，便于排查，不要用来改帧率）。 */
    const val HU_VIDEO_ENC_PAUSE = 98314
    const val HU_VIDEO_ENC_RESET = 98315

    /**
     * 帧率变更命令候选 id。
     *
     * 字节码铁证（2026-10-24 第四轮逆向）：`Recorder.changeFrameRate` 的范围判定是
     * `clamp(frame, 3, 60)`（const/16 #3 / const/16 #60），**不是旧结论的 3~30**。
     * 所以这里把上限修正为 60——98316 直接发 60 是合法且会被引擎采纳的。
     */
    val FRAME_RATE_PROBE_IDS = intArrayOf(HU_VIDEO_FRAME_RATE)

    /** 手机端引擎的硬上限（字节码实证 `Recorder.changeFrameRate` 判 3..60）。 */
    const val FRAME_RATE_MAX = 60
    const val MD_VIDEO_ENC_INIT = 65544
    const val VIDEO_ENC_DONE = 65551
    const val HU_FEATURE_CONFIG = 98386
    const val MD_FEATURE_CONFIG = 65617
    const val MD_MODULE_STATUS = 65574
    const val HU_MODULE_CONTROL = 98344

    /** 手机通知车机开始语音唤醒录音（0x10022），不是 98386 的确认。 */
    const val MD_MIC_RECORD_WAKEUP_START = 65570

    /**
     * 手机端主动推送的媒体信息（歌名/歌手/专辑/封面/时长）。
     *
     * 命令号来自 `com.baidu.carlife.core.CommonParams.MSG_CMD_MEDIA_INFO = 0x00010035`，
     * 载荷是 `CarlifeMediaInfoListProto.CarlifeMediaInfoList`（见车机端参考实现
     * CTranRecvPackageProcess.cpp 的 0x10035 分支）。方向 MD→HU：手机 CarLife 内置
     * 播放器开始播放音乐时，由 `sendMusicInfoToVehicle` 主动推给车机。
     */
    const val MD_MEDIA_INFO = 65589

    /** 手机端媒体进度条（`MSG_CMD_MEDIA_PROGRESS_BAR = 0x00010036`，载荷 u32 progressBar）。 */
    const val MD_MEDIA_PROGRESS = 65590

    /** 电话及常规状态广播、车辆数据能力查询和启停请求，按命令长度静默跳过。 */
    fun isIgnoredCommand(id: Int): Boolean =
        id in 0x10014..0x10018 || id == 0x1001B || id == 0x10031 || id in 0x10033..0x10034

    // ---- 触控（9340 / Touch 通道，**控制帧格式** 8B 头）----
    //
    // 消息 ID 以 **HU 端官方 SDK** 为准（.tools/carlife-ref 的
    // CarLife-Android-Vehicle/src/com/baidu/carlifevehicle/CommonParams.java）：
    //
    //   0x68001 MSG_TOUCH_ACTION        复合动作（CarlifeTouchAction{action,x,y,…}）
    //   0x68002 MSG_TOUCH_ACTION_DOWN   单点（CarlifeTouchSinglePoint{x,y}）
    //   0x68003 MSG_TOUCH_ACTION_UP     单点
    //   0x68004 MSG_TOUCH_ACTION_MOVE   单点
    //   0x68005 SINGLE_CLICK · 0x68006 DOUBLE_CLICK · 0x68007 LONG_PRESS
    //   0x68008 CAR_HARD_KEY_CODE · 0x6800A ACTION_BEGIN · 0x6800D 复合（MD 端）
    //
    // **踩过的坑（2026-10-25）**：这里曾按「0x68001 DOWN / 0x68002 MOVE / 0x68003 UP」
    // 连号推断，结果整条手势全错位——`0x68002` 其实是 UP、`0x68003` 才是 UP 的邻居
    // 0x68003 同样是 UP（MOVE 在 0x68004）。于是车机端每次拖动变成：
    //   0x68001（复合动作，action 缺省=按下）→ 0x68002（=抬起！）→ …
    // 手指刚动第一下引擎就收到「抬起」，手势立刻结束，只剩原地一次点击。
    // 表现正是「能点、点得准，但拖不动、列表不跟手」。坐标映射一直是对的，别再去调缩放。
    const val TOUCH_ACTION = 425985 // 0x68001 复合动作：负载带原始动作码，双指手势走这里
    const val TOUCH_DOWN = 425986 // 0x68002
    const val TOUCH_UP = 425987 // 0x68003
    const val TOUCH_MOVE = 425988 // 0x68004

    /**
     * [TOUCH_ACTION] 负载里的动作码——就是 Android `MotionEvent` 的动作码，
     * 指针索引放在高字节（`action or (index shl 8)`），与官方 HU SDK
     * 「新触摸方式」`sendAction(event.getX(), event.getY(), event.getAction())` 一致。
     *
     * 为什么双指必须走这条路：单点消息（0x68002/3/4）的负载是
     * `CarlifeTouchSinglePoint{x,y}`，**没有指针概念**，第二根手指无从表达——
     * 旧实现直接把 slot 1 丢掉，双指缩放自然按不出来。
     */
    object TouchAction {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
        const val POINTER_INDEX_SHIFT = 8

        /** 给动作码带上指针索引（槽 0 → 手指 0，槽 1 → 手指 1）。 */
        fun withPointer(
            base: Int,
            pointerIndex: Int,
        ): Int = base or (pointerIndex shl POINTER_INDEX_SHIFT)
    }

    // 车机硬键经 9340 触摸通道发送，载荷为 CarlifeCarHardKeyCode 的 field 1（keycode）。
    const val TOUCH_CAR_HARD_KEY_CODE = 425992 // 0x00068008

    object HardKey {
        const val MEDIA_START = 0x1F
        const val MEDIA_STOP = 0x20
        /** 起语音识别。 */
        const val VR_START = 0x21

        /** 停语音识别。 */
        const val VR_STOP = 0x22
    }

    const val HEARTBEAT = 131074
    const val HU_PAUSE_MEDIA = 98318

    /** CONNECT_TYPE：5 = Wi-Fi 局域网 */
    const val CONNECT_TYPE_WIFI = 5

    // ---- 音频（9240 媒体 / 9241 TTS）----
    //
    // 音频通道是**裸字节流**，不走控制通道的 8B 头，也不走视频的 [len][seq][type]：
    // 每包 = 12B 包头 + 负载（手机端 PCMPackageHead 逐字节写死）：
    //   [0..3] 负载长度 BE | [4..7] 时间戳 ms BE | [8..11] 包类型 BE
    // 包类型来自 AudioUtil.EMusicPackageType：INIT=0x30001（负载是 CarlifeMusicInit
    // 原型，宣告采样率/声道/位深），NORMAL=0x30006（负载是裸 PCM）。
    //
    // 0x30002 / 0x30003 是**长度 0 的开停信号**（2026-10-26 从真机日志反推，见 docs/audio-call-issues.md）：
    //   0x30002 出现后立刻来首帧 PCM（10:03:16、10:24:19 两次）；
    //   0x30003 出现后引擎音频归零（10:21:13、10:31:50 两次，均为来电期间）。
    // 语义按「开始 / 停止」处理，再往上叠一层兜底（停止后仍收 PCM 照常转发，不靠它裁决）。
    const val AUDIO_HEAD_LEN = 12
    const val MUSIC_PKG_INIT = 0x30001
    const val MUSIC_PKG_START = 0x30002
    const val MUSIC_PKG_STOP = 0x30003
    const val MUSIC_PKG_NORMAL = 0x30006

    // ---- TTS（9241 端口）：导航播报 / 语音提示 ----
    //
    // 关键：**这条通道才是导航声音的来源**，与媒体通道（9240 / 0x3xxxx）完全独立。
    // 2026-10-27 真机日志（WinPlay 测试台）实测：
    //   0x40001 长度 7    → 格式宣告（CarlifeMusicInit 同构）
    //   0x40002 长度 0    → 开始
    //   0x40003 长度 1280 → **裸 PCM（导航播报数据）**
    // 编号与媒体通道**不对应**（媒体数据包是 0x30006，TTS 却在 0x40003 上带负载），
    // 所以这里不照搬编号做枚举，只认两条铁律：**有负载就是 PCM，长度 0 就是开停信号**。
    // 旧实现把 0x4xxxx 全丢进「暂不处理」，症状正是「音乐有声、地图导航没声」。
    const val TTS_PKG_INIT = 0x40001

    /** TTS 未宣告格式时的兜底采样率（导航播报常见 16k 单声道，AudioSender 会重采样到 48k）。 */
    const val TTS_DEFAULT_RATE = 16_000

    // ---- 帧格式 ----

    /** 控制与触摸通道（Channel 1 / 6）：[u16 len][u16 reserved][u32 service_type] */
    fun packCommand(serviceType: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        writeU16(out, 0, payload.size)
        writeU16(out, 2, 0)
        writeU32(out, 4, serviceType)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    /** 数据通道（非 Channel 1）：[u32 len][u32 seq][u32 service_type] */
    fun packStream(seq: Int, serviceType: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(12 + payload.size)
        writeU32(out, 0, payload.size)
        writeU32(out, 4, seq)
        writeU32(out, 8, serviceType)
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    // ---- protobuf 手写编码 ----

    fun pbVarint(field: Int, value: Int): ByteArray = tagBytes(field, 0) + varintBytes(value.toLong())

    fun pbString(field: Int, value: String): ByteArray = pbBytes(field, value.toByteArray(Charsets.UTF_8))

    fun pbBytes(field: Int, value: ByteArray): ByteArray = tagBytes(field, 2) + varintBytes(value.size.toLong()) + value

    /** 字段号达到 16 时，protobuf 的 tag 也要按多字节 varint 写入。 */
    private fun tagBytes(
        field: Int,
        wire: Int,
    ): ByteArray = varintBytes((field.toLong() shl 3) or wire.toLong())

    private fun varintBytes(input: Long): ByteArray {
        var value = input
        val out = ArrayList<Byte>(8)
        while (true) {
            val low = (value and 0x7F).toInt()
            value = value ushr 7
            if (value == 0L) {
                out.add(low.toByte())
                return out.toByteArray()
            }
            out.add((low or 0x80).toByte())
        }
    }

    // ---- 载荷构造 ----

    /**
     * 协议版本 **3.0**，不是 4.0。
     *
     * MD 端 `updateVehicleVersion()`：`major==4` 或 `(3,2)` 会置「新车机版本」，
     * 从而走 RSA/AES 加密鉴权且永不下发 65611，会话静默挂死；而手机支持列表是
     * {1.0, 2.0, 3.0, 4.0}，发 3.0 既 match=1 又走老版明文路径。
     */
    fun protocolVersion(): ByteArray = pbVarint(1, 3) + pbVarint(2, 0)

    fun statisticsInfo(connectCount: Int, connectTimeMs: Int): ByteArray =
        pbString(1, "12345678") + // cuid
            pbString(2, "4.0.0") + // versionName
            pbVarint(3, 16) + // versionCode
            pbString(4, "20029999") + // channel
            pbVarint(5, connectCount) +
            pbVarint(6, 1) +
            pbVarint(7, connectTimeMs)

    /** 仅接受所选车机的地址。设备名不可读时，选择器会用地址作显示占位。 */
    internal class HuBluetooth private constructor(val address: String, val name: String?) {
        companion object {
            private val mac = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

            fun from(target: TargetDevicePrefs.Target?): HuBluetooth? {
                if (target == null) return null
                val address = target.address.trim().uppercase()
                if (!mac.matches(address) || address == "00:00:00:00:00:00" ||
                    address == "FF:FF:FF:FF:FF:FF" || address == "02:00:00:00:00:00"
                ) return null
                val name = target.name.trim().takeIf {
                    it.isNotEmpty() && !it.equals(address, ignoreCase = true) && '\u0000' !in it
                }
                return HuBluetooth(address, name)
            }
        }
    }

    /**
     * 车机设备信息。字段号必须与官方车机版 `CarlifeDeviceInfoProto` 一致：
     * 1 os, 2 board, 3 bootloader, 4 brand, 5 cpuAbi, 6 cpuAbi2, 7 device, 8 display…
     * 早期按猜测把字符串写进 sdkInt 等整型位，对端 protobuf 解析抛异常后静默断链。
     */
    fun deviceInfo(bluetooth: HuBluetooth? = null): ByteArray =
        pbString(1, "Android") +
            pbString(2, "msm8998") +
            pbString(3, "unknown") +
            pbString(4, "baidu") +
            pbString(5, "arm64-v8a") +
            pbString(6, "arm64-v8a") +
            pbString(7, "CarLifeVehicle") +
            pbString(8, Q4HeadUnit.display) +
            pbString(13, Q4HeadUnit.MANUFACTURER) +
            pbString(14, Q4HeadUnit.MODEL) +
            // OPPO 引擎的 23 是 btaddress，24 是 carlifeversion。蓝牙名称在特征配置里。
            (bluetooth?.let { pbString(23, it.address) } ?: ByteArray(0))

    /**
     * 每多少个 P 帧插一个 I 帧。
     *
     * 原值 300 = 20fps 下 **15 秒才一个 I 帧**：车机端一旦丢包/花屏要熬 15 秒才自愈，
     * 且 I 帧稀少意味着长时间没有完整画面重建。改成 20（=1 秒）后：
     *  - 车机端花屏 1 秒内自愈；
     *  - 每秒都有完整帧，平均码率随之上升（I 帧远大于 P 帧），1080p 下的块效应明显减轻。
     */
    const val I_FRAME_INTERVAL_DEFAULT = 20
    const val USE_MOBILE_MIC = 1 // 百度 CarLife 接入指南 V2.1.1 §10.5.3.3

    /**
     * 特征配置：CONNECT_TYPE + I 帧间隔 + 分辨率直通 + 歌词支持 + 手机麦克风。
     *
     * 2026-10-25 逆向 `FeatureConfigManager.excute()`（手机引擎）实证两条关键开关：
     *  - `DISABLE_RESOLUTION_OPTION = 1` → `Recorder.useVehicleResolution = true`：
     *    引擎不再按宽度把 98311 上报的车机分辨率分档（1412 会被压成 1280×720），
     *    而是直接用 `mVehiclWidth × mVehiclHigh`（即 98311 的真实宽高）编码，
     *    **21:9 车机不再被横向拉伸**。
     *  - `MEDIA_LYRIC_SUPPORT = 1` → 引擎 dispatch `carlife_other_media_lyric_support`，
     *    开启歌词支持。
     */
    fun featureConfig(
        connectType: Int = CONNECT_TYPE_WIFI,
        iFrameInterval: Int = I_FRAME_INTERVAL_DEFAULT,
        useVehicleResolution: Boolean = true,
        mediaLyricSupport: Boolean = true,
        bluetooth: HuBluetooth? = null,
    ): ByteArray {
        val items = ArrayList<ByteArray>()
        items += pbString(1, "I_FRAME_INTERVAL") + pbVarint(2, iFrameInterval)
        items += pbString(1, "CONNECT_TYPE") + pbVarint(2, connectType)
        items += pbString(1, "DISABLE_RESOLUTION_OPTION") + pbVarint(2, if (useVehicleResolution) 1 else 0)
        items += pbString(1, "MEDIA_LYRIC_SUPPORT") + pbVarint(2, if (mediaLyricSupport) 1 else 0)
        items += pbString(1, "VOICE_MIC") + pbVarint(2, USE_MOBILE_MIC)
        var list = ByteArray(0)
        for (item in items) list += pbBytes(2, item)
        val cnt = items.size
        // huBtAudioSupport 保持关闭。huBtName 和 huBtMac 是列表外字段，不计入 cnt。
        val config = pbVarint(1, cnt) + list + pbVarint(3, 0)
        if (bluetooth == null) return config
        val name = bluetooth.name?.let { pbString(4, it) } ?: ByteArray(0)
        return config + name + pbString(5, bluetooth.address)
    }

    /**
     * 车机 → 手机的编码参数申请（98311）。
     *
     * 8.8.5 的 `CarlifeVideoEncoderInfo` 比旧版 proto 多 6 个字段（逆向 `writeTo` 实证）：
     * ```
     * 1 width  int32 | 2 height int32 | 3 frameRate int32
     * 4 saveAreaWidth int32 | 5 saveAreaHeight int32 | 6 saveAreaX int32 | 7 saveAreaY int32
     * 8 drawUIOutsideSafeArea bool | 9 needAdapterScreen bool
     * ```
     * 这些不是装饰：`MediaFormatUtils.setVendorEncoderParams` 会把它们打包进
     * `dispatcherAction("carlife_encode_format", map)` 交给**厂商适配层（荣耀 mix 模块）**，
     * 由厂商层决定最终 `MediaFormat` 的 width/height（返回非 null 时覆盖引擎自己算的值）。
     * 所以只发 width/height 时，厂商层拿不到「车机真实画布 / 安全区 / 是否需适配」，
     * 会按自己的规则回 1280×720 → 21:9 车机被横向拉伸（2026-10-25 实测）。
     *
     * @param needAdapterScreen 车机画面比例与编码比例不一致时请引擎做适配（等比，不拉伸）
     * @param saveArea 车机安全区 [宽, 高, x, y]；null 表示不声明
     */
    fun videoEncoderInfo(
        width: Int,
        height: Int,
        fps: Int,
        needAdapterScreen: Boolean = false,
        saveArea: IntArray? = null,
        drawUIOutsideSafeArea: Boolean = false,
    ): ByteArray {
        var out = pbVarint(1, width) + pbVarint(2, height) + pbVarint(3, fps)
        if (saveArea != null && saveArea.size == 4) {
            out += pbVarint(4, saveArea[0]) +
                pbVarint(5, saveArea[1]) +
                pbVarint(6, saveArea[2]) +
                pbVarint(7, saveArea[3])
        }
        if (drawUIOutsideSafeArea) out += pbVarint(8, 1)
        if (needAdapterScreen) out += pbVarint(9, 1)
        return out
    }

    /** `CarlifeVideoFrameRate{frameRate = 1}`。 */
    fun videoFrameRate(fps: Int): ByteArray = pbVarint(1, fps)

    /** 自动模块控制不应启动/停止用户导航：NAVI=2、EDOG=8 的 0 是空闲，不是禁用。
     * 其余模块保留原策略：有任一零状态时才对本批非导航模块回复 1。
     */
    internal fun automaticModuleControlIds(modules: List<Pair<Int, Int>>): List<Int> {
        val eligible = modules.filter { it.first != 2 && it.first != 8 }
        return if (eligible.any { it.second == 0 }) eligible.map { it.first } else emptyList()
    }

    /** 模块状态列表回复：把每个模块状态置 1（开启）。 */
    fun moduleControl(moduleIds: List<Int>): ByteArray {
        var out = pbVarint(1, moduleIds.size)
        for (id in moduleIds) {
            out += pbBytes(2, pbVarint(1, id) + pbVarint(2, 1))
        }
        return out
    }

    /** 车机硬键：`CarlifeCarHardKeyCode{ keycode = 1 }`（键值见 [HardKey]）。 */
    fun carHardKeyCode(keycode: Int): ByteArray = pbVarint(1, keycode)

    /**
     * 单点触控负载 `CarlifeTouchSinglePoint{x=1, y=2}`（proto 里只有这两个字段）。
     * 注意动作不在负载里——DOWN/MOVE/UP 分别用 [TOUCH_DOWN]/[TOUCH_MOVE]/[TOUCH_UP]。
     */
    fun touchPoint(
        x: Int,
        y: Int,
    ): ByteArray = pbVarint(1, x) + pbVarint(2, y)

    /**
     * 复合动作负载 `CarlifeTouchAction{action=1, x=2, y=3}`。
     *
     * `action` 是**原始 MotionEvent 动作码**，指针索引用 Android 的高字节约定：
     * 第二根手指按下 = `ACTION_POINTER_DOWN or (1 shl 8)` = 261，抬起 = 262。
     * 这是官方 HU SDK「新触摸方式」（`TouchListenerManager.sendAction`）的用法，
     * 也是这条通道里**唯一能表达「哪根手指」**的地方——单点消息（0x68002/3/4）
     * 的负载只有 x/y，多点手势靠它无从表达，这正是「双指按不出来」的根因。
     */
    fun touchAction(
        action: Int,
        x: Int,
        y: Int,
    ): ByteArray = pbVarint(1, action) + pbVarint(2, x) + pbVarint(3, y)

    /** 解析 65574 模块状态列表，返回 (moduleId, status) 列表。 */
    fun parseModuleStatus(payload: ByteArray): List<Pair<Int, Int>> {
        val result = ArrayList<Pair<Int, Int>>()
        var index = 0
        // 手写解析必须自己守边界：这个包来自车机引擎（重启/拼包异常时会截断），
        // 越界异常会冒到 CarLifeHuClient.workerLoop 的 catch → finally 直接 stop()，
        // 也就是「一个畸形包把整条 CarLife 连接（cmd/视频/音频）全部拆掉重来」。
        try {
            while (index < payload.size) {
                val tag = payload[index].toInt() and 0xFF
                index++
                if (tag == 0x08) {
                    // cnt，跳过
                    while (index < payload.size && (payload[index].toInt() and 0x80) != 0) index++
                    index++
                } else if (tag == 0x12) {
                    if (index >= payload.size) break
                    val length = payload[index].toInt() and 0xFF
                    index++
                    val end = (index + length).coerceAtMost(payload.size)
                    var moduleId = 0
                    var status = 0
                    var cursor = index
                    while (cursor < end) {
                        val subTag = payload[cursor].toInt() and 0xFF
                        cursor++
                        when (subTag) {
                            0x08 -> {
                                if (cursor >= end) break
                                moduleId = payload[cursor].toInt() and 0xFF
                            }

                            0x10 -> {
                                if (cursor >= end) break
                                status = payload[cursor].toInt() and 0xFF
                            }

                            else -> break
                        }
                        cursor++
                    }
                    result += moduleId to status
                    index = end
                } else {
                    break
                }
            }
        } catch (_: RuntimeException) {
            // 截断/畸形包：返回已解析出来的部分，绝不把异常交给上层（见上）。
        }
        return result
    }

    /**
     * 解析 `CarlifeMediaInfoList`（0x10035 的载荷）为媒体信息列表。
     *
     * proto 定义（CarlifeMediaInfoListProto.java）：
     *   CarlifeMediaInfoList { required int32 cnt = 1; repeated CarlifeMediaInfo mediaInfo = 2; }
     *   CarlifeMediaInfo     { required string source=1; required string song=2;
     *                          required string artist=3; required string album=4;
     *                          required bytes albumArt=5; required int32 duration=6;
     *                          required int32 playlistNum=7; required string songId=8;
     *                          required int32 mode=9; }
     *
     * 手写 wire 解析（不引 protobuf 运行时）：
     *   field 1 (cnt)      → tag 0x08 (varint)
     *   field 2 (mediaInfo)→ tag 0x12 (length-delimited，内嵌完整 CarlifeMediaInfo 子消息)
     */
    fun parseMediaInfoList(payload: ByteArray, log: (String) -> Unit = {}): List<CarLifeMediaInfo> = CarLifeMediaProtocol.parseMedia(payload, log)

    private fun readVarint(
        payload: ByteArray,
        index: Int,
    ): Int {
        var result = 0
        var shift = 0
        var i = index
        while (i < payload.size && shift < 35) {
            val b = payload[i].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            i++
            if (b and 0x80 == 0) break
            shift += 7
        }
        return result
    }

    private fun varintLen(
        payload: ByteArray,
        index: Int,
    ): Int {
        var len = 0
        var i = index
        while (i < payload.size && len < 5) {
            len++
            if (payload[i].toInt() and 0x80 == 0) break
            i++
        }
        return len
    }

    private fun skipVarint(
        payload: ByteArray,
        index: Int,
    ): Int = index + varintLen(payload, index)

    private fun writeU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }
}

/** CarLife 车机侧收到的一条媒体信息（0x10035 载荷的单个元素）。 */
data class CarLifeMediaInfo(
    val source: String,
    val song: String,
    val artist: String,
    val album: String,
    val albumArt: ByteArray?,
    val duration: Int,
    val playlistNum: Int,
    val songId: String,
    val mode: Int,
)
