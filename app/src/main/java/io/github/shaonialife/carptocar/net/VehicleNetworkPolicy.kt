package io.github.shaonialife.carptocar.net

/** Before fresh hotspot credentials arrive, only an existing network may be adopted. */
internal object VehicleNetworkPolicy {
    fun awaitReuse(
        valid: () -> Boolean,
        associated: () -> Boolean,
        invited: () -> Boolean,
        adopt: () -> Boolean,
        now: () -> Long,
        sleep: (Long) -> Unit,
    ): Boolean {
        // The first passive probe can verify a redacted SSID via the network callback.
        var first = true
        return awaitPresence(valid, {
            val probe = first || associated() || invited()
            first = false
            probe && valid() && adopt()
        }, now, sleep)
    }

    fun awaitPresence(
        valid: () -> Boolean,
        present: () -> Boolean,
        now: () -> Long,
        sleep: (Long) -> Unit,
        budgetMs: Long = 180_000,
    ): Boolean {
        val deadline = now() + budgetMs
        while (valid() && now() < deadline) {
            val found = present()
            if (!valid() || now() >= deadline) return false
            if (found) return true
            try {
                sleep(minOf(1_000, (deadline - now()).coerceAtLeast(1)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }
}

/** A failed migration is retryable; only a verified successful removal completes it. */
internal class OwnedSuggestionMigration {
    private var complete = false

    @Synchronized fun ensure(removeAndVerify: () -> Boolean): Boolean {
        if (complete) return true
        complete = removeAndVerify()
        return complete
    }
}

/** No IP-based inference: an observation is usable only for that live Network and observer epoch. */
internal class LiveWifiIdentity<N> {
    private val ssids = mutableMapOf<N, String>()
    private var epoch = 0L

    @Synchronized fun restart(): Long { ssids.clear(); return ++epoch }
    /** Only a newly visible association can wake a suspended retry. */
    @Synchronized fun update(owner: Long, network: N, ssid: String?): Boolean {
        if (owner != epoch) return false
        if (ssid.isNullOrEmpty() || ssid == "<unknown ssid>") {
            ssids.remove(network)
            return false
        }
        return ssids.put(network, ssid) != ssid
    }
    @Synchronized fun lost(owner: Long, network: N) { if (owner == epoch) ssids.remove(network) }
    @Synchronized fun observed(ssid: String): Boolean = ssid in ssids.values
    @Synchronized fun matches(ssid: String, live: Collection<N>): Boolean = live.any { ssids[it] == ssid }
}
