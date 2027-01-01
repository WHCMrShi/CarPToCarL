package io.github.shaonialife.carptocar.input

/** Q4 的五字节绝对坐标和 DiPlay 的双槽报告。 */
object TouchReports {
    private const val SLOTS = 2
    private const val BYTES_PER_FINGER = 6

    data class Contact(
        val slot: Int,
        val xPixels: Int,
        val yPixels: Int,
        val down: Boolean,
    )

    enum class Format { SINGLE_ABSOLUTE, MULTI_SLOT }

    fun interface ContactSink {
        fun onContact(slot: Int, x: Int, y: Int, down: Boolean)
    }

    /** 按 HID 短项读取 Touch Screen 和 Finger Collection，避免将坐标上限中的字节误认成 Usage。 */
    fun formatFromDescriptor(descriptor: ByteArray): Format? {
        var page = 0
        var usage = 0
        var reportSize = 0
        var touchScreen = false
        var fingers = 0
        var pendingAxes = 0
        var axes = 0
        var index = 0
        while (index < descriptor.size) {
            val prefix = descriptor[index++].toInt() and 0xFF
            val length = when (val size = prefix and 3) {
                3 -> 4
                else -> size
            }
            if (index + length > descriptor.size) return null
            var value = 0
            for (offset in 0 until length) {
                value = value or ((descriptor[index++].toInt() and 0xFF) shl (8 * offset))
            }
            when (prefix and 0xFC) {
                0x04 -> page = value
                0x08 -> {
                    usage = value
                    // X/Y 可分别声明，也可共用一次 Report Count 2 的 Input。
                    if (page == 1 && usage == 0x30) pendingAxes = pendingAxes or 1
                    if (page == 1 && usage == 0x31) pendingAxes = pendingAxes or 2
                }
                0x74 -> reportSize = value
                0xA0 -> {
                    if (page == 0x0D && usage == 0x04 && value == 1) touchScreen = true
                    if (touchScreen && page == 0x0D && usage == 0x22) fingers++
                }
                0x80 -> {
                    // Generic Desktop 的 X/Y 必须为绝对坐标输入。
                    if (reportSize == 16 && (value and 5) == 0) axes = axes or pendingAxes
                }
            }
            // 局部 Usage 在每个 Main 项之后失效。
            if ((prefix and 0x0C) == 0) {
                usage = 0
                pendingAxes = 0
            }
        }
        if (axes != 3) return null
        return when (fingers) {
            1 -> Format.SINGLE_ABSOLUTE
            SLOTS -> Format.MULTI_SLOT
            else -> null
        }
    }

    /** format 为空仅用于没有描述符的设备。整份报告校验通过才投递，不分配触点集合。 */
    fun visit(report: ByteArray, format: Format?, sink: ContactSink): Boolean {
        when {
            report.size == 5 && format != Format.MULTI_SLOT -> {
                // Digitizers Touch (0x33) 占低一位，随后是 X、Y 两个小端无符号数。
                sink.onContact(0, readU16Le(report, 1), readU16Le(report, 3), report[0].toInt() and 1 != 0)
            }
            report.size >= SLOTS * BYTES_PER_FINGER && format != Format.SINGLE_ABSOLUTE -> {
                for (slot in 0 until SLOTS) {
                    val offset = slot * BYTES_PER_FINGER
                    sink.onContact(
                        slot,
                        readU16Le(report, offset + 2),
                        readU16Le(report, offset + 4),
                        report[offset + 1].toInt() == 1,
                    )
                }
            }
            else -> return false
        }
        return true
    }

    private fun readU16Le(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or ((source[offset + 1].toInt() and 0xFF) shl 8)
}
