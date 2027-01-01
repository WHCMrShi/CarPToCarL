package io.github.shaonialife.carptocar

import io.github.shaonialife.carptocar.airplay.AirPlayClient.RecordResult

/**
 * One screen SETUP. Before publication the pairing worker owns cleanup. Afterwards
 * control loss retires the projection. Screen failure only replaces its own stream.
 * The caller must still check the connection and setup tickets before touching shared state.
 */
internal class ProjectionAttempt {
    private var published = false
    private var canRenewScreen = true
    private var deferredScreenRecovery: (() -> Unit)? = null
    @Volatile var failure: String? = null
        private set

    enum class CarLifeAction { SKIP, REPORT_AUDIO_FAILURE, ATTACH }

    /** 发布和换屏成功后复查。没有可用屏幕时保留同轮音频和已有本机连接。 */
    @Synchronized
    fun carLifeAction(screenRunning: Boolean, audioRunning: Boolean, audioRecorded: Boolean): CarLifeAction = when {
        !published || failure != null -> CarLifeAction.SKIP
        !audioRunning || !audioRecorded -> CarLifeAction.REPORT_AUDIO_FAILURE
        !screenRunning -> CarLifeAction.SKIP
        else -> CarLifeAction.ATTACH
    }

    @Synchronized
    fun terminate(reason: String): Boolean {
        if (failure != null) return false
        deferredScreenRecovery = null
        failure = reason
        return published
    }

    @Synchronized
    fun screenFailed(enqueue: (Boolean) -> Unit) {
        if (failure != null) return
        // Do not interleave a screen-only TEARDOWN with the initial audio SETUP.
        val renew = canRenewScreen
        canRenewScreen = false
        if (published) enqueue(renew) else deferredScreenRecovery = { enqueue(renew) }
    }

    /** A replacement that fails before its first real IDR must not start a SETUP loop. */
    @Synchronized
    fun sourceWritten() {
        canRenewScreen = true
    }

    @Synchronized
    fun publish(controlAlive: Boolean, screenStarted: Boolean): Boolean {
        if (failure != null || published) return false
        if (!controlAlive || !screenStarted) {
            deferredScreenRecovery = null
            failure = if (!controlAlive) "control-unavailable" else "screen-unavailable"
            return false
        }
        published = true
        deferredScreenRecovery?.invoke()
        deferredScreenRecovery = null
        return true
    }
}

/** iAP2 晚到需要重申资源和输入模式。已有成功的 RECORD 时，同一屏幕不再重复激活。 */
internal inline fun activateScreen(
    controlReadyAtStart: Boolean,
    record: (String) -> RecordResult,
    awaitControl: () -> Boolean,
    assertModes: () -> Unit,
    declareInput: () -> Unit,
): Boolean {
    val initial = record("initial")
    if (initial == RecordResult.UNCONFIRMED) return false
    if (controlReadyAtStart || !awaitControl()) return initial == RecordResult.ACCEPTED
    assertModes()
    val accepted = initial == RecordResult.ACCEPTED || record("iap2-ready") == RecordResult.ACCEPTED
    declareInput()
    return accepted
}

internal enum class StallAction { KEEP, WAIT_FOR_SETUP, WAIT_FOR_NETWORK, WAIT_FOR_BLUETOOTH, RETRY }

internal fun rebindDelayMillis(previous: Long, now: Long, interval: Long): Long =
    if (previous <= 0L || now < previous) 0 else (interval - (now - previous)).coerceAtLeast(0L)

internal fun recoveryAfterStall(
    transportLive: Boolean,
    setupCurrent: Boolean,
    starting: Boolean,
    networkLost: Boolean,
    endpointKnown: Boolean,
): StallAction = when {
    transportLive -> StallAction.KEEP
    starting -> StallAction.WAIT_FOR_SETUP
    networkLost -> StallAction.WAIT_FOR_NETWORK
    !endpointKnown -> StallAction.WAIT_FOR_BLUETOOTH
    !setupCurrent -> StallAction.WAIT_FOR_SETUP
    else -> StallAction.RETRY
}
