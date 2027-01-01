package io.github.shaonialife.carptocar.service

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionPlaybackTest {
    private val worker = ArrayDeque<Runnable>()
    private val main = ArrayDeque<Runnable>()
    private val events = mutableListOf<String>()
    private var deny = false
    private var failOpen = false
    private val keeper = ProjectionPlayback(
        Executor { worker.addLast(it) }, Executor { main.addLast(it) },
        open = {
            events += "open"
            check(!failOpen)
            AutoCloseable { events += "close" }
        },
        foreground = {
            if (deny) throw SecurityException()
            events += if (it) "promote" else "restore"
        },
        log = {},
    )

    private fun drain() {
        while (worker.isNotEmpty() || main.isNotEmpty()) {
            while (worker.isNotEmpty()) worker.removeFirst().run()
            while (main.isNotEmpty()) main.removeFirst().run()
        }
    }

    @Test fun noTrackWhileIdleAndOneTrackPerProjection() {
        val owner = Any()
        keeper.update(null)
        keeper.update(owner)
        keeper.update(owner)
        drain()
        keeper.update(owner)
        keeper.update(null)
        keeper.update(null)
        drain()
        assertEquals(listOf("open", "promote", "restore", "close"), events)
    }

    @Test fun cancelledBeforeWorkerStartsNeverPlays() {
        keeper.update(Any())
        keeper.update(null)
        drain()
        assertEquals(emptyList<String>(), events)
    }

    @Test fun delayedPromotionCannotAffectReplacement() {
        keeper.update(Any())
        worker.removeFirst().run()
        keeper.update(Any())
        drain()
        assertEquals(listOf("open", "close", "open", "promote"), events)
    }

    @Test fun rejectedPromotionReleasesTrackWithoutRetryLoop() {
        deny = true
        val owner = Any()
        keeper.update(owner)
        drain()
        keeper.update(owner)
        keeper.update(null)
        drain()
        assertEquals(listOf("open", "close"), events)
    }

    @Test fun failedOpenLeavesServiceAloneAndNextSessionCanStart() {
        failOpen = true
        keeper.update(Any())
        drain()
        failOpen = false
        keeper.update(Any())
        drain()
        assertEquals(listOf("open", "open", "promote"), events)
    }
}
