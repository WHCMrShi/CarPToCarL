package io.github.shaonialife.carptocar.util

/** One deferred endpoint can own the next ordinary setup. Attempts count accepted retry setups. */
internal class ConnectRetry(private val maxAttempts: Int) {
    class Ticket internal constructor(val attempt: Int?)

    private var pending: Ticket? = null
    private var attempts = 0

    val exhausted: Boolean
        @Synchronized get() = attempts >= maxAttempts

    @Synchronized
    fun queue(eligible: () -> Boolean = { true }): Ticket? {
        if (pending != null || exhausted || !eligible()) return null
        return Ticket(attempts + 1).also { pending = it }
    }

    @Synchronized
    fun prioritizeInvite(): Ticket? {
        if (exhausted || pending?.let { it.attempt == null } == true) return null
        return Ticket(attempt = null).also { pending = it }
    }

    @Synchronized
    fun isPending(ticket: Ticket): Boolean = pending === ticket

    @Synchronized
    fun whilePending(ticket: Ticket, action: () -> Unit) {
        if (pending === ticket) action()
    }

    @Synchronized
    fun release(ticket: Ticket) {
        if (pending === ticket) pending = null
    }

    /** Called from the setup mutex. Release the queue before starting work that can fail. */
    @Synchronized
    fun acceptSetup(ticket: Ticket?, claim: () -> Boolean): Boolean {
        if (ticket != null && pending !== ticket) return false
        if (!claim()) return false
        ticket?.attempt?.let { attempts = it }
        pending = null
        return true
    }

    @Synchronized
    fun cancelPending() {
        pending = null
    }

    @Synchronized
    fun reset() {
        pending = null
        attempts = 0
    }
}
