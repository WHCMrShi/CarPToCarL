package io.github.shaonialife.carptocar.audio

/** Written by the packetizer, frozen before the corresponding End enters the RTP queue. */
internal class NavigationPromptStats(val id: Long, private val firstInputNs: Long, firstReadNs: Long) {
    private val firstWaitUs = (firstReadNs - firstInputNs) / 1_000
    var inputBlocks = 0
    var inputQueueDrops = 0
    var invalidInput = 0
    var staleBlocks = 0
    var inputPeak = 0
    var tailSamples = 0
    var packetized = 0
    var rtpQueueDrops = 0
    var firstResampleUs: Long? = null
    var firstPacketNs: Long? = null

    fun summary(output: NavigationPromptOutput): String {
        val firstWriteUs = output.firstWriteNs?.let { (it - firstInputNs) / 1_000 }
        val firstPacketUs = firstPacketNs?.let { (it - firstInputNs) / 1_000 }
        return "ALT-AUDIO-PROBE: 9241 prompt=$id inputBlocks=$inputBlocks inputQueueDrops=$inputQueueDrops " +
            "invalidInput=$invalidInput staleBlocks=$staleBlocks inputPeak=$inputPeak tailSamples=$tailSamples " +
            "packetized=$packetized rtpQueueDrops=$rtpQueueDrops rtpAgeDrops=${output.rtpAgeDrops} " +
            "sent=${output.sent} udpZeroWrites=${output.udpZeroWrites} syncFailures=${output.syncFailures} " +
            "firstWaitUs=$firstWaitUs firstResampleUs=${firstResampleUs ?: "none"} " +
            "firstPacketUs=${firstPacketUs ?: "none"} firstWriteUs=${firstWriteUs ?: "none"}"
    }
}

/** RTP-thread counters. A zero write consumes a sequence number but does not establish firstWriteNs. */
internal class NavigationPromptOutput {
    // A zero write consumes its nonce and pacing slot, but the next packet still starts the segment.
    var markerPending = true
    var sent = 0
        private set
    var udpZeroWrites = 0
        private set
    var firstWriteNs: Long? = null
        private set
    var rtpAgeDrops = 0
    var syncFailures = 0

    fun write(bytes: Int, completedNs: Long) {
        if (bytes > 0) {
            markerPending = false
            if (sent++ == 0) firstWriteNs = completedNs
        } else {
            udpZeroWrites++
        }
    }
}
