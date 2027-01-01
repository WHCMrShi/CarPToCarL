package io.github.shaonialife.carptocar.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触摸报文格式判定（按设备 HID 描述符，不按车机型号/uuid 写死）。
 *
 * 两类设备实测：
 *  - 奥迪 MIB3 eso_touchScreen：单指 5 字节 [Touch][X u16LE][Y u16LE]，描述符 62B
 *  - DiPlay 测试台 Touchscreen：双槽 12 字节，描述符含两个 Finger Collection
 */
internal object TouchDescriptors {
    /** 奥迪触摸屏描述符（Digitizer 页，单指，X/Y 16bit）。 */
    val audi =
        byteArrayOf(
            0x05,
            0x0d,
            0x09,
            0x04,
            0xa1.toByte(),
            0x01,
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x05,
            0x0d,
            0x09,
            0x33,
            0x15,
            0x00,
            0x25,
            0x01,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x75,
            0x07,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x01,
            0x05,
            0x01,
            0x09,
            0x30,
            0x15,
            0x00,
            0x26,
            0x84.toByte(),
            0x05,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x09,
            0x31,
            0x15,
            0x00,
            0x26,
            0x8e.toByte(),
            0x02,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            0xc0.toByte(),
        )

    /** DiPlay 双指描述符（两个 Finger Collection）。 */
    val diplay =
        byteArrayOf(
            0x05,
            0x0d,
            0x09,
            0x04,
            0xa1.toByte(),
            0x01,
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x09,
            0x38,
            0x75,
            0x08,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x15,
            0x00,
            0x25,
            0x01,
            0x09,
            0x33,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x95.toByte(),
            0x07,
            0x81.toByte(),
            0x03,
            0x05,
            0x01,
            0x26,
            0x84.toByte(),
            0x05,
            0x09,
            0x30,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x26,
            0x8e.toByte(),
            0x02,
            0x09,
            0x31,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            // 第二个手指 Collection
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x09,
            0x38,
            0x75,
            0x08,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x15,
            0x00,
            0x25,
            0x01,
            0x09,
            0x33,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x95.toByte(),
            0x07,
            0x81.toByte(),
            0x03,
            0x05,
            0x01,
            0x26,
            0x84.toByte(),
            0x05,
            0x09,
            0x30,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x26,
            0x8e.toByte(),
            0x02,
            0x09,
            0x31,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            0xc0.toByte(),
        )
}

class TouchReportsTest {
    @Test
    fun audiSingleTouchDescriptorDetected() {
        assertEquals(
            TouchReports.Format.SINGLE_ABSOLUTE,
            TouchReports.formatFromDescriptor(TouchDescriptors.audi),
        )
    }

    @Test
    fun diplayMultitouchDescriptorDetected() {
        assertEquals(
            TouchReports.Format.MULTI_SLOT,
            TouchReports.formatFromDescriptor(TouchDescriptors.diplay),
        )
    }

    @Test
    fun nonDigitizerDescriptorIsNotTouch() {
        // Consumer Control（媒体键）不是触摸设备
        val consumer =
            byteArrayOf(
                0x05,
                0x0c,
                0x09,
                0x01,
                0xa1.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x08,
                0x05,
                0x0c,
                0x0a,
                0xb0.toByte(),
                0x00,
                0x75,
                0x08,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x00,
                0xc0.toByte(),
            )
        assertNull(TouchReports.formatFromDescriptor(consumer))
        // 数字化仪上的其他应用（如触控板）也可能声明 16 位 X/Y。
        val touchPad = TouchDescriptors.audi.copyOf().also { it[3] = 5 }
        assertNull(TouchReports.formatFromDescriptor(touchPad))
    }

    @Test
    fun xAndYMayShareAnInputItem() {
        val descriptor = TouchDescriptors.audi.copyOf(36) +
            byteArrayOf(9, 0x31, 0x75, 16, 0x95.toByte(), 2, 0x81.toByte(), 2, 0xC0.toByte(), 0xC0.toByte())
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, TouchReports.formatFromDescriptor(descriptor))
    }

    @Test
    fun coordinateMaximumDoesNotCountAsAnotherFinger() {
        val descriptor = TouchDescriptors.audi.copyOf()
        descriptor[39] = 0x09
        descriptor[40] = 0x22
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, TouchReports.formatFromDescriptor(descriptor))
    }

    @Test
    fun audiSingleTouchReportsKeepPressMoveAndSamePositionRelease() {
        val profile = HidReportProfiles().get("touch", TouchDescriptors.audi)
        val contacts = mutableListOf<TouchReports.Contact>()
        val sink = TouchReports.ContactSink { slot, x, y, down -> contacts.add(TouchReports.Contact(slot, x, y, down)) }
        assertTrue(profile.dispatchTouch(byteArrayOf(1, 0, 2, 0, 1), sink))
        assertTrue(profile.dispatchTouch(byteArrayOf(1, 0x83.toByte(), 5, 0x8D.toByte(), 2), sink))
        assertTrue(profile.dispatchTouch(byteArrayOf(0, 0x83.toByte(), 5, 0x8D.toByte(), 2), sink))
        assertEquals(
            listOf(
                TouchReports.Contact(0, 512, 256, true),
                TouchReports.Contact(0, 1411, 653, true),
                TouchReports.Contact(0, 1411, 653, false),
            ),
            contacts,
        )
    }

    @Test
    fun diplayMultiSlotReportParses() {
        val profile = HidReportProfiles().get("touch", TouchDescriptors.diplay)
        val report = byteArrayOf(0, 1, 100, 0, 200.toByte(), 0, 1, 0, 0, 0, 0, 0)
        val contacts = mutableListOf<TouchReports.Contact>()
        assertTrue(profile.dispatchTouch(report) { slot, x, y, down -> contacts.add(TouchReports.Contact(slot, x, y, down)) })
        assertEquals(
            listOf(TouchReports.Contact(0, 100, 200, true), TouchReports.Contact(1, 0, 0, false)),
            contacts,
        )
    }
}
