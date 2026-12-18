package io.github.shaonialife.carptocar.audio

import org.junit.Assert.*
import org.junit.Test

class AudioContinuityWindowTest {
    @Test fun pacedTimeSampleAgeAndShortBurstsAreSeparateFromFillAndZeroWrites() {
        val window = AudioContinuityWindow()
        repeat(3) { window.output(it * 300_000L, 10_000, realPcm = true) }
        window.output(700_000, 10_000, zeroWrite = true, realPcm = true)
        repeat(6) { window.output(800_000 + it * 5_000L, 1_000) }
        window.pcmBlock(10_000_000L, 240_000_000L, 1408, 0)
        window.pcmBlock(5_000_000L, 90_000_000L, 0, 2048)
        val first = window.summary(300_000_000L)!!
        assertTrue(first.contains("pcmWaitMs=15 pcmSampleAgeMaxMs=240"))
        assertTrue(first.contains("pcmExpiredBytes=1408 pcmYieldedBytes=2048 pcmBurstMax=3"))
        window.output(400_000_000L, 1_000, realPcm = true)
        val next = window.summary(500_000_000L)!!
        assertTrue(next.contains("pcmWaitMs=0 pcmSampleAgeMaxMs=0"))
        assertTrue(next.contains("pcmExpiredBytes=0 pcmYieldedBytes=0 pcmBurstMax=1"))
    }

    @Test fun capturesInputAndNetworkStallsWithoutLoggingEachPacket() {
        val window = AudioContinuityWindow()
        window.input(0)
        window.output(1_000_000, 10_000)
        assertNull(window.summaryIfDue())
        window.input(617_000_000)
        window.output(620_000_000, 300_000_000)
        assertNull(window.summaryIfDue())
        window.silence()
        window.output(30_000_000_000, 1000)
        val text = window.summaryIfDue()!!
        assertTrue(text.contains("inputGapMaxMs=617"))
        assertTrue(text.contains("sendMaxUs=300000"))
        assertTrue(text.contains("silenceSubmissions=1"))
        assertTrue(text.contains("pcmSilenceStarts=0"))
        assertTrue(text.contains("udpPackets=3"))
        assertNull(window.summary(30_001_000_000))
    }

    @Test fun zeroWritesAdvanceWindowsWithoutCountingAsOutputOrShorteningGaps() {
        val window = AudioContinuityWindow()
        window.output(0L, 10_000L)
        window.output(1_000_000L, 99_000L, zeroWrite = true)
        window.output(9_000_000L, 1_000L)
        val first = window.summary(10_000_000L)!!
        assertTrue(first.contains("udpPackets=2"))
        assertTrue(first.contains("udpZeroWrites=1"))
        assertTrue(first.contains("sendMaxUs=10"))
        assertTrue(first.contains("outputGapMaxMs=9"))
        window.output(30_009_999_999L, 90_000L, zeroWrite = true)
        assertNull(window.summaryIfDue())
        window.output(30_010_000_000L, 90_000L, zeroWrite = true)
        val zeroOnly = window.summaryIfDue()!!
        assertTrue(zeroOnly.contains("udpPackets=0"))
        assertTrue(zeroOnly.contains("udpZeroWrites=2"))
        assertTrue(zeroOnly.contains("sendMaxUs=0"))
        assertNull(window.summary(30_010_000_001L))
        window.output(30_010_000_002L, 10L, zeroWrite = true)
        assertTrue(window.summary(30_010_000_003L)!!.contains("udpZeroWrites=1"))
    }

    @Test fun finalSummaryIncludesShortTestAndDoesNotRepeatOldMaxima() {
        val window = AudioContinuityWindow()
        window.input(0)
        window.output(100, 50)
        assertNotNull(window.summary(200))
        assertNull(window.summary(201))
        window.output(300, 1)
        val next = window.summary(400)!!
        assertTrue(next.contains("realFeeds=0"))
        assertTrue(next.contains("udpPackets=1"))
    }
}
