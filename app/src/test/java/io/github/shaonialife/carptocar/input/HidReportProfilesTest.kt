package io.github.shaonialife.carptocar.input

import io.github.shaonialife.carptocar.carlife.VoiceKeyRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HidReportProfilesTest {
    @Test fun cachesBothTouchAndNonTouchDevices() {
        val cache = HidReportProfiles()
        val touch = TouchDescriptors.audi
        val first = cache.get("touch", touch)
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, first.touch)
        assertNull(first.keys)
        assertSame(first, cache.get("touch", touch))
        val other = byteArrayOf(5, 1)
        assertSame(cache.get("other", other), cache.get("other", other))
    }

    @Test fun replacingOrRemovingDescriptorInvalidatesCachedResult() {
        val cache = HidReportProfiles()
        val missing = cache.get("touch", null)
        val single = cache.get("touch", TouchDescriptors.audi)
        assertNotSame(missing, single)
        val multi = cache.get("touch", TouchDescriptors.diplay)
        assertEquals(TouchReports.Format.MULTI_SLOT, multi.touch)
        assertNull(cache.get("touch", null).touch)
        assertNull(HidReportProfiles().get("touch", null).touch)
    }

    @Test
    fun consumerPressAndReleaseStayOnKeyPath() {
        val consumer = byteArrayOf(5, 12, 9, 1, 0xA1.toByte(), 1, 9, 0, 9, 0xB5.toByte(), 0x81.toByte(), 0, 0xC0.toByte())
        val profile = HidReportProfiles().get("media", consumer)
        assertEquals(0xB5, profile.consumerUsage(byteArrayOf(1)))
        assertNull(profile.consumerUsage(byteArrayOf(0)))
        assertNull(profile.consumerUsage(byteArrayOf(2)))
        for (size in listOf(1, 5, 12)) {
            assertFalse(profile.dispatchTouch(ByteArray(size)) { _, _, _, _ -> error("Consumer 误投为触摸") })
        }
    }

    @Test
    fun onlyMissingOrEmptyDescriptorAllowsRawUsage() {
        val raw = byteArrayOf(0xB5.toByte())
        val profiles = HidReportProfiles()
        val missing = profiles.get("device", null)
        assertEquals(0xB5, missing.consumerUsage(raw))
        assertNull(missing.consumerUsage(byteArrayOf(0)))
        assertNull(missing.consumerUsage(ByteArray(0)))
        assertNull(missing.consumerUsage(raw + raw))
        assertEquals(0xB5, profiles.get("device", ByteArray(0)).consumerUsage(raw))
        assertNull(profiles.get("device", byteArrayOf(5, 11)).consumerUsage(raw))
        assertNull(profiles.get("device", TouchDescriptors.audi).consumerUsage(raw))
    }

    @Test
    fun rawVoiceReleaseRequiresThePressingDeviceAndConnection() {
        val profiles = HidReportProfiles()
        val raw = profiles.get("voice", null)
        val release = byteArrayOf(0)
        var starts = 0
        val router = VoiceKeyRouter(
            nowMillis = { 100L },
            send = { starts++ },
        )
        repeat(2) {
            assertEquals(0xCF, raw.consumerUsage(byteArrayOf(0xCF.toByte())))
            if (profiles.pressVoice("voice")) router.onHidDown()
            assertFalse(profiles.releaseVoice("other", profiles.get("other", null), release))
            assertFalse(profiles.releaseVoice(null, raw, release))
            assertFalse(HidReportProfiles().releaseVoice("voice", raw, release))
            assertFalse(profiles.releaseVoice("voice", raw, ByteArray(0)))
            assertFalse(profiles.releaseVoice("voice", raw, ByteArray(2)))
            assertFalse(profiles.releaseVoice("voice", profiles.get("voice", byteArrayOf(5, 1)), release))
            assertNull(raw.consumerUsage(release))
            if (profiles.releaseVoice("voice", raw, release)) router.onHidUp()
            assertFalse(profiles.releaseVoice("voice", raw, release))
        }
        assertEquals(2, starts)
    }

    @Test
    fun describedVoiceReleaseDoesNotCrossDevices() {
        val profiles = HidReportProfiles()
        val consumer = byteArrayOf(5, 12, 9, 1, 0xA1.toByte(), 1, 9, 0, 9, 0xCF.toByte(), 0x81.toByte(), 0, 0xC0.toByte())
        val profile = profiles.get("voice", consumer)
        assertEquals(0xCF, profile.consumerUsage(byteArrayOf(1)))
        assertTrue(profiles.pressVoice("voice"))
        assertFalse(profiles.pressVoice("other"))
        assertFalse(profiles.releaseVoice("other", profiles.get("other", consumer), byteArrayOf(0)))
        assertTrue(profiles.releaseVoice("voice", profile, byteArrayOf(0)))
    }
}
