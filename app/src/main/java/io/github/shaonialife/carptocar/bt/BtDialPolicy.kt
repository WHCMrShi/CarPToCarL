package io.github.shaonialife.carptocar.bt

/** An explicit target is an allow-list, including during recovery. */
internal object BtDialPolicy {
    fun matchesTarget(target: String?, peer: String?): Boolean =
        !target.isNullOrBlank() && target.equals(peer, ignoreCase = true)

    fun allows(target: String?, candidate: String?, inbound: Boolean, session: Boolean, recovery: String?): Boolean =
        matchesTarget(target, candidate) && !inbound &&
            (!session || recovery?.equals(candidate, true) == true)
}
