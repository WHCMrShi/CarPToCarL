package io.github.shaonialife.carptocar.input

/** 每条事件连接独享，/info 替换描述符时失效。 */
internal class HidReportProfiles {
    class Profile(val descriptor: ByteArray?) {
        val keys = descriptor?.let(ConsumerKeys::parseDescriptor)
        val touch = if (keys == null) descriptor?.let(TouchReports::formatFromDescriptor) else null

        fun dispatchTouch(report: ByteArray, sink: TouchReports.ContactSink): Boolean {
            // 已声明的其他设备即使长度碰巧匹配，也不能投递触点。
            if (descriptor != null && touch == null) return false
            return TouchReports.visit(report, touch, sink)
        }

        fun consumerUsage(report: ByteArray): Int? {
            if (report.isEmpty()) return null
            val value = report[0].toInt() and 0xFF
            if (descriptor != null) return keys?.usageFor(value)
            // 仅在缺少描述符且收到单字节时沿用 Usage ID 直读。
            return value.takeIf { report.size == 1 && it != 0 }
        }
    }

    private val profiles = HashMap<String, Profile>()
    private val unknown = Profile(null)
    private var voicePressed = false
    private var voiceDevice: String? = null

    /** 缺描述符的设备共用 unknown，按事件连接和原始 uuid 配对，不能按 Profile 实例配对。 */
    fun pressVoice(uuid: String?): Boolean {
        if (voicePressed && voiceDevice != uuid) return false
        voiceDevice = uuid
        voicePressed = true
        return true
    }

    /** 只在当前报告没有按下的 Consumer usage 时调用。原始报告仅单字节零表示松开。 */
    fun releaseVoice(uuid: String?, profile: Profile, report: ByteArray): Boolean {
        if (!voicePressed || voiceDevice != uuid) return false
        if (profile.keys == null && (profile.descriptor != null || report.size != 1 || report[0].toInt() != 0)) return false
        voicePressed = false
        voiceDevice = null
        return true
    }

    fun get(uuid: String?, descriptor: ByteArray?): Profile {
        if (descriptor == null || descriptor.isEmpty()) return unknown
        if (uuid == null) return Profile(descriptor)
        val cached = profiles[uuid]
        if (cached != null && cached.descriptor === descriptor) return cached
        return Profile(descriptor).also { profiles[uuid] = it }
    }
}
