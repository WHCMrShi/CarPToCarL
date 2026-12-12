package io.github.shaonialife.carptocar.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class Q4CallNotificationsTest {
    private val ringing = CallNotice("key", "dialer", true, "test", null, null)
    private val ongoing = ringing.copy(incoming = false, startedAtUnixSeconds = 123L)

    @Test
    fun android12And13RecognizeOnlyTheTwoUnambiguousActionSets() {
        for (mask in 0..7) {
            val expected = when (mask) {
                3 -> true
                4 -> false
                else -> null // 包括接听和挂断同时存在的筛选通知
            }
            assertEquals(expected, callIncomingFromActions(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0))
        }
    }

    @Test
    fun readSnapshotOnlyOnFirstSubscriptionAndConnectedRefresh() {
        var reads = 0
        var active = listOf(ringing)
        val feed = CallNoticeFeed { reads++; active }
        val received = mutableListOf<List<CallNotice>>()
        feed.refresh()
        assertEquals(0, reads)
        val first = feed.subscribe { received.add(it) }
        val second = feed.subscribe { assertEquals(active, it) }
        assertEquals(1, reads)
        second.close()
        active = emptyList()
        feed.refresh()
        active = listOf(ongoing)
        feed.refresh()
        first.close()
        assertFalse(feed.subscribed)
        feed.refresh()
        assertEquals(3, reads)
        active = emptyList()
        feed.subscribe { received.add(it) }.close()
        assertEquals(listOf(listOf(ringing), emptyList(), listOf(ongoing), emptyList()), received)
    }

    @Test
    fun updateInPlaceAndDropRemovedOrReplacedNotificationsByKey() {
        val other = ringing.copy(key = "other")
        val received = mutableListOf<List<CallNotice>>()
        val feed = CallNoticeFeed { listOf(ringing, other) }
        val subscription = feed.subscribe { received.add(it) }
        feed.update(ringing.key, ringing)
        feed.update(ringing.key, ongoing)
        feed.update(ringing.key, ongoing)
        feed.update("unrelated", null)
        feed.update(ringing.key, null)
        feed.update(ringing.key, null)
        feed.update(other.key, null)
        feed.update(ringing.key, ringing)
        subscription.close()
        assertEquals(
            listOf(listOf(ringing, other), listOf(ongoing, other), listOf(other), emptyList(), listOf(ringing)),
            received,
        )
    }
}
