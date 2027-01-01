package io.github.shaonialife.carptocar.bt

import java.util.concurrent.atomic.AtomicLong

/** Invalidates delayed work on stop/start or target changes without owning Android I/O locks. */
internal class BtDialOperationScope {
    private val generation = AtomicLong()
    fun invalidate() { generation.incrementAndGet() }
    fun capture(links: BtLinkOwnership, current: () -> Boolean = { true }): BtDialOperation {
        val epoch = generation.get()
        return BtDialOperation(links.observe(), { generation.get() == epoch }, current)
    }
}

internal class BtDialOperation(
    val observation: BtLinkOwnership.Observation,
    private val sameGeneration: () -> Boolean,
    private val current: () -> Boolean,
) {
    // Safe to inspect from an inbound/stop thread: no caller-thread interruption predicates.
    fun isSuperseded(): Boolean = !sameGeneration() || !observation.isCurrent
    fun isCurrent(): Boolean = !Thread.currentThread().isInterrupted && !isSuperseded() && current()
}

/** The current outbound dial is shared across client restarts and incoming connections. */
internal object BtOutbound {
    private val operationScope = BtDialOperationScope()
    private val actions = BtActionCoordinator()

    fun invalidatePendingOperations() {
        operationScope.invalidate()
        actions.cancelObsoleteAction()
    }

    fun cancelObsoleteAction() = actions.cancelObsoleteAction()

    fun acquireAction(operation: BtDialOperation, log: (String) -> Unit) =
        actions.acquire(operation, "outbound", log)

    fun captureOperation(current: () -> Boolean): BtDialOperation =
        operationScope.capture(BtSessionGate.links, current)
}
