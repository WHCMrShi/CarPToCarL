package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.Q4HeadUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Q4CanvasTest {
    @Test
    fun q4CanvasIsAvailableBeforeAirPlayConnects() {
        assertEquals(1412 to 654, Q4HeadUnit.canvas)
        assertEquals(60, Q4HeadUnit.MAX_FPS)
    }

    @Test
    fun sourceSpsCanDifferFromTheRequestedCanvas() {
        val hu = CarLifeHuClient(log = {}, onVideoFrame = { _, _, _ -> })
        // Baseline 1280×720，后接 PPS 起始码。
        hu.updateSourceSize(byteArrayOf(0, 0, 0, 1, 0x67, 66, 0, 31, -12, 2, -128, 45, -56, 0, 0, 0, 1, 0x68))
        assertTrue(hu.videoSizeConfirmed)
        assertEquals(1280 to 720, hu.videoSize)
        assertEquals(1412 to 654, Q4HeadUnit.canvas)
    }
}
