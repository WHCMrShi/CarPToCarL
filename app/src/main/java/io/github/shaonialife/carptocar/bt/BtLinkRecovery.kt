package io.github.shaonialife.carptocar.bt

/** Recover a lost iAP2 link only for its current owner and within the original window. */
internal class BtLinkRecovery(private val clock: () -> Long, private val windowMs: Long) {
    data class Decision(
        val target: String? = null,
        val owner: BtLinkOwnership.Token? = null,
        val expired: Boolean = false,
    )
    private data class Loss(val owner: BtLinkOwnership.Token, val address: String, val at: Long)
    private data class Handoff(val owner: BtLinkOwnership.Token, val acceptedAndLive: () -> Boolean)

    @Volatile private var loss: Loss? = null
    @Volatile private var handoff: Handoff? = null

    val address: String? get() = loss?.address
    val lostAt: Long get() = loss?.at ?: 0L

    @Synchronized fun expectHandoff(owner: BtLinkOwnership.Token, acceptedAndLive: () -> Boolean) {
        if (owner.isCurrent) handoff = Handoff(owner, acceptedAndLive)
    }

    @Synchronized fun noteLost(address: String?, owner: BtLinkOwnership.Token) {
        // A failed inbound handshake never established a control link to recover.
        if (owner.direction == "inbound" && !owner.ready) return
        if (address != null && owner.isCurrent) loss = Loss(owner, address, clock())
    }

    fun decision(sessionActive: Boolean): Decision {
        if (!sessionActive) return Decision()
        val observed = loss ?: return Decision()
        // EOF can precede the response. Recheck at dial time, outside the recovery lock.
        val expected = handoff
        if (expected != null && expected.owner === observed.owner && observed.owner.isCurrent &&
            expected.acceptedAndLive() && handoff === expected) {
            // No cleanup owner: retain the original deadline if Wi-Fi control ends.
            return Decision()
        }
        val age = clock() - observed.at
        if (loss !== observed) return Decision()
        if (!observed.owner.isCurrent) return Decision(owner = observed.owner)
        if (age > windowMs) return Decision(owner = observed.owner, expired = true)
        return Decision(target = observed.address, owner = observed.owner)
    }

    fun target(sessionActive: Boolean): String? = decision(sessionActive).target

    @Synchronized fun clearLoss(owner: BtLinkOwnership.Token? = null) {
        if (owner == null || loss?.owner === owner) loss = null
    }

    @Synchronized fun reset() {
        loss = null
        handoff = null
    }
}
