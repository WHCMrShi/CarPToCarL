package io.github.shaonialife.carptocar.iap2

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class NowPlayingUpdatesTest {
    private val song = CarPlayNowPlaying("song", "artist", "album", 180_000, 1, 0, appName = "player")

    @Test fun sameSongProgressAdvancesForOneMinuteInEncodedPayload() {
        val updates = NowPlayingUpdates()
        updates.subscribe()
        val positions = ArrayList<Int>()
        for (second in 0..60) {
            val value = song.copy(elapsedMs = second * 1000, artworkTransferId = 129)
            val send: (Boolean) -> Boolean = { elapsedOnly ->
                assertEquals(second > 0, elapsedOnly)
                val bytes = Iap2NowPlaying.encode(value, elapsedOnly)
                if (elapsedOnly) assertEquals(18, bytes.size)
                val frame = Iap2Csm.Parser().offer(bytes).single()
                assertEquals(Iap2MessageIds.NOW_PLAYING_UPDATE, frame.messageId)
                val playback = Iap2Csm.parseParams(frame.body).single { it.id == 1 }
                val elapsed = Iap2Csm.parseParams(playback.value).single { it.id == 1 }.value
                positions.add(java.nio.ByteBuffer.wrap(elapsed).int)
                true
            }
            assertTrue(updates.push(value, send))
            assertFalse(updates.push(value, send))
        }
        assertEquals((0..60).map { it * 1000 }, positions)
    }

    @Test fun sameTitlePauseResumeSeekAndMetadataChangesAreDelivered() {
        val updates = NowPlayingUpdates()
        updates.subscribe()
        val values = listOf(
            song,
            song.copy(elapsedMs = 30_000),
            song.copy(elapsedMs = 30_000, status = Iap2NowPlaying.STATUS_PAUSED),
            song.copy(elapsedMs = 10_000, status = Iap2NowPlaying.STATUS_PAUSED),
            song.copy(elapsedMs = 10_000),
            song.copy(elapsedMs = 60_000),
            song.copy(album = "other album"),
            song.copy(durationMs = 240_000),
        )
        val deltas = ArrayList<Boolean>()
        for (value in values) {
            assertTrue(updates.push(value) { deltas.add(it) })
            assertFalse(updates.push(value) { fail("重复状态不得重发"); true })
        }
        assertEquals(listOf(false, true, false, true, false, true, false, false), deltas)
    }

    @Test fun onlyAcceptedUpdatesCanBecomeTheBaseForAnElapsedDelta() {
        val updates = NowPlayingUpdates().apply { subscribe() }
        assertTrue(updates.push(song) { !it })
        val next = song.copy(artworkTransferId = 130)
        assertFalse(updates.push(next) { assertFalse(it); false })
        assertTrue(updates.push(next.copy(elapsedMs = 1000)) { !it })
        assertTrue(updates.push(next.copy(elapsedMs = 2000)) { it })
        updates.subscribe()
        assertTrue(updates.push(next.copy(elapsedMs = 3000)) { !it })
    }

    @Test fun onlyClearAnExistingTrackAndKeepSystemMetadataDuringAnUnknownSample() {
        val updates = NowPlayingUpdates().apply { subscribe() }
        val idle = Iap2NowPlaying.IDLE
        assertNull(updates.resolve(idle))
        assertTrue(updates.push(song) { true })
        assertNull(updates.resolve(null))
        assertSame(idle, updates.resolve(idle))
        assertTrue(updates.push(song.copy(localSource = true)) { true })
        assertSame(idle, updates.resolve(null))
        assertTrue(updates.push(idle) { !it })
        assertFalse(updates.push(idle) { fail("不重复清屏"); true })
    }

    @Test fun subscriptionsArePerLinkAndResubscriptionReplaysUnchangedPausedSong() {
        val first = NowPlayingUpdates()
        val second = NowPlayingUpdates()
        val paused = song.copy(status = Iap2NowPlaying.STATUS_PAUSED)
        assertFalse(first.push(paused) { fail("未订阅不得发送"); true })
        first.subscribe()
        assertTrue(first.push(paused) { true })
        second.subscribe()
        assertTrue(second.push(paused) { true })
        first.unsubscribe()
        assertFalse(first.push(paused) { fail("退订不得发送"); true })
        first.subscribe()
        assertTrue(first.push(paused) { true })
    }

    @Test fun lateCompletionCannotRestoreOldSubscriptionCacheOrBlockUnsubscribe() {
        val updates = NowPlayingUpdates()
        updates.subscribe()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sender = Thread { updates.push(song) { entered.countDown(); release.await(); true } }.apply { start() }
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            val canceller = Thread { updates.unsubscribe(); updates.subscribe(); done.countDown() }.apply { start() }
            assertTrue(done.await(1, java.util.concurrent.TimeUnit.SECONDS))
            canceller.join(1000)
            release.countDown()
            sender.join(3000)
            assertTrue(updates.push(song) { true })
        } finally { release.countDown(); sender.join(3000) }
    }

    @Test fun failedSendIsNotCachedAndConcurrentDuplicateCallbacksSendOnce() {
        val updates = NowPlayingUpdates()
        updates.subscribe()
        assertFalse(updates.push(song) { false })
        val sent = AtomicInteger()
        val gate = CountDownLatch(1)
        val threads = List(8) {
            Thread { gate.await(); updates.push(song) { sent.incrementAndGet(); true } }.apply { start() }
        }
        gate.countDown()
        threads.forEach { it.join(3000); assertFalse(it.isAlive) }
        assertEquals(1, sent.get())
    }
}
