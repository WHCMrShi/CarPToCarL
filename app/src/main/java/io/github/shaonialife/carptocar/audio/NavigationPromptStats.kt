package io.github.shaonialife.carptocar.audio

/** Written by the packetizer, frozen before the corresponding End enters the RTP queue. */
internal class NavigationPromptStats(val id: Long, private val firstInputNs: Long, firstReadNs: Long) {
    private val firstWaitUs = (firstReadNs - firstInputNs) / 1_000
    var inputBlocks = 0
    var inputQueueDrops = 0
    var inputSignalDrops = 0
    var inputQueuePeak = 0
    var invalidInput = 0
    var staleBlocks = 0
    var staleSignalBlocks = 0
    var inputPeak = 0
    var tailSamples = 0
    var packetized = 0
    var rtpQueueDrops = 0
    var rtpSignalDrops = 0
    var rtpQueuePeak = 0
    var leadingSilence = 0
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
            "firstPacketUs=${firstPacketUs ?: "none"} firstWriteUs=${firstWriteUs ?: "none"} " +
            "inputQueuePeak=$inputQueuePeak inputSignalDrops=$inputSignalDrops staleSignalBlocks=$staleSignalBlocks " +
            "rtpQueuePeak=$rtpQueuePeak rtpSignalDrops=$rtpSignalDrops rtpAgeSignalDrops=${output.rtpAgeSignalDrops} " +
            "skippedSilence=${leadingSilence + output.skippedSilence} signalWrites=${output.signalWrites} maxWriteGapUs=${output.maxWriteGapUs}"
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
        private set
    var rtpAgeSignalDrops = 0
        private set
    var skippedSilence = 0
    var signalWrites = 0
        private set
    private var lastWriteNs = 0L
    var maxWriteGapUs = 0L
        private set
    var syncFailures = 0

    fun expired(hasSignal: Boolean) {
        rtpAgeDrops++
        if (hasSignal) rtpAgeSignalDrops++
    }

    fun write(bytes: Int, completedNs: Long, hasSignal: Boolean = true) {
        if (bytes > 0) {
            if (!markerPending && sent > 0) maxWriteGapUs = maxOf(maxWriteGapUs, (completedNs - lastWriteNs) / 1_000)
            lastWriteNs = completedNs
            if (hasSignal) signalWrites++
            markerPending = false
            if (sent++ == 0) firstWriteNs = completedNs
        } else {
            udpZeroWrites++
        }
    }
}
