package io.github.shaonialife.carptocar.airplay

import io.github.shaonialife.carptocar.airplay.Q4Adaptation.Option
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Q4AdaptationTest {
    @Test fun defaultSettingsUseOneHidPerPhaseAndKeepRestoreDelay() {
        val settings = Q4Adaptation.load(null)
        assertTrue(settings.firstMarker)
        assertTrue(settings.suppressStaleIdleIdr)
        assertEquals(listOf("0"), settings.inputDevices(listOf("", "0", "1")))
        assertTrue(settings.inputDevices(emptyList()).isEmpty())
        assertEquals(250L, settings.restoreDelayMs(settings.navigationMs))
    }

    @Test fun mediaNavigationAndRestoreCanBeComparedIndependently() {
        val media = Q4Adaptation(setOf(Option.MEDIA_200))
        assertEquals(200L, media.mediaMs)
        assertEquals(250L, media.navigationMs)
        val nav = Q4Adaptation(setOf(Option.NAV_200, Option.FOLLOW_NAV))
        assertEquals(250L, nav.mediaMs)
        assertEquals(200L, nav.navigationMs)
        assertEquals(200L, nav.restoreDelayMs(nav.navigationMs))
        assertFalse(nav.firstMarker)
        assertFalse(nav.suppressStaleIdleIdr)
        assertEquals(listOf("0", "1"), nav.inputDevices(listOf("0", "1")))
    }
}
