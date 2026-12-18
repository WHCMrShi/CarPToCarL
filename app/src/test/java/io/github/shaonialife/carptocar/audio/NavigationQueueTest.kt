package io.github.shaonialife.carptocar.audio

import org.junit.Assert.*
import org.junit.Test

class NavigationQueueTest {
    private data class Item(override val pcmAtNs: Long, override val hasSignal: Boolean) : NavigationPcm

    @Test fun onlyTrimAPauseWhenAnOtherwiseTimelySignalWouldExpireWithinTheSameSegment() {
        fun decision(vararg entries: Item?, tailLimit: Boolean = false) =
            ArrayDeque(entries.toList()).navigationSilence(100L, 7L, tailLimit) { it }
        assertEquals(NavigationSilence.TRIM, decision(Item(100, true)))
        assertEquals(NavigationSilence.TRIM, decision(Item(127, true)))
        assertEquals(NavigationSilence.KEEP, decision(Item(128, true), tailLimit = true))
        assertEquals(NavigationSilence.TRIM, decision(Item(108, false), Item(134, true)))
        assertEquals(NavigationSilence.KEEP, decision(Item(108, false), Item(135, true)))
        assertEquals(NavigationSilence.KEEP, decision(Item(99, true), Item(128, true)))
        assertEquals(NavigationSilence.KEEP, decision(null, Item(106, true)))
        assertEquals(NavigationSilence.END, decision(Item(100, false), null, Item(101, true), tailLimit = true))
        assertEquals(NavigationSilence.END, decision(tailLimit = true))
    }

    @Test fun fullQueueKeepsLastWordDespiteLateWakeupsWithoutExtendingTheAgeLimit() {
        val frame = 7_333_333L
        val maxAge = 250_000_000L
        for (pauseMs in listOf(10, 40, 90, 140, 200)) {
            val queue = ArrayDeque(List(34) { Item(0, false) })
            assertNotNull(queue.evictNavigationPcm(true, -maxAge) { it })
            queue.addLast(Item(0, true))
            var now = pauseMs * 1_000_000L
            while (!queue.removeFirst().hasSignal) {
                when (queue.navigationSilence(now - maxAge, frame, false) { it }) {
                    NavigationSilence.KEEP -> now += 16_000_000L
                    NavigationSilence.TRIM -> Unit
                    NavigationSilence.END -> error("signal still queued")
                }
            }
            assertTrue("hold=${pauseMs}ms, signal age=$now", now <= maxAge)
        }
    }

    @Test fun outputSeparatesExpiredSignalAndExcludesIdleBetweenSegmentsFromWriteGaps() {
        val out = NavigationPromptOutput()
        out.expired(false)
        out.expired(true)
        out.write(740, 1_000L, true)
        out.write(0, 5_000L, true)
        out.write(740, 14_000L, false)
        out.markerPending = true
        out.write(740, 2_000_000L, true)
        assertEquals(2, out.rtpAgeDrops)
        assertEquals(1, out.rtpAgeSignalDrops)
        assertEquals(2, out.signalWrites)
        assertEquals(3, out.sent)
        assertEquals(13L, out.maxWriteGapUs)
    }

    @Test fun nonzeroBytesOutsideTheBorrowedRangeAreIgnoredAndQuietSamplesSurvive() {
        val pcm = byteArrayOf(0, 0, 1, 0)
        assertFalse(pcm.hasPcmSignal(2))
        assertTrue(pcm.hasPcmSignal())
        assertTrue(byteArrayOf(0, -128).hasPcmSignal())
        assertFalse(byteArrayOf(0, 0).hasPcmSignal())
    }

    @Test fun expiredFirstThenOldestSilenceWhileFreshSignalOrderIsPreserved() {
        val queue = ArrayDeque(listOf(Item(9, true), Item(10, true), Item(11, false), Item(12, true), Item(13, false)))
        fun evict(signal: Boolean) = queue.evictNavigationPcm(signal, 10) { it }
        assertEquals(Item(9, true), evict(false))
        assertNull(evict(false))
        assertEquals(Item(11, false), evict(true))
        assertEquals(Item(13, false), evict(true))
        assertNull(evict(true))
        assertEquals(listOf(Item(10, true), Item(12, true)), queue.toList())
    }

    @Test fun endedAudioAndStartMarkerAreNeverDisplacedEvenWhenStale() {
        val old = Item(1, false)
        val start = Item(2, false)
        val next = Item(3, false)
        val queue = ArrayDeque(listOf(old, null, start, next))
        fun evict() = queue.evictNavigationPcm(true, 10) { it?.takeUnless { item -> item === start } }
        assertSame(next, evict())
        assertNull(evict())
        assertEquals(listOf(old, null, start), queue.toList())
        queue.removeLast()
        assertNull(evict())
        assertEquals(listOf(old, null), queue.toList())
    }
}
