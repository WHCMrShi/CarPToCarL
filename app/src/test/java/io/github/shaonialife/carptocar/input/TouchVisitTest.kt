package io.github.shaonialife.carptocar.input

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

class TouchVisitTest {
    @Test
    fun lengthFallbackOnlyWhenDescriptorIsAbsent() {
        val profiles = HidReportProfiles()
        val random = Random(42)
        val single = profiles.get("device", TouchDescriptors.audi)
        val multi = profiles.get("device", TouchDescriptors.diplay)
        val generic = profiles.get("device", byteArrayOf(5, 1))
        val invalid = profiles.get("device", byteArrayOf(5))
        val empty = profiles.get("device", ByteArray(0))
        val missing = profiles.get("device", null)
        for (size in 0..20) {
            val report = ByteArray(size).also(random::nextBytes)
            val singleCount = if (size == 5) 1 else 0
            val multiCount = if (size >= 12) 2 else 0
            checkDelivery(single, report, singleCount)
            checkDelivery(multi, report, multiCount)
            checkDelivery(generic, report, 0)
            checkDelivery(invalid, report, 0)
            checkDelivery(empty, report, singleCount + multiCount)
            checkDelivery(missing, report, singleCount + multiCount)
        }
    }

    private fun checkDelivery(profile: HidReportProfiles.Profile, report: ByteArray, count: Int) {
        var delivered = 0
        val accepted = profile.dispatchTouch(report) { slot, _, _, _ -> assertEquals(delivered++, slot) }
        assertEquals("报告长度 ${report.size}", count != 0, accepted)
        assertEquals(count, delivered)
    }
}
